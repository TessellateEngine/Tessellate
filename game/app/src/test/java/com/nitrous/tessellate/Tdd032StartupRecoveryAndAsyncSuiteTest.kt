// Total tests in this file: 21
package com.nitrous.tessellate

import android.content.Context
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.core.AppState
import com.nitrous.tessellate.core.LifecycleSaveReason
import com.nitrous.tessellate.core.SceneMode
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.registry.AndroidContentAssetSource
import com.nitrous.tessellate.registry.AndroidRegistryBootstrap
import com.nitrous.tessellate.save.ChunkFilenameCodec
import com.nitrous.tessellate.save.PreparedWorldLoadResult
import com.nitrous.tessellate.save.TmcfFormat
import com.nitrous.tessellate.save.TmcfPos
import com.nitrous.tessellate.save.WorldSaveData
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.settings.GameSettings
import com.nitrous.tessellate.settings.SettingsManager
import com.nitrous.tessellate.ui.BitmapFontRenderer
import com.nitrous.tessellate.ui.UiLayoutLoader
import com.nitrous.tessellate.ui.WorldLoadStage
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
import com.nitrous.tessellate.world.ChunkMesh
import com.nitrous.tessellate.world.ChunkPos
import com.nitrous.tessellate.world.GameMode
import com.nitrous.tessellate.world.World
import com.nitrous.tessellate.world.WorldSession
import com.nitrous.tessellate.world.WorldType
import java.io.File
import java.io.IOException
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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

