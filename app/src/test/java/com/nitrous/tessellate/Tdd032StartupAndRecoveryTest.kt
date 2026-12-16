package com.nitrous.tessellate

import android.content.Context
import android.os.Looper
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.core.AppState
import com.nitrous.tessellate.core.LifecycleSaveReason
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.registry.AndroidContentAssetSource
import com.nitrous.tessellate.registry.AndroidRegistryBootstrap
import com.nitrous.tessellate.save.WorldSaveData
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.settings.GameSettings
import com.nitrous.tessellate.settings.SettingsManager
import com.nitrous.tessellate.ui.BitmapFontRenderer
import com.nitrous.tessellate.ui.UiLayoutLoader
import com.nitrous.tessellate.watchdog.RecoveryAction
import com.nitrous.tessellate.watchdog.RecoveryActionResult
import com.nitrous.tessellate.watchdog.SafeModeConfig
import com.nitrous.tessellate.watchdog.StartupFailureCategory
import com.nitrous.tessellate.watchdog.StartupStage
import com.nitrous.tessellate.watchdog.StartupWatchdog
import com.nitrous.tessellate.watchdog.WatchdogIssue
import com.nitrous.tessellate.watchdog.WatchdogIssueKind
import com.nitrous.tessellate.world.BlockType
import com.nitrous.tessellate.world.Chunk
import com.nitrous.tessellate.world.ChunkPos
import com.nitrous.tessellate.world.GameMode
import com.nitrous.tessellate.world.WorldSession
import com.nitrous.tessellate.world.WorldType
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd032StartupAndRecoveryTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        cleanAllFiles()
        AndroidRegistryBootstrap.initialize(context = context, forceReinitialize = true)
    }

    @After
    fun tearDown() {
        cleanAllFiles()
    }

    private fun cleanAllFiles() {
        val settingsFile = SettingsManager.resolveSettingsFile(context)
        listOf(
            settingsFile,
            File(settingsFile.parentFile, "${settingsFile.name}.bak"),
            File(settingsFile.parentFile, "${settingsFile.name}.bak.tmp"),
            File(settingsFile.parentFile, "${settingsFile.name}.tmp"),
            File(settingsFile.parentFile, "${settingsFile.name}.corrupt")
        ).forEach { it.delete() }

        val cborFile = AndroidContentAssetSource(context).getCborCacheFile()
        if (cborFile != null) {
            cborFile.delete()
            File(cborFile.parentFile, "${cborFile.name}.bak").delete()
            File(cborFile.parentFile, "${cborFile.name}.tmp").delete()
        }

        File(context.filesDir, UiLayoutLoader.LAYOUT_FILE_NAME).delete()
        File(context.filesDir, BitmapFontRenderer.FONT_CONFIG_RELATIVE_PATH).delete()
        File(context.filesDir, StartupWatchdog.ATTEMPT_MARKER_FILENAME).delete()
        WorldSaveManager.getSavesRootDir(context).deleteRecursively()
    }

    @Test
    fun `MainActivity installs watchdog before engine init and registry failure cleans up without deleting worlds`() {
        // Seed an existing user world that must NEVER be touched by startup repair
        val existingWorldDir = WorldSaveManager.resolveNewWorldFolder(context, "SafeWorld")
        val seedMgr = WorldSaveManager(existingWorldDir)
        seedMgr.saveLevelDataSync(
            WorldSaveData(
                worldName = "SafeWorld",
                seed = 777L,
                gamemode = GameMode.SURVIVAL,
                worldType = WorldType.FLAT,
                playerX = 24.5,
                playerY = 6.0,
                playerZ = 24.5,
                playerYaw = 0f,
                playerPitch = 0f,
                folderName = existingWorldDir.name
            )
        )

        val engine = TessellateEngine(context, autoInitialize = false)
        val reported = mutableListOf<WatchdogIssue>()
        val watchdog = StartupWatchdog(context, engine) { issue ->
            reported.add(issue)
        }
        try {
            watchdog.recordStage(StartupStage.SHELL_CREATED)
            watchdog.recordStage(StartupStage.WATCHDOG_ACTIVE)
            watchdog.recordStage(StartupStage.ENGINE_CONSTRUCTED)

            // Engine construction with autoInitialize=false must not yet initialize startup
            assertFalse(engine.isStartupInitialized)
            engine.onStartupStageChanged = { stage, err -> watchdog.recordStage(stage, err) }

            engine.testRegistryInitHook = {
                throw IllegalStateException("Injected registry init crash")
            }

            val startedOk = watchdog.runProtectedEngineStartup()
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertFalse("Failed registry init must return false", startedOk)
            assertFalse("Partial startup must NOT mark engine initialized", engine.isStartupInitialized)
            assertFalse("Partial startup must NOT mark renderer initialized", engine.rendererInitialized)
            assertEquals(StartupStage.REGISTRY_INITIALIZING, engine.startupFailureStage)
            assertEquals(StartupFailureCategory.REGISTRY_OR_CONTENT, engine.startupFailureCategory)
            assertEquals(StartupStage.FAILED, engine.startupStage)
            assertEquals(1, reported.size)
            assertEquals(WatchdogIssueKind.REGISTRY_FAILURE, reported[0].kind)
            assertTrue(RecoveryAction.ENTER_SAFE_MODE in reported[0].supportedActions)
            assertTrue(RecoveryAction.OPEN_DIAGNOSTICS in reported[0].supportedActions)

            // Critical invariant: startup repair / failure NEVER deletes user worlds
            assertTrue("Existing user world must remain intact", File(existingWorldDir, "level.json").exists())
            assertEquals(1, WorldSaveManager.listSavedWorlds(context).size)
        } finally {
            watchdog.dispose()
            engine.onDestroy()
        }
    }

    @Test
    fun `renderer init failure cleans up partial GL handles and rejects false readiness`() {
        val engine = TessellateEngine(context, autoInitialize = false)
        val reported = mutableListOf<WatchdogIssue>()
        val watchdog = StartupWatchdog(context, engine) { reported.add(it) }
        try {
            engine.onStartupStageChanged = { stage, err -> watchdog.recordStage(stage, err) }
            engine.onStartupFailure = { err -> watchdog.notifyStartupFailure(err) }

            assertTrue(watchdog.runProtectedEngineStartup())
            assertTrue(engine.isStartupInitialized)

            engine.testRendererInitHook = {
                throw RuntimeException("Injected EGL shader compile failure")
            }
            engine.onSurfaceCreated()
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertFalse("Renderer failure must leave rendererInitialized=false", engine.rendererInitialized)
            assertFalse("Renderer failure must leave isStartupInitialized=false after cleanup", engine.isStartupInitialized)
            assertFalse(engine.hasRenderedFirstFrame)
            assertEquals(StartupStage.RENDERER_INITIALIZING, engine.startupFailureStage)
            assertEquals(StartupFailureCategory.GL_RENDERER_INIT, engine.startupFailureCategory)
            assertEquals(1, reported.size)
            assertEquals(WatchdogIssueKind.RENDERER_FAILURE, reported[0].kind)
        } finally {
            watchdog.dispose()
            engine.onDestroy()
        }
    }

    @Test
    fun `bounded retry loop prevents infinite retries and corrupt attempt marker self-heals`() {
        // Corrupt the marker file prior to startup; StartupWatchdog must self-heal it without blocking
        val marker = File(context.filesDir, StartupWatchdog.ATTEMPT_MARKER_FILENAME)
        marker.writeText("{corrupt_marker_json!!!")

        val engine = TessellateEngine(context, autoInitialize = false)
        val reported = mutableListOf<WatchdogIssue>()
        val watchdog = StartupWatchdog(context, engine) { reported.add(it) }
        try {
            assertFalse("Malformed attempt marker should self-heal cleanly", marker.exists())

            engine.onStartupStageChanged = { stage, err -> watchdog.recordStage(stage, err) }
            engine.testRegistryInitHook = { throw IllegalStateException("Deterministic crash") }

            watchdog.runProtectedEngineStartup()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, reported.size)
            var currentIssue = reported[0]
            assertEquals(1, currentIssue.attemptCount)
            assertTrue(RecoveryAction.RETRY in currentIssue.supportedActions)

            // Retry #1 -> fails deterministically, increments attempts to 2 (>= MAX_RETRY_ATTEMPTS), drops RETRY
            val res1 = watchdog.executeAction(currentIssue, RecoveryAction.RETRY)
            assertTrue(res1 is RecoveryActionResult.ShowIssue)
            currentIssue = (res1 as RecoveryActionResult.ShowIssue).nextIssue
            assertEquals(2, currentIssue.attemptCount)
            assertFalse("Retry must no longer be offered once MAX_RETRY_ATTEMPTS reached", RecoveryAction.RETRY in currentIssue.supportedActions)
            assertTrue(RecoveryAction.ENTER_SAFE_MODE in currentIssue.supportedActions)

            // Retry #2 (if invoked programmatically) is bounded and never loops endlessly
            val res2 = watchdog.executeAction(currentIssue, RecoveryAction.RETRY)
            assertTrue(res2 is RecoveryActionResult.ShowIssue)
            val loopBlocked = (res2 as RecoveryActionResult.ShowIssue).nextIssue
            assertTrue(loopBlocked.attemptCount > StartupWatchdog.MAX_RETRY_ATTEMPTS)
            assertFalse(RecoveryAction.RETRY in loopBlocked.supportedActions)
        } finally {
            watchdog.dispose()
            engine.onDestroy()
        }
    }

    @Test
    fun `Safe Mode recovers cleanly without overwriting settings json and exits via Restart Normally`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            val engine = activity.surfaceView!!.engine
            val customSettings = GameSettings(
                renderDistance = 7,
                fov = 95f,
                mipmapping = true,
                anisotropicFiltering = true,
                parallelChunkMeshing = true,
                asyncMeshPrebuild = true,
                enableNanoTimeProfiler = true
            )
            engine.settingsManager.repairAndSaveBlocking(customSettings)
            engine.applySettings(customSettings)
            val preSafeDiskText = engine.settingsManager.settingsFile.readText()

            // Force Safe Mode via watchdog recovery action
            val rendererIssue = WatchdogIssue(
                kind = WatchdogIssueKind.RENDERER_FAILURE,
                displayFilePath = "renderer / OpenGL setup",
                detailText = "Simulated GPU fault",
                failedStage = StartupStage.RENDERER_INITIALIZING,
                failureCategory = StartupFailureCategory.GL_RENDERER_INIT,
                supportedActions = listOf(
                    RecoveryAction.RETRY,
                    RecoveryAction.ENTER_SAFE_MODE,
                    RecoveryAction.OPEN_DIAGNOSTICS,
                    RecoveryAction.CLOSE_APP
                )
            )
            activity.watchdogOverlay.show(rendererIssue)
            assertTrue(activity.watchdogOverlay.isVisible)
            assertEquals(View.VISIBLE, activity.watchdogOverlay.safeModeButton.visibility)

            activity.watchdogOverlay.safeModeButton.performClick()
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertFalse(activity.watchdogOverlay.isVisible)
            assertTrue(engine.activeSafeModeConfig.enabled)
            assertTrue(activity.watchdogOverlay.isSafeModeBannerVisible)
            assertFalse("ASTC textures must be disabled in Safe Mode", engine.texturePipeline.allowAstcTextures)
            assertFalse("Mipmapping must be disabled in Safe Mode", engine.texturePipeline.mipmappingEnabled)
            assertFalse("Anisotropic filtering must be disabled in Safe Mode", engine.texturePipeline.anisotropicFilteringEnabled)
            assertFalse("Parallel meshing must be disabled in Safe Mode", engine.worldScene.worldRenderer.parallelMeshingEnabled)
            assertFalse("Async mesh prebuild must be disabled in Safe Mode", engine.worldScene.asyncMeshPrebuildEnabled)
            assertFalse("Profiler must be disabled in Safe Mode", engine.worldScene.profiler.enabled)

            // settings.json on disk must NOT be overwritten by ephemeral Safe Mode overrides
            assertEquals(preSafeDiskText, engine.settingsManager.settingsFile.readText())

            // Diagnostics report must remain accessible from recovery path
            val diagText = activity.startupWatchdog.generateDiagnosticsReport().formatPlainText()
            assertTrue(diagText.contains("Safe Mode: ACTIVE"))
            assertTrue(diagText.contains("Bypassed Features"))

            // Clicking "Restart Normally" exits Safe Mode, hides banner, restores user settings
            activity.watchdogOverlay.safeModeRestartNormalButton.performClick()
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertFalse(engine.activeSafeModeConfig.enabled)
            assertFalse(activity.watchdogOverlay.isSafeModeBannerVisible)
            assertTrue(engine.texturePipeline.allowAstcTextures)
            assertTrue(engine.texturePipeline.mipmappingEnabled)
            assertTrue(engine.worldScene.worldRenderer.parallelMeshingEnabled)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `multiple malformed startup files and pause resume freeze timer behave sequentially and reliably`() {
        val settingsFile = SettingsManager.resolveSettingsFile(context)
        settingsFile.parentFile?.mkdirs()
        settingsFile.writeText("{bad_settings")

        val layoutFile = File(context.filesDir, UiLayoutLoader.LAYOUT_FILE_NAME)
        layoutFile.writeText("{bad_layout")

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        try {
            assertTrue(activity.watchdogOverlay.isVisible)
            assertEquals(WatchdogIssueKind.MALFORMED_SETTINGS, activity.watchdogOverlay.currentIssue?.kind)

            // Repair #1 (settings.json) immediately surfaces #2 (ui_layout.json)
            activity.watchdogOverlay.replaceButton.performClick()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertTrue(activity.watchdogOverlay.isVisible)
            assertEquals(WatchdogIssueKind.MALFORMED_UI_LAYOUT, activity.watchdogOverlay.currentIssue?.kind)

            // Repair #2 restores ui_layout.json and hides overlay
            activity.watchdogOverlay.replaceButton.performClick()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertFalse(activity.watchdogOverlay.isVisible)

            // Pausing activity disarms freeze timer so backgrounded app never falsely flags TESSELLATE FROZE
            val engine = activity.surfaceView!!.engine
            val pauseIssues = mutableListOf<WatchdogIssue>()
            val timedWatchdog = StartupWatchdog(context, engine, freezeTimeoutMs = 200L) {
                pauseIssues.add(it)
            }
            timedWatchdog.start()
            timedWatchdog.onActivityPaused()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350L))
            assertTrue("Paused watchdog must not fire freeze timeout", pauseIssues.isEmpty())

            // Resuming re-arms freeze timer when first frame hasn't arrived yet
            timedWatchdog.onActivityResumed()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(260L))
            assertEquals(1, pauseIssues.size)
            assertEquals(WatchdogIssueKind.STARTUP_FREEZE, pauseIssues[0].kind)
            timedWatchdog.dispose()
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `settings primary vs backup recovery selects valid backup consistently and fault-injection preserves valid state`() {
        val manager = SettingsManager(context)
        val firstGood = GameSettings(renderDistance = 8, fov = 88f, sensitivity = 0.65f)
        val secondGood = GameSettings(renderDistance = 11, fov = 102f, sensitivity = 0.90f)

        assertTrue(manager.repairAndSaveBlocking(firstGood))
        // Second save retains firstGood as settings.json.bak
        val saveJob = manager.saveSettings(secondGood)
        while (!saveJob.isCompleted) {
            Thread.sleep(5)
        }
        val bakFile = File(manager.settingsFile.parentFile, "${manager.settingsFile.name}.bak")
        assertTrue("Valid previous settings.json must be retained in .bak", bakFile.exists())

        // Corrupt primary settings.json -> BOTH inspectSettingsFile & loadSettingsWithOutcomeBlocking must select .bak
        manager.settingsFile.writeText("{corrupted_primary_json!!!")
        val inspection = manager.inspectSettingsFile()
        assertTrue(inspection is SettingsManager.SettingsValidationResult.Malformed)
        val malformed = inspection as SettingsManager.SettingsValidationResult.Malformed
        assertTrue(malformed.hasValidBackup)
        assertEquals(firstGood, malformed.repairedSettings)
        assertTrue(RecoveryAction.RESTORE_SETTINGS_BACKUP in StartupWatchdog.supportedActionsFor(
            StartupFailureCategory.SETTINGS_INTEGRITY, 1, malformed.hasValidBackup, false
        ))

        val loaded = manager.loadSettingsWithOutcomeBlocking()
        assertEquals(SettingsManager.SettingsLoadSource.BACKUP, loaded.source)
        assertEquals(firstGood, loaded.settings)

        // Fault-injection across every SettingsWriteStage leaves a valid readable primary or backup
        assertTrue(manager.repairAndSaveBlocking(secondGood))
        val targetCandidate = GameSettings(renderDistance = 14, fov = 70f)
        for (stage in SettingsManager.SettingsWriteStage.entries) {
            if (stage == SettingsManager.SettingsWriteStage.DURING_BACKUP_RESTORE ||
                stage == SettingsManager.SettingsWriteStage.BEFORE_BACKUP_CLEANUP
            ) {
                continue
            }
            manager.testForceBackupSwapFallback = false
            manager.testFailOnTargetRename = false
            manager.testWriteBoundaryHook = { hitStage, _, _ ->
                if (hitStage == stage) {
                    throw IOException("Injected settings failure at $stage")
                }
            }
            val j = manager.saveSettings(targetCandidate)
            while (!j.isCompleted) Thread.sleep(5)

            val outcomeAfter = manager.loadSettingsWithOutcomeBlocking()
            assertTrue(
                "At stage $stage, valid settings must remain loadable (source=${outcomeAfter.source})",
                outcomeAfter.source == SettingsManager.SettingsLoadSource.PRIMARY ||
                    outcomeAfter.source == SettingsManager.SettingsLoadSource.BACKUP
            )
            assertEquals(secondGood, outcomeAfter.settings)
        }

        // Inject target rename failure under backup-swap fallback -> restores primary cleanly
        manager.testWriteBoundaryHook = null
        manager.testForceBackupSwapFallback = true
        manager.testFailOnTargetRename = true
        val swapFailJob = manager.saveSettings(targetCandidate)
        while (!swapFailJob.isCompleted) Thread.sleep(5)
        assertEquals(secondGood, manager.loadSettingsWithOutcomeBlocking().settings)
    }

    @Test
    fun `world save protocol fault injection and migration journal recovery preserve valid recoverable state`() {
        val worldDir = WorldSaveManager.resolveNewWorldFolder(context, "FaultInjectWorld")
        val saveManager = WorldSaveManager(worldDir)
        val v1 = WorldSaveData(
            worldName = "FaultInjectWorld",
            seed = 123L,
            gamemode = GameMode.SURVIVAL,
            worldType = WorldType.FLAT,
            playerX = 12.0,
            playerY = 6.0,
            playerZ = 14.0,
            playerYaw = 0f,
            playerPitch = 0f,
            folderName = worldDir.name
        )
        assertTrue(saveManager.saveLevelDataSync(v1))

        val v2 = v1.copy(playerX = 99.0, lastSavedEpochMs = v1.lastSavedEpochMs + 1000L)
        // Fault-inject every AtomicWriteStage during level.json save
        for (stage in WorldSaveManager.AtomicWriteStage.entries) {
            if (stage == WorldSaveManager.AtomicWriteStage.BEFORE_BACKUP_CLEANUP ||
                stage == WorldSaveManager.AtomicWriteStage.DURING_BACKUP_RESTORE
            ) {
                continue
            }
            saveManager.testForceBackupSwapFallback = false
            saveManager.testFailOnTargetRename = false
            saveManager.testWriteBoundaryHook = { hitStage, target, _ ->
                if (hitStage == stage && target.name == WorldSaveManager.LEVEL_FILE_NAME) {
                    throw IOException("Injected world failure at $stage")
                }
            }
            val ok = saveManager.saveLevelDataSync(v2)
            assertFalse("Expected failure at $stage", ok)
            val recovered = WorldSaveManager.parseLevelDataWithSource(saveManager.levelFile)
            assertNotNull("World metadata must remain recoverable after failure at $stage", recovered)
            assertEquals(v1.playerX, recovered!!.data.playerX, 1e-4)
        }

        // Inject target rename failure during backup-swap fallback -> restores primary v1 cleanly
        saveManager.testWriteBoundaryHook = null
        saveManager.testForceBackupSwapFallback = true
        saveManager.testFailOnTargetRename = true
        assertFalse(saveManager.saveLevelDataSync(v2))
        val recoveredAfterSwapFail = WorldSaveManager.parseLevelDataWithSource(saveManager.levelFile)
        assertNotNull(recoveredAfterSwapFail)
        assertEquals(v1.playerX, recoveredAfterSwapFail!!.data.playerX, 1e-4)

        // Clear fault flags and verify backup fallback works when primary level.json is externally corrupted
        saveManager.testForceBackupSwapFallback = false
        saveManager.testFailOnTargetRename = false
        assertTrue(saveManager.saveLevelDataSync(v2))
        saveManager.levelFile.writeText("{corrupt_level_json")
        val fallbackResult = WorldSaveManager.parseLevelDataWithSource(saveManager.levelFile)
        assertNotNull(fallbackResult)
        assertEquals(WorldSaveManager.LevelDataSource.BACKUP, fallbackResult!!.source)
        assertEquals(v1.playerX, fallbackResult.data.playerX, 1e-4)

        // Migration journal crash recovery across interrupted Phase 2
        val migDir = WorldSaveManager.resolveNewWorldFolder(context, "MigrationRecoverWorld")
        val migChunksDir = File(migDir, WorldSaveManager.CHUNKS_DIR_NAME).apply { mkdirs() }
        val legacyChunkFile = File(migChunksDir, "c_10_0_0.bin")
        val sampleChunk = Chunk(10, 0, 0).apply { setBlock(1, 1, 1, BlockType.STONE) }
        legacyChunkFile.writeBytes(com.nitrous.tessellate.save.OsmiumCodec.encode(sampleChunk.blocks))

        val interruptedMigMgr = WorldSaveManager(migDir)
        interruptedMigMgr.testMigrationStageHook = { stage ->
            if (stage == "PHASE2_AFTER_ORIG") {
                throw RuntimeException("Simulated process death mid-migration")
            }
        }
        try {
            interruptedMigMgr.migrateLegacyChunkFilenames()
        } catch (_: RuntimeException) {
        }
        assertTrue("Migration journal must remain after Phase 2 interruption", File(migChunksDir, WorldSaveManager.MIGRATION_JOURNAL_NAME).exists())

        // Fresh manager recovers automatically from the journal without losing the chunk
        val recoveredMigMgr = WorldSaveManager(migDir)
        val report = recoveredMigMgr.migrateLegacyChunkFilenames()
        assertTrue(report.recoveredFromJournal)
        val loadedChunkBytes = recoveredMigMgr.loadChunkBytes(ChunkPos(10, 0, 0))
        assertNotNull("Chunk bytes must survive interrupted migration via journal recovery", loadedChunkBytes)
    }

    @Test
    fun `single lifecycle save owner avoids duplicate blocking IO and swipe-away mid-save relaunches cleanly`() {
        val ioExecutor = Executors.newSingleThreadExecutor()
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        val saveStartedLatch = CountDownLatch(1)
        val releaseSaveLatch = CountDownLatch(1)

        try {
            val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
            val activity = controller.get()
            val engine = activity.surfaceView!!.engine

            // Start a real session and modify a block so state must persist
            engine.startWorldSession(
                WorldSession(
                    name = "SwipeMidSaveWorld",
                    gamemode = GameMode.SURVIVAL,
                    worldType = WorldType.FLAT,
                    seed = 555L
                )
            )
            engine.setAppState(AppState.PLAYING)
            engine.worldScene.world.setBlock(24, 5, 24, BlockType.COBBLESTONE)

            val saveMgr = engine.worldScene.saveManager!!
            // Verify baseline valid v1 save exists before mid-save interruption
            engine.worldScene.saveCurrentWorld(blocking = true)
            assertEquals(0, engine.lifecycleSaveDispatchCount)

            // Inject slow second write to simulate swiping app away mid-save during onPause + onDestroy
            saveMgr.testWriteBoundaryHook = { stage, target, _ ->
                if (stage == WorldSaveManager.AtomicWriteStage.DURING_TMP_WRITE &&
                    target.name == WorldSaveManager.LEVEL_FILE_NAME
                ) {
                    saveStartedLatch.countDown()
                    releaseSaveLatch.await(3, TimeUnit.SECONDS)
                }
            }

            // Single lifecycle ownership: pause + stop + destroy must enqueue only ONE checkpoint save!
            engine.onPause()
            assertTrue("onPause must start async save without blocking main thread", saveStartedLatch.await(2, TimeUnit.SECONDS))
            controller.stop().destroy()

            assertEquals(
                "Pause + activity destroy + engine destroy must dispatch strictly 1 deduplicated checkpoint save",
                1,
                engine.lifecycleSaveDispatchCount
            )
            assertFalse(
                "MainActivity.onDestroy must never block waiting on in-flight disk writes",
                engine.lastLifecycleSaveJob?.isCompleted == true && releaseSaveLatch.count > 0
            )

            // Allow interrupted writer to release cleanly (or even simulate an unpromoted .tmp remaining on disk)
            releaseSaveLatch.countDown()
            saveMgr.flushBlocking()
            val strayTmp = File(saveMgr.worldDir, "level.json.tmp")
            strayTmp.writeText("{partial_corrupted_tmp_from_kill")

            // CRITICAL ACCEPTANCE TEST: Relaunch fresh MainActivity -> boots cleanly with 0 bricking and valid world!
            val relaunchController = Robolectric.buildActivity(MainActivity::class.java).setup()
            val relaunched = relaunchController.get()
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertFalse("Relaunched app after mid-save swipe-away must boot cleanly without watchdog brick", relaunched.watchdogOverlay.isVisible)
            assertEquals(AppState.MENU, relaunched.surfaceView!!.engine.currentAppState)
            val savedWorlds = WorldSaveManager.listSavedWorlds(context)
            assertTrue("Saved world must still be present and loadable after relaunch", savedWorlds.any { it.worldName == "SwipeMidSaveWorld" })
            relaunchController.pause().stop().destroy()
        } finally {
            releaseSaveLatch.countDown()
            ioDispatcher.close()
            ioExecutor.shutdownNow()
        }
    }
}
