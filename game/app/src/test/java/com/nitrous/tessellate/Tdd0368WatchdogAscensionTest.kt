package com.nitrous.tessellate

import android.content.Context
import android.os.Looper
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.registry.AndroidContentAssetSource
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.settings.GameSettings
import com.nitrous.tessellate.telemetry.StartupLifecycleStage
import com.nitrous.tessellate.telemetry.StartupLifecycleTracker
import com.nitrous.tessellate.watchdog.RecoveryAction
import com.nitrous.tessellate.watchdog.RecoveryActionResult
import com.nitrous.tessellate.watchdog.StartupFailureCategory
import com.nitrous.tessellate.watchdog.StartupStage
import com.nitrous.tessellate.watchdog.StartupWatchdog
import com.nitrous.tessellate.watchdog.WatchdogIssue
import com.nitrous.tessellate.watchdog.WatchdogIssueKind
import com.nitrous.tessellate.watchdog.WatchdogState
import com.nitrous.tessellate.world.World
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd0368WatchdogAscensionTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.filesDir.listFiles()?.forEach { it.deleteRecursively() }
    }

    @Test
    fun `progress heartbeat suppresses hang and timeout across long running stage`() {
        val clockMs = AtomicLong(1_000L)
        val tracker = StartupLifecycleTracker(clockNanos = { clockMs.get() * 1_000_000L })
        val engine = TessellateEngine(context)
        val issues = mutableListOf<WatchdogIssue>()
        val watchdog = StartupWatchdog(
            context = context,
            engine = engine,
            onIssueDetected = { issues.add(it) }
        )
        watchdog.trackerOverrideForTest = tracker

        try {
            tracker.beginStage(StartupLifecycleStage.WORLD_CODE_INIT, totalWorkUnits = 10)
            // Advance 30 seconds (2.5x the 12s budget) while sending heartbeats every 1 second.
            for (step in 1..30) {
                clockMs.addAndGet(1_000L)
                tracker.updateStageProgress(StartupLifecycleStage.WORLD_CODE_INIT, step.coerceAtMost(10), 10)
                watchdog.evaluateHeartbeatNow()
                if (issues.isNotEmpty()) {
                    val issued = issues.last()
                    assertEquals(
                        "Progressing stage may only raise Suspiciously Slow warning, never a hang/timeout",
                        WatchdogState.SLOW_WORLD_INIT,
                        issued.watchdogState
                    )
                    assertTrue(RecoveryAction.WAIT in issued.supportedActions)
                    assertEquals(
                        RecoveryActionResult.DismissedWaiting,
                        watchdog.executeAction(issued, RecoveryAction.WAIT)
                    )
                    issues.clear()
                }
            }

            assertTrue(
                "Stage reporting progress must never trip NO_PROGRESS_DETECTED or STAGE_TIMED_OUT",
                issues.none {
                    it.watchdogState == WatchdogState.NO_PROGRESS_DETECTED ||
                        it.watchdogState == WatchdogState.STAGE_TIMED_OUT
                }
            )

            // Now stop reporting progress for 12s -> must trip STAGE_TIMED_OUT after WAIT.
            clockMs.addAndGet(StartupLifecycleStage.WORLD_CODE_INIT.noProgressBudgetMs)
            watchdog.evaluateHeartbeatNow()
            assertEquals(1, issues.size)
            assertEquals(WatchdogState.STAGE_TIMED_OUT, issues[0].watchdogState)
            assertEquals("Stage Timed Out", issues[0].title)
        } finally {
            watchdog.dispose()
            engine.onDestroy()
        }
    }

    @Test
    fun `each startup stage enforces its own no-progress budget`() {
        val expectedBudgets = listOf(
            StartupLifecycleStage.SETTINGS_DEBUG_LOAD to 2_000L,
            StartupLifecycleStage.REGISTRY_BOOTSTRAP to 4_000L,
            StartupLifecycleStage.TEXTURE_ATLAS_BUILD to 6_000L,
            StartupLifecycleStage.RENDERER_INIT to 8_000L,
            StartupLifecycleStage.WORLD_CODE_INIT to 12_000L,
            StartupLifecycleStage.AUDIO_FRAMEWORK_INIT to 3_000L,
            StartupLifecycleStage.MOD_LOADER_SCAN to 4_000L
        )

        for ((stage, expectedBudgetMs) in expectedBudgets) {
            assertEquals("Budget mismatch for $stage", expectedBudgetMs, stage.noProgressBudgetMs)

            val clockMs = AtomicLong(10_000L)
            val tracker = StartupLifecycleTracker(clockNanos = { clockMs.get() * 1_000_000L })
            val engine = TessellateEngine(context)
            val issues = mutableListOf<WatchdogIssue>()
            val watchdog = StartupWatchdog(
                context = context,
                engine = engine,
                onIssueDetected = { issues.add(it) }
            )
            watchdog.trackerOverrideForTest = tracker
            try {
                tracker.beginStage(stage)
                // 1ms before budget: must NOT trip
                clockMs.addAndGet(expectedBudgetMs - 1L)
                watchdog.evaluateHeartbeatNow()
                assertTrue("Stage $stage tripped early at ${expectedBudgetMs - 1}ms", issues.isEmpty())

                // Exactly at budget: must trip NO_PROGRESS_DETECTED
                clockMs.addAndGet(1L)
                watchdog.evaluateHeartbeatNow()
                assertEquals("Stage $stage failed to trip at ${expectedBudgetMs}ms", 1, issues.size)
                assertEquals(WatchdogState.NO_PROGRESS_DETECTED, issues[0].watchdogState)
                assertEquals("No Progress Detected", issues[0].title)
            } finally {
                watchdog.dispose()
                engine.onDestroy()
            }
        }
    }

    @Test
    fun `all 12 watchdog states expose exact titles descriptions and no forbidden text`() {
        val expectedTitles = mapOf(
            WatchdogState.SLOW_SETTINGS_LOAD to "Suspiciously Slow Settings Load",
            WatchdogState.SLOW_REGISTRY_INIT to "Suspiciously Slow Registry Initialization",
            WatchdogState.SLOW_TEXTURE_ATLAS_BUILD to "Suspiciously Slow Texture Atlas Build",
            WatchdogState.SLOW_RENDERER_INIT to "Suspiciously Slow Renderer Initialization",
            WatchdogState.SLOW_WORLD_INIT to "Suspiciously Slow World Initialization",
            WatchdogState.SLOW_AUDIO_INIT to "Suspiciously Slow Audio Initialization",
            WatchdogState.SLOW_CONTENT_SCAN to "Suspiciously Slow Content Scan",
            WatchdogState.NO_PROGRESS_DETECTED to "No Progress Detected",
            WatchdogState.STAGE_TIMED_OUT to "Stage Timed Out",
            WatchdogState.OUT_OF_APP_MEMORY to "Out Of App Memory",
            WatchdogState.BACKGROUND_WORK_RUNNING to "Background Work Still Running",
            WatchdogState.SHUTDOWN_TRIP to "Watchdog Tripped During Shutdown"
        )
        assertEquals(12, WatchdogState.entries.size)
        for ((state, expectedTitle) in expectedTitles) {
            assertEquals(expectedTitle, state.title)
            val desc = state.descriptionFor("Registry initialization")
            assertFalse("Forbidden freeze text in $state", desc.contains("TESSELLATE FROZE", ignoreCase = true))
            assertFalse("Forbidden clear app data text in $state", desc.contains("clear app data", ignoreCase = true))
            assertFalse("Forbidden mikros.txt text in $state", desc.contains("mikros.txt", ignoreCase = true))
            assertFalse("Forbidden TDD number in $state", Regex("TDD-\\d+").containsMatchIn(state.title + " " + desc))
        }

        assertEquals(
            "Ram was exceeded, you can retry if the app isn't dying.",
            WatchdogState.OUT_OF_APP_MEMORY.descriptionFor()
        )
        assertEquals(
            "Startup is waiting on background work (meshing or chunk staging). Wait for it to finish, or retry.",
            WatchdogState.BACKGROUND_WORK_RUNNING.descriptionFor()
        )
        assertEquals(
            "The watchdog fired while the app was closing. This is usually harmless \u2014 close the app to finish.",
            WatchdogState.SHUTDOWN_TRIP.descriptionFor()
        )
        assertEquals(
            "Settings load is taking longer than expected but is still reporting progress. You can wait for it to finish, or retry the step. If it keeps happening, check the log for stage timings.",
            WatchdogState.SLOW_SETTINGS_LOAD.descriptionFor("Settings load")
        )
        assertEquals(
            "Renderer initialization has stopped reporting progress. Retry the step, or close the app. If it repeats, the stage may be stuck \u2014 check the log.",
            WatchdogState.NO_PROGRESS_DETECTED.descriptionFor("Renderer initialization")
        )
        assertEquals(
            "Audio initialization exceeded its time budget without finishing. Retry, or close the app.",
            WatchdogState.STAGE_TIMED_OUT.descriptionFor("Audio initialization")
        )
    }

    @Test
    fun `button visibility rules match all 12 states and resettable stages in overlay`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            val overlay = activity.watchdogOverlay

            // Every single state must show Retry, Close, SafeMode; Wait only on slow/background.
            for (state in WatchdogState.entries) {
                val actions = StartupWatchdog.supportedActionsForState(
                    state = state,
                    stage = StartupStage.RENDERER_INITIALIZING,
                    lifecycleStage = StartupLifecycleStage.RENDERER_INIT,
                    kind = WatchdogIssueKind.RENDERER_FAILURE
                )
                assertTrue("$state must include Retry", RecoveryAction.RETRY in actions)
                assertTrue("$state must include Close", RecoveryAction.CLOSE_APP in actions)
                assertTrue("$state must include SafeMode", RecoveryAction.ENTER_SAFE_MODE in actions)
                assertEquals(
                    "$state Wait visibility mismatch",
                    state.isSlowOrBackground,
                    RecoveryAction.WAIT in actions
                )
                assertFalse(
                    "$state on non-resettable renderer must NOT include Replace",
                    RecoveryAction.REPLACE_WITH_REPAIRED in actions || RecoveryAction.REBUILD_CACHE in actions
                )

                val issue = WatchdogIssue(
                    kind = WatchdogIssueKind.RENDERER_FAILURE,
                    title = state.title,
                    displayFilePath = "renderer / OpenGL setup",
                    detailText = state.descriptionFor("Renderer initialization"),
                    failedStage = StartupStage.RENDERER_INITIALIZING,
                    failureCategory = StartupFailureCategory.GL_RENDERER_INIT,
                    watchdogState = state,
                    supportedActions = actions
                )
                overlay.show(issue)
                assertEquals(state.title, overlay.titleText.text.toString())
                assertEquals(state.descriptionFor("Renderer initialization"), overlay.detailText.text.toString())
                assertEquals(if (state.isSlowOrBackground) View.VISIBLE else View.GONE, overlay.waitButton.visibility)
                assertEquals(View.VISIBLE, overlay.retryButton.visibility)
                assertEquals(View.VISIBLE, overlay.closeButton.visibility)
                assertEquals(View.VISIBLE, overlay.safeModeButton.visibility)
                assertEquals("SafeMode", overlay.safeModeButton.text.toString())
                assertEquals(View.GONE, overlay.replaceColumn.visibility)
            }

            // Resettable stages MUST include Replace / Rebuild Cache.
            val resettableChecks = listOf(
                Triple(StartupStage.SETTINGS_LOADING, StartupLifecycleStage.SETTINGS_NORMAL_LOAD, WatchdogIssueKind.MALFORMED_SETTINGS),
                Triple(StartupStage.REGISTRY_INITIALIZING, StartupLifecycleStage.REGISTRY_BOOTSTRAP, WatchdogIssueKind.REGISTRY_FAILURE),
                Triple(StartupStage.MODS_INITIALIZING, StartupLifecycleStage.MOD_LOADER_SCAN, WatchdogIssueKind.CONTENT_SCAN_FAILURE)
            )
            for ((stage, lcStage, kind) in resettableChecks) {
                val actions = StartupWatchdog.supportedActionsForState(
                    state = WatchdogState.NO_PROGRESS_DETECTED,
                    stage = stage,
                    lifecycleStage = lcStage,
                    kind = kind
                )
                assertTrue(
                    "Resettable stage $lcStage must include Replace/Rebuild Cache",
                    RecoveryAction.REPLACE_WITH_REPAIRED in actions || RecoveryAction.REBUILD_CACHE in actions
                )
                val issue = WatchdogIssue(
                    kind = kind,
                    displayFilePath = "resettable",
                    detailText = WatchdogState.NO_PROGRESS_DETECTED.descriptionFor(lcStage.displayName),
                    failedStage = stage,
                    watchdogState = WatchdogState.NO_PROGRESS_DETECTED,
                    supportedActions = actions
                )
                overlay.show(issue)
                assertEquals(View.VISIBLE, overlay.replaceColumn.visibility)
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `Replace resets only the target stage dependency and preserves worlds`() {
        val engine = TessellateEngine(context)
        try {
            val worldsDir = File(WorldSaveManager.getBaseFilesDir(context), "worlds/my_world").apply { mkdirs() }
            val worldSentinel = File(worldsDir, "level.json").apply { writeText("""{"name":"KeepMe"}""") }
            val contentDir = AndroidContentAssetSource(context).getUserModContentDir().apply { mkdirs() }
            val badContent = File(contentDir, "bad_mod.json").apply { writeText("{corrupt") }
            val settingsFile = engine.settingsManager.settingsFile
            val customSettings = GameSettings(renderDistance = 6, fov = 88f)
            engine.settingsManager.repairAndSaveBlocking(customSettings)
            val originalSettingsText = settingsFile.readText()

            // Non-resettable renderer issue must return false and touch NOTHING.
            val rendererIssue = WatchdogIssue(
                kind = WatchdogIssueKind.RENDERER_FAILURE,
                displayFilePath = "renderer",
                detailText = "Renderer stuck",
                failedStage = StartupStage.RENDERER_INITIALIZING,
                failureCategory = StartupFailureCategory.GL_RENDERER_INIT
            )
            assertFalse(StartupWatchdog.applyReplacementRepair(context, engine, rendererIssue))
            assertTrue(worldSentinel.exists())
            assertTrue(badContent.exists())
            assertEquals(originalSettingsText, settingsFile.readText())

            // Content scan Replace clears user content dir only.
            val contentIssue = WatchdogIssue(
                kind = WatchdogIssueKind.CONTENT_SCAN_FAILURE,
                displayFilePath = "user content scan",
                detailText = "Content scan stuck",
                failedStage = StartupStage.MODS_INITIALIZING,
                failureCategory = StartupFailureCategory.REGISTRY_OR_CONTENT
            )
            assertTrue(StartupWatchdog.applyReplacementRepair(context, engine, contentIssue))
            assertFalse("Content scan Replace must clear bad user content", badContent.exists())
            assertTrue("Worlds must never be deleted", worldSentinel.exists())
            assertEquals("Settings must stay intact on content scan Replace", originalSettingsText, settingsFile.readText())

            // Settings Replace resets settings.json only.
            val settingsIssue = WatchdogIssue(
                kind = WatchdogIssueKind.MALFORMED_SETTINGS,
                displayFilePath = "settings.json",
                detailText = "Settings broken",
                repairedSettings = GameSettings(renderDistance = 4, fov = 70f),
                failedStage = StartupStage.SETTINGS_LOADING,
                failureCategory = StartupFailureCategory.SETTINGS_INTEGRITY
            )
            assertTrue(StartupWatchdog.applyReplacementRepair(context, engine, settingsIssue))
            assertEquals(70f, engine.currentSettings.fov, 1e-4f)
            assertTrue(worldSentinel.exists())

            // Registry Replace clears CBOR cache only.
            val cborFile = requireNotNull(AndroidContentAssetSource(context).getCborCacheFile())
            cborFile.parentFile?.mkdirs()
            cborFile.writeBytes(byteArrayOf(0x01, 0x02, 0x03))
            val registryIssue = WatchdogIssue(
                kind = WatchdogIssueKind.MALFORMED_CBOR_CACHE,
                displayFilePath = "registry / data.cbor",
                detailText = "CBOR corrupt",
                targetFile = cborFile,
                failedStage = StartupStage.CACHE_VALIDATION,
                failureCategory = StartupFailureCategory.CACHE_INTEGRITY
            )
            assertTrue(StartupWatchdog.applyReplacementRepair(context, engine, registryIssue))
            assertTrue(worldSentinel.exists())
        } finally {
            engine.onDestroy()
        }
    }

    @Test
    fun `OutOfMemoryError and wrapped cause emit Out Of App Memory state`() {
        val engine = TessellateEngine(context)
        val detected = mutableListOf<WatchdogIssue>()
        val watchdog = StartupWatchdog(context, engine) { detected.add(it) }
        try {
            val wrapped = RuntimeException("Loader boom", OutOfMemoryError("Java heap space"))
            watchdog.notifyStartupFailure(wrapped)
            assertEquals(1, detected.size)
            val issue = detected[0]
            assertEquals(WatchdogState.OUT_OF_APP_MEMORY, issue.watchdogState)
            assertEquals("Out Of App Memory", issue.title)
            assertEquals("Ram was exceeded, you can retry if the app isn't dying.", issue.detailText)
            assertEquals(WatchdogIssueKind.OUT_OF_MEMORY, issue.kind)
            assertTrue(RecoveryAction.RETRY in issue.supportedActions)
            assertTrue(RecoveryAction.CLOSE_APP in issue.supportedActions)
            assertTrue(RecoveryAction.ENTER_SAFE_MODE in issue.supportedActions)
            assertFalse(RecoveryAction.WAIT in issue.supportedActions)
            assertFalse(RecoveryAction.REPLACE_WITH_REPAIRED in issue.supportedActions)
        } finally {
            watchdog.dispose()
            engine.onDestroy()
        }
    }

    @Test
    fun `shutdown notification maps watchdog trip to Watchdog Tripped During Shutdown`() {
        val engine = TessellateEngine(context)
        val detected = mutableListOf<WatchdogIssue>()
        val watchdog = StartupWatchdog(context, engine) { detected.add(it) }
        try {
            watchdog.notifyShuttingDown()
            watchdog.notifyStartupFailure(IllegalStateException("late teardown"))
            assertEquals(1, detected.size)
            assertEquals(WatchdogState.SHUTDOWN_TRIP, detected[0].watchdogState)
            assertEquals("Watchdog Tripped During Shutdown", detected[0].title)
            assertEquals(
                "The watchdog fired while the app was closing. This is usually harmless \u2014 close the app to finish.",
                detected[0].detailText
            )
        } finally {
            watchdog.dispose()
            engine.onDestroy()
        }
    }

    @Test
    fun `SafeMode button restarts off UI thread without deadlocking startupLock`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            val engine = activity.surfaceView!!.engine
            val lockField = TessellateEngine::class.java.getDeclaredField("startupLock").apply { isAccessible = true }
            val startupLock = lockField.get(engine)!!
            activity.forceAsyncRecoveryForTest = true

            val lockHeld = CountDownLatch(1)
            val releaseLock = CountDownLatch(1)
            val holder = Thread({
                synchronized(startupLock) {
                    lockHeld.countDown()
                    releaseLock.await(3, TimeUnit.SECONDS)
                }
            }, "Test-StartupLock").apply {
                isDaemon = true
                start()
            }
            assertTrue(lockHeld.await(2, TimeUnit.SECONDS))

            val issue = WatchdogIssue(
                kind = WatchdogIssueKind.STARTUP_FREEZE,
                title = WatchdogState.NO_PROGRESS_DETECTED.title,
                displayFilePath = "startup",
                detailText = WatchdogState.NO_PROGRESS_DETECTED.descriptionFor("Registry initialization"),
                failedStage = StartupStage.REGISTRY_INITIALIZING,
                failureCategory = StartupFailureCategory.REGISTRY_OR_CONTENT,
                watchdogState = WatchdogState.NO_PROGRESS_DETECTED,
                supportedActions = StartupWatchdog.supportedActionsForState(
                    WatchdogState.NO_PROGRESS_DETECTED,
                    StartupStage.REGISTRY_INITIALIZING,
                    StartupLifecycleStage.REGISTRY_BOOTSTRAP,
                    WatchdogIssueKind.REGISTRY_FAILURE
                )
            )
            activity.watchdogOverlay.show(issue)
            val startNs = System.nanoTime()
            activity.watchdogOverlay.safeModeButton.performClick()
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

            assertTrue("SafeMode click blocked UI thread for ${elapsedMs}ms", elapsedMs < 250L)
            releaseLock.countDown()
            holder.join(2_000)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `initial world terrain generation emits per-column progress heartbeats`() {
        val updates = mutableListOf<Pair<Int, Int>>()
        val world = World(deferTerrainGeneration = true)
        try {
            world.terrainGenProgressCallback = { completed, total ->
                updates.add(completed to total)
            }
            world.ensureTerrainGenerated()
            assertNotNull(updates.lastOrNull())
            assertEquals("Expected 9 XZ column heartbeats during spawn core init", 9, updates.size)
            assertEquals(9 to 9, updates.last())
        } finally {
            world.terrainGenProgressCallback = null
            world.destroy()
        }
    }
}