// --- Merged from StartupWatchdogTest.kt (6 tests) ---
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StartupWatchdogTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        cleanStartupFiles()
    }

    @After
    fun tearDown() {
        cleanStartupFiles()
    }

    private fun cleanStartupFiles() {
        val settingsFile = SettingsManager.resolveSettingsFile(context)
        settingsFile.delete()
        File(settingsFile.parentFile, "${settingsFile.name}.bak").delete()
        File(settingsFile.parentFile, "${settingsFile.name}.tmp").delete()

        val cborFile = AndroidContentAssetSource(context).getCborCacheFile()
        if (cborFile != null) {
            cborFile.delete()
            File(cborFile.parentFile, "${cborFile.name}.bak").delete()
            File(cborFile.parentFile, "${cborFile.name}.tmp").delete()
        }

        File(context.filesDir, UiLayoutLoader.LAYOUT_FILE_NAME).delete()
        File(context.filesDir, BitmapFontRenderer.FONT_CONFIG_RELATIVE_PATH).delete()
    }

    @Test
    fun `healthy startup keeps watchdog overlay hidden`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertFalse("Watchdog overlay should remain hidden on clean startup", activity.watchdogOverlay.isVisible)
        controller.pause().stop().destroy()
    }

    @Test
    fun `malformed settings json immediately opens TESSELLATE FROZE dialog and Replace restores repaired values`() {
        val settingsFile = SettingsManager.resolveSettingsFile(context)
        settingsFile.parentFile?.mkdirs()
        // Partially broken JSON: fov is valid (92.0), renderDistance is invalid string ("broken_value")
        settingsFile.writeText(
            """
            {
              "fov": 92.0,
              "renderDistance": "broken_value",
              "viewBobbing": false
            }
            """.trimIndent()
        )

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertTrue("Watchdog overlay must open immediately when settings.json is malformed", activity.watchdogOverlay.isVisible)
        assertEquals("No Progress Detected", activity.watchdogOverlay.titleText.text.toString())
        assertEquals(
            "File: settings.json\nWas MALFORMED",
            activity.watchdogOverlay.messageText.text.toString()
        )
        assertEquals("Replace", activity.watchdogOverlay.replaceButton.text.toString())
        assertEquals(
            "Replace with repaired version or default settings",
            activity.watchdogOverlay.replaceCaptionText.text.toString()
        )
        assertEquals("Close", activity.watchdogOverlay.closeButton.text.toString())
        assertEquals("Closes app", activity.watchdogOverlay.closeCaptionText.text.toString())

        // Tapping Replace should repair the file, salvage valid fields, and dismiss the overlay
        activity.watchdogOverlay.replaceButton.performClick()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertFalse("Watchdog overlay should dismiss after Replace repairs settings.json", activity.watchdogOverlay.isVisible)
        val engine = activity.surfaceView!!.engine
        assertEquals(92.0f, engine.currentSettings.fov, 1e-4f)
        assertEquals(GameSettings().renderDistance, engine.currentSettings.renderDistance)
        assertFalse(engine.currentSettings.viewBobbing)

        val validationAfter = SettingsManager(context).inspectSettingsFile()
        assertTrue(
            "Repaired settings.json on disk must pass strict validation",
            validationAfter is SettingsManager.SettingsValidationResult.Valid
        )

        controller.pause().stop().destroy()
    }

    @Test
    fun `unparseable settings json replaces with default settings when Replace is clicked`() {
        val settingsFile = SettingsManager.resolveSettingsFile(context)
        settingsFile.parentFile?.mkdirs()
        settingsFile.writeText("{not_valid_json_at_all!!!")

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertTrue(activity.watchdogOverlay.isVisible)
        assertTrue(activity.watchdogOverlay.messageText.text.toString().contains("settings.json"))
        assertFalse(activity.watchdogOverlay.messageText.text.toString().contains("../../"))
        assertTrue(activity.watchdogOverlay.messageText.text.toString().contains("Was MALFORMED"))

        activity.watchdogOverlay.replaceButton.performClick()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertFalse(activity.watchdogOverlay.isVisible)
        val reloaded = SettingsManager(context).inspectSettingsFile()
        assertTrue(reloaded is SettingsManager.SettingsValidationResult.Valid)
        assertEquals(GameSettings(), (reloaded as SettingsManager.SettingsValidationResult.Valid).settings)

        controller.pause().stop().destroy()
    }

    @Test
    fun `Close button on TESSELLATE FROZE dialog closes the app`() {
        val settingsFile = SettingsManager.resolveSettingsFile(context)
        settingsFile.parentFile?.mkdirs()
        settingsFile.writeText("") // 0-byte empty malformed settings file

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertTrue(activity.watchdogOverlay.isVisible)

        activity.watchdogOverlay.closeButton.performClick()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertTrue("Clicking Close must finish the activity", activity.isFinishing)
    }

    @Test
    fun `loading freeze timer triggers TESSELLATE FROZE when no first frame arrives before timeout`() {
        val engine = TessellateEngine(context)
        val detectedIssues = mutableListOf<WatchdogIssue>()
        val watchdog = StartupWatchdog(
            context = context,
            engine = engine,
            freezeTimeoutMs = 250L,
            onIssueDetected = { issue -> detectedIssues.add(issue) }
        )

        watchdog.start()
        assertTrue("Should not trigger freeze before timeout when files are valid", detectedIssues.isEmpty())

        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300L))
        assertEquals(1, detectedIssues.size)
        assertEquals(WatchdogIssueKind.STARTUP_FREEZE, detectedIssues[0].kind)
        assertEquals("No Progress Detected", detectedIssues[0].title)

        // When first frame renders cleanly, a fresh watchdog cancels its timer and stays quiet
        val detectedAfterFrame = mutableListOf<WatchdogIssue>()
        val healthyWatchdog = StartupWatchdog(
            context = context,
            engine = engine,
            freezeTimeoutMs = 250L,
            onIssueDetected = { issue -> detectedAfterFrame.add(issue) }
        )
        healthyWatchdog.start()
        engine.onSurfaceChanged(1280, 720)
        engine.onDrawFrame()
        healthyWatchdog.notifyFirstFrameRendered()

        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350L))
        assertTrue("Watchdog timer must disarm once first frame renders", detectedAfterFrame.isEmpty())

        watchdog.dispose()
        healthyWatchdog.dispose()
        engine.onDestroy()
    }

    @Test
    fun `corrupted cbor registry cache is detected and cleared on Replace`() {
        val cborFile = requireNotNull(AndroidContentAssetSource(context).getCborCacheFile())
        cborFile.parentFile?.mkdirs()
        cborFile.writeBytes(byteArrayOf(0x01, 0x02, 0x03, 0x7F))

        val engine = TessellateEngine(context)
        val issue = StartupWatchdog.inspectStartupFiles(context, engine.settingsManager)
        assertNotNull("Corrupt data.cbor should be flagged by watchdog", issue)
        assertEquals(WatchdogIssueKind.MALFORMED_CBOR_CACHE, issue!!.kind)
        assertEquals("Was MALFORMED", issue.statusLine)

        val repaired = StartupWatchdog.applyReplacementRepair(context, engine, issue)
        assertTrue("Cache rebuild repair should succeed", repaired)

        val postRepairIssue = StartupWatchdog.inspectStartupFiles(context, engine.settingsManager)
        assertNull("After Replace, startup files must pass cleanly", postRepairIssue)

        engine.onDestroy()
    }
}

// --- Merged from Tdd032AsyncTransitionsTest.kt (7 tests) ---
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd032AsyncTransitionsTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AndroidRegistryBootstrap.initialize(context = context, forceReinitialize = true)
        WorldSaveManager.getSavesRootDir(context).deleteRecursively()
        SettingsManager.resolveSettingsFile(context).delete()
    }

    @After
    fun tearDown() {
        WorldSaveManager.getSavesRootDir(context).deleteRecursively()
        SettingsManager.resolveSettingsFile(context).delete()
    }

    private fun awaitCondition(timeoutMs: Long = 5000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(10)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Timed out after ${timeoutMs}ms waiting for async condition", condition())
    }

    private fun tapButton(engine: TessellateEngine, x: Float, y: Float, t: Long) {
        val down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(t, t + 20, MotionEvent.ACTION_UP, x, y, 0)
        engine.onTouchEvent(down)
        engine.onTouchEvent(up)
        down.recycle()
        up.recycle()
    }

    private fun createSavedWorldOnDisk(name: String, blockEdit: Pair<Int, BlockType>? = null): Pair<File, WorldSaveData> {
        val engine = TessellateEngine(context)
        engine.onSurfaceChanged(1920, 1080)
        try {
            engine.startWorldSession(
                WorldSession(
                    name = name,
                    gamemode = GameMode.SURVIVAL,
                    worldType = WorldType.FLAT,
                    seed = 2026L
                )
            )
            if (blockEdit != null) {
                engine.worldScene.world.setBlock(24, blockEdit.first, 24, blockEdit.second)
            }
            engine.saveAndQuitToWorldSelect()
            val dir = WorldSaveManager.resolveExistingWorldFolder(context, name)
            val saved = WorldSaveManager.listSavedWorlds(context).first { it.worldName == name }
            return dir to saved
        } finally {
            engine.onDestroy()
        }
    }

    @Test
    fun `async Save and Quit keeps UI responsive under blocked IO, ignores duplicate taps and back, and completes cleanly`() {
        val engine = TessellateEngine(context)
        engine.onSurfaceChanged(1920, 1080)
        val ioStarted = CountDownLatch(1)
        val releaseIo = CountDownLatch(1)
        try {
            engine.startWorldSession(
                WorldSession(
                    name = "AsyncQuitWorld",
                    gamemode = GameMode.SURVIVAL,
                    worldType = WorldType.FLAT,
                    seed = 42L
                )
            )
            engine.worldScene.world.setBlock(24, 5, 24, BlockType.GLASS)
            val saveMgr = engine.worldScene.saveManager!!
            saveMgr.testWriteBoundaryHook = { stage, target, _ ->
                if (stage == WorldSaveManager.AtomicWriteStage.DURING_TMP_WRITE &&
                    target.name == WorldSaveManager.LEVEL_FILE_NAME
                ) {
                    ioStarted.countDown()
                    releaseIo.await(4, TimeUnit.SECONDS)
                }
            }

            engine.setPaused(true)
            val pauseBtn = engine.uiRenderer.pauseScreen.saveAndQuitButton
            val t0 = SystemClock.uptimeMillis()

            // Tap 1 transitions immediately to SAVING_WORLD without blocking main thread
            tapButton(engine, pauseBtn.rect.centerX(), pauseBtn.rect.centerY(), t0)
            assertEquals(AppState.SAVING_WORLD, engine.currentAppState)
            assertTrue(engine.isSaveQuitInProgress)
            assertFalse(engine.uiRenderer.saveQuitScreen.isFailureDisplayed())

            // World session MUST remain alive until IO finishes
            assertNotNull(engine.worldScene.currentSession)
            assertFalse(engine.worldScene.world.isDestroyed)

            // Wait until IO worker is blocked mid-write
            assertTrue(ioStarted.await(2, TimeUnit.SECONDS))

            // Duplicate Save & Quit taps and lifecycle checkpoints must coalesce idempotently
            val d1 = engine.requestSaveAndQuitAsync()
            val d2 = engine.requestSaveAndQuitAsync()
            assertTrue("Repeated Save & Quit must reuse active deferred", d1 === d2)
            engine.onPause()

            // UI rendering remains responsive while disk IO is blocked
            engine.uiRenderer.renderUi(engine, SceneMode.WORLD, AppState.SAVING_WORLD, isPaused = false)
            assertEquals("Saving world & chunks...", engine.uiRenderer.saveQuitScreen.getCurrentStatusMessage())

            // Release blocked IO and await transition to WORLD_SELECT
            releaseIo.countDown()
            awaitCondition { engine.currentAppState == AppState.WORLD_SELECT }

            assertFalse(engine.isSaveQuitInProgress)
            assertNull(engine.worldScene.currentSession)
            assertTrue(engine.worldScene.world.isDestroyed)
        } finally {
            releaseIo.countDown()
            engine.onDestroy()
        }
    }

    @Test
    fun `MainActivity ignores back during in-flight Save and Quit and recovers cleanly on IO failure`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val engine = activity.surfaceView!!.engine
        engine.onSurfaceChanged(1920, 1080)

        val ioStarted = CountDownLatch(1)
        val releaseIo = CountDownLatch(1)
        try {
            engine.startWorldSession(
                WorldSession(
                    name = "FailQuitWorld",
                    gamemode = GameMode.SURVIVAL,
                    worldType = WorldType.FLAT,
                    seed = 99L
                )
            )
            // Persist baseline valid save first
            engine.worldScene.saveCurrentWorld(blocking = true)
            engine.worldScene.world.setBlock(24, 5, 24, BlockType.STONE)

            val saveMgr = engine.worldScene.saveManager!!
            saveMgr.testFailOnTargetRename = true
            saveMgr.testWriteBoundaryHook = { stage, target, _ ->
                if (stage == WorldSaveManager.AtomicWriteStage.BEFORE_SYNC &&
                    target.name == WorldSaveManager.LEVEL_FILE_NAME
                ) {
                    ioStarted.countDown()
                    releaseIo.await(3, TimeUnit.SECONDS)
                }
            }

            engine.requestSaveAndQuitAsync()
            assertEquals(AppState.SAVING_WORLD, engine.currentAppState)
            assertTrue(ioStarted.await(2, TimeUnit.SECONDS))

            // Back press while saving is in progress must NOT abort or discard state
            activity.onBackPressedDispatcher.onBackPressed()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(AppState.SAVING_WORLD, engine.currentAppState)

            // Let IO fail cleanly
            releaseIo.countDown()
            awaitCondition {
                !engine.isSaveQuitInProgress && engine.uiRenderer.saveQuitScreen.isFailureDisplayed()
            }

            // Failure must NOT transition to WORLD_SELECT and must keep active session + previous valid save intact
            assertEquals(AppState.SAVING_WORLD, engine.currentAppState)
            assertNotNull(engine.worldScene.currentSession)
            assertFalse(engine.worldScene.world.isDestroyed)
            assertEquals(BlockType.STONE, engine.worldScene.world.getBlock(24, 5, 24))
            assertNotNull("Existing committed level.json must remain valid", WorldSaveManager.parseLevelDataWithSource(saveMgr.levelFile))

            // Clicking Return to World restores paused gameplay with session intact
            val sqScreen = engine.uiRenderer.saveQuitScreen
            assertTrue(sqScreen.retryButton.enabled)
            assertTrue(sqScreen.returnToWorldButton.enabled)
            val t0 = SystemClock.uptimeMillis()
            tapButton(engine, sqScreen.returnToWorldButton.rect.centerX(), sqScreen.returnToWorldButton.rect.centerY(), t0)
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertEquals(AppState.PLAYING, engine.currentAppState)
            assertTrue(engine.isPaused)
            assertEquals(BlockType.STONE, engine.worldScene.world.getBlock(24, 5, 24))

            // Now clear injected fault, start Save & Quit -> fails? No, succeeds! First test Retry from failure once more:
            engine.requestSaveAndQuitAsync()
            awaitCondition {
                !engine.isSaveQuitInProgress && engine.uiRenderer.saveQuitScreen.isFailureDisplayed()
            }
            saveMgr.testFailOnTargetRename = false
            saveMgr.testWriteBoundaryHook = null
            tapButton(engine, sqScreen.retryButton.rect.centerX(), sqScreen.retryButton.rect.centerY(), t0 + 200)

            awaitCondition { engine.currentAppState == AppState.WORLD_SELECT }
            assertNull(engine.worldScene.currentSession)
        } finally {
            releaseIo.countDown()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `staged async world loading executes IO and CPU stages off main thread and restores valid backup without mutating disk`() {
        val (worldDir, savedData) = createSavedWorldOnDisk("StagedBackupWorld", blockEdit = 5 to BlockType.GLASS)
        val mgr = WorldSaveManager(worldDir)
        // Save a second time so level.json.bak exists cleanly, then corrupt primary level.json
        assertTrue(mgr.saveLevelDataSync(savedData.copy(lastSavedEpochMs = savedData.lastSavedEpochMs + 500L)))
        val primaryLevel = File(worldDir, WorldSaveManager.LEVEL_FILE_NAME)
        primaryLevel.writeText("{corrupt_primary_level")
        val primaryModifiedBefore = primaryLevel.lastModified()

        val engine = TessellateEngine(context)
        engine.onSurfaceChanged(1920, 1080)
        val workerStagesSeen = mutableListOf<WorldLoadStage>()
        val sawMainThreadWorker = AtomicBoolean(false)
        try {
            engine.testWorldLoadWorkerHook = { stage ->
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    sawMainThreadWorker.set(true)
                }
                synchronized(workerStagesSeen) {
                    workerStagesSeen.add(stage)
                }
            }

            engine.requestLoadSavedWorldAsync(savedData)
            assertEquals(AppState.LOADING_WORLD, engine.currentAppState)

            awaitCondition { engine.currentAppState == AppState.PLAYING }

            assertFalse("Async world loader Stages 1-3 must never run on main thread", sawMainThreadWorker.get())
            assertTrue(workerStagesSeen.contains(WorldLoadStage.VALIDATING_METADATA))
            assertTrue(workerStagesSeen.contains(WorldLoadStage.LOADING_CHUNKS))
            assertTrue(workerStagesSeen.contains(WorldLoadStage.PREPARING_SPAWN_TERRAIN))
            assertEquals(BlockType.GLASS, engine.worldScene.world.getBlock(24, 5, 24))
            assertTrue("Loaded from backup without mutating corrupt primary prior to commit", primaryLevel.lastModified() == primaryModifiedBefore)
        } finally {
            engine.onDestroy()
        }
    }

    @Test
    fun `missing world, corrupt metadata, and corrupt chunk fail non-destructively without triggering startup brick`() {
        val (worldDir, savedData) = createSavedWorldOnDisk("CorruptChunkWorld", blockEdit = 5 to BlockType.STONE)
        val chunkFile = File(worldDir, "regions/${TmcfFormat.encodeFilename(TmcfPos.fromChunkPos(ChunkPos(1, 0, 1)))}")
        assertTrue(chunkFile.exists())

        val engine = TessellateEngine(context)
        engine.onSurfaceChanged(1920, 1080)
        try {
            val t0 = SystemClock.uptimeMillis()

            // 1. Corrupt chunk binary -> must fail cleanly WITHOUT renaming to .corrupt or deleting files!
            val originalChunkLen = chunkFile.length()
            chunkFile.writeBytes(byteArrayOf(0x7F, 0x11, 0x22, 0x33))
            engine.requestLoadSavedWorldAsync(savedData)
            awaitCondition { engine.uiRenderer.worldLoadingScreen.getErrorMessage() != null }

            assertEquals(AppState.LOADING_WORLD, engine.currentAppState)
            assertNull("World load failure must NOT set global startupFailure", engine.startupFailure)
            assertNull("Partial world must NOT become active", engine.worldScene.currentSession)
            assertTrue("Corrupt chunk file must NOT be renamed or mutated on failed load", chunkFile.exists())
            assertFalse(File(chunkFile.parentFile, "${chunkFile.name}.corrupt").exists())
            assertNotEquals(originalChunkLen, 0L)

            val backBtn = engine.uiRenderer.worldLoadingScreen.backButton
            assertTrue(backBtn.enabled)
            tapButton(engine, backBtn.rect.centerX(), backBtn.rect.centerY(), t0)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(AppState.WORLD_SELECT, engine.currentAppState)

            // 2. Both level.json and level.json.bak corrupt -> clean failure
            File(worldDir, WorldSaveManager.LEVEL_FILE_NAME).writeText("{broken")
            File(worldDir, "${WorldSaveManager.LEVEL_FILE_NAME}.bak").writeText("{also_broken")
            engine.requestLoadSavedWorldAsync(savedData)
            awaitCondition { engine.uiRenderer.worldLoadingScreen.getErrorMessage() != null }
            assertNull(engine.worldScene.currentSession)
            engine.dismissFailedWorldLoad()
            assertEquals(AppState.WORLD_SELECT, engine.currentAppState)

            // 3. Missing world folder -> clean failure
            val missing = savedData.copy(worldName = "DoesNotExist", folderName = "DoesNotExist")
            engine.requestLoadSavedWorldAsync(missing)
            awaitCondition { engine.uiRenderer.worldLoadingScreen.getErrorMessage() != null }
            assertNull(engine.worldScene.currentSession)
            engine.dismissFailedWorldLoad()
            assertEquals(AppState.WORLD_SELECT, engine.currentAppState)
        } finally {
            engine.onDestroy()
        }
    }

    @Test
    fun `cancelling async world load mid-IO and mid-CPU prep discards temp world cleanly without publishing`() {
        val (_, savedData) = createSavedWorldOnDisk("CancelableWorld")
        val ioExecutor = Executors.newSingleThreadExecutor()
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        val cpuExecutor = Executors.newSingleThreadExecutor()
        val cpuDispatcher = cpuExecutor.asCoroutineDispatcher()

        val engine = TessellateEngine(context)
        engine.onSurfaceChanged(1920, 1080)
        engine.worldLoadIoDispatcher = ioDispatcher
        engine.worldLoadCpuDispatcher = cpuDispatcher
        engine.setAppState(AppState.WORLD_SELECT)

        try {
            // A) Cancel mid-IO stage
            val ioReached = CountDownLatch(1)
            val ioRelease = CountDownLatch(1)
            engine.testWorldLoadWorkerHook = { stage ->
                if (stage == WorldLoadStage.LOADING_CHUNKS) {
                    ioReached.countDown()
                    ioRelease.await(3, TimeUnit.SECONDS)
                }
            }
            engine.requestLoadSavedWorldAsync(savedData)
            assertEquals(AppState.LOADING_WORLD, engine.currentAppState)
            assertTrue(ioReached.await(2, TimeUnit.SECONDS))

            val cancelBtn = engine.uiRenderer.worldLoadingScreen.cancelButton
            val t0 = SystemClock.uptimeMillis()
            tapButton(engine, cancelBtn.rect.centerX(), cancelBtn.rect.centerY(), t0)
            ioRelease.countDown()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(60)
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertEquals(AppState.WORLD_SELECT, engine.currentAppState)
            assertNull("Cancelled IO-stage load must not activate any world", engine.worldScene.currentSession)

            // B) Cancel mid-CPU preparation stage
            val cpuReached = CountDownLatch(1)
            val cpuRelease = CountDownLatch(1)
            engine.testWorldLoadWorkerHook = { stage ->
                if (stage == WorldLoadStage.PREPARING_SPAWN_TERRAIN) {
                    cpuReached.countDown()
                    cpuRelease.await(3, TimeUnit.SECONDS)
                }
            }
            engine.requestLoadSavedWorldAsync(savedData)
            assertTrue(cpuReached.await(2, TimeUnit.SECONDS))
            engine.cancelWorldLoading()
            cpuRelease.countDown()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(60)
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertEquals(AppState.WORLD_SELECT, engine.currentAppState)
            assertNull("Cancelled CPU-stage load must destroy temp world and never publish", engine.worldScene.currentSession)
        } finally {
            ioDispatcher.close()
            cpuDispatcher.close()
            ioExecutor.shutdownNow()
            cpuExecutor.shutdownNow()
            engine.onDestroy()
        }
    }

    @Test
    fun `Stage 4 GL upload failure rolls back uploaded meshes on GL thread without setting startupFailure`() {
        val (_, savedData) = createSavedWorldOnDisk("Stage4FailWorld", blockEdit = 5 to BlockType.COBBLESTONE)
        val engine = TessellateEngine(context)
        engine.onSurfaceChanged(1920, 1080)
        val hooksSeen = AtomicInteger(0)

        try {
            // Block auto headless commit so we can drive Stage 4 explicitly with isGlThread = true
            val loader = com.nitrous.tessellate.save.AsyncWorldLoader(
                context = context,
                graphicsBackend = engine.backend,
                texturePipeline = engine.texturePipeline
            )
            val prepared: PreparedWorldLoadResult = kotlinx.coroutines.runBlocking {
                loader.prepareWorldLoad(
                    generationId = 1L,
                    target = com.nitrous.tessellate.save.WorldLoadTarget.ExistingWorld(savedData),
                    renderDistance = 4,
                    onStageProgress = { _, _, _ -> }
                )
            }
            assertTrue("Prepared world must contain at least 2 non-empty chunk meshes", prepared.preparedMeshes.size >= 2)

            // Inject prepared load into engine and run Stage 4 GL upload directly on simulated GL thread
            val field = TessellateEngine::class.java.getDeclaredField("pendingPreparedWorldLoad").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val ref = field.get(engine) as java.util.concurrent.atomic.AtomicReference<PreparedWorldLoadResult?>
            val genField = TessellateEngine::class.java.getDeclaredField("worldLoadGen").apply { isAccessible = true }
            val gen = genField.get(engine) as java.util.concurrent.atomic.AtomicLong
            gen.set(1L)
            ref.set(prepared)
            engine.setAppState(AppState.LOADING_WORLD)

            engine.testGlUploadHook = { meshIndex ->
                hooksSeen.incrementAndGet()
                if (meshIndex == 1) {
                    throw RuntimeException("Simulated GL_OUT_OF_MEMORY during VBO upload")
                }
            }

            engine.stepPendingAsyncTransitions(isGlThread = true)

            assertEquals(2, hooksSeen.get())
            assertTrue("Prepared temp world must be destroyed cleanly on GL upload rollback", prepared.world.isDestroyed)
            assertNull("Failed Stage 4 upload must NOT activate partial session", engine.worldScene.currentSession)
            assertNull("World load Stage 4 failure must NOT escalate to global startupFailure", engine.startupFailure)
            assertEquals(AppState.LOADING_WORLD, engine.currentAppState)
            assertNotNull(engine.uiRenderer.worldLoadingScreen.getErrorMessage())
            assertTrue(engine.uiRenderer.worldLoadingScreen.backButton.enabled)

            // Every uploaded ChunkMesh handle must be released cleanly
            for (item in prepared.preparedMeshes) {
                assertEquals(0, item.mesh.opaqueVaoId)
                assertEquals(0, item.mesh.cutoutVaoId)
                assertEquals(0, item.mesh.translucentVaoId)
            }
        } finally {
            engine.onDestroy()
        }
    }

    @Test
    fun `rapid repeated world selections supersede prior generation and activate only latest world`() {
        val (_, worldA) = createSavedWorldOnDisk("RapidWorldA", blockEdit = 5 to BlockType.GLASS)
        val (_, worldB) = createSavedWorldOnDisk("RapidWorldB", blockEdit = 5 to BlockType.COBBLESTONE)

        val ioExecutor = Executors.newFixedThreadPool(2)
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        val engine = TessellateEngine(context)
        engine.onSurfaceChanged(1920, 1080)
        engine.worldLoadIoDispatcher = ioDispatcher

        val firstEnteredIo = CountDownLatch(1)
        val releaseFirstIo = CountDownLatch(1)
        val workerCount = AtomicInteger(0)

        try {
            engine.testWorldLoadWorkerHook = { stage ->
                if (stage == WorldLoadStage.VALIDATING_METADATA && workerCount.incrementAndGet() == 1) {
                    firstEnteredIo.countDown()
                    releaseFirstIo.await(3, TimeUnit.SECONDS)
                }
            }

            val gen1 = engine.requestLoadSavedWorldAsync(worldA)
            assertTrue(firstEnteredIo.await(2, TimeUnit.SECONDS))

            // Quickly select World B before World A finishes
            val gen2 = engine.requestLoadSavedWorldAsync(worldB)
            assertTrue(gen2 > gen1)
            releaseFirstIo.countDown()

            awaitCondition { engine.currentAppState == AppState.PLAYING }
            assertEquals("Only latest selected world must commit", "RapidWorldB", engine.worldScene.currentSession?.name)
            assertEquals(BlockType.COBBLESTONE, engine.worldScene.world.getBlock(24, 5, 24))
        } finally {
            releaseFirstIo.countDown()
            ioDispatcher.close()
            ioExecutor.shutdownNow()
            engine.onDestroy()
        }
    }
}

// --- Merged from Tdd032StartupAndRecoveryTest.kt (8 tests) ---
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

            // Retry #1 -> fails deterministically, increments attempts to 2; per TDD-036.8 Retry/SafeMode/Close stay visible
            val res1 = watchdog.executeAction(currentIssue, RecoveryAction.RETRY)
            assertTrue(res1 is RecoveryActionResult.ShowIssue)
            currentIssue = (res1 as RecoveryActionResult.ShowIssue).nextIssue
            assertEquals(2, currentIssue.attemptCount)
            assertTrue("TDD-036.8 keeps Retry always visible", RecoveryAction.RETRY in currentIssue.supportedActions)
            assertTrue(RecoveryAction.ENTER_SAFE_MODE in currentIssue.supportedActions)
            assertTrue(RecoveryAction.CLOSE_APP in currentIssue.supportedActions)

            // Retry #2 is still bounded by attempt tracking and never crashes or loops on its own
            val res2 = watchdog.executeAction(currentIssue, RecoveryAction.RETRY)
            assertTrue(res2 is RecoveryActionResult.ShowIssue)
            val loopBlocked = (res2 as RecoveryActionResult.ShowIssue).nextIssue
            assertTrue(loopBlocked.attemptCount > StartupWatchdog.MAX_RETRY_ATTEMPTS)
            assertTrue(RecoveryAction.ENTER_SAFE_MODE in loopBlocked.supportedActions)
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
        val recoveredChunkBytes = com.nitrous.tessellate.save.OsmiumProtocol.decodeChunkFile(
            recoveredMigMgr.chunkFileFor(ChunkPos(10, 0, 0))
        )
        assertNotNull("Chunk bytes must survive interrupted migration via journal recovery", recoveredChunkBytes)
        var refused = false
        try {
            recoveredMigMgr.loadChunkBytes(ChunkPos(10, 0, 0))
        } catch (_: com.nitrous.tessellate.save.TrfMigrationRequiredException) {
            refused = true
        }
        assertTrue("Pre-TRF chunks/ save must refuse load via TrfMigrationRequiredException", refused)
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
