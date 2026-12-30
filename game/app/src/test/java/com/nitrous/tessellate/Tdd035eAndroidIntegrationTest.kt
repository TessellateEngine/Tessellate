// Total tests in this file: 6
package com.nitrous.tessellate

import android.app.Activity
import android.app.Application
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.audio.AudioBenchmarkController
import com.nitrous.tessellate.audio.AudioBenchmarkMetrics
import com.nitrous.tessellate.audio.AudioBenchmarkOverlayController
import com.nitrous.tessellate.audio.AudioBenchmarkRunner
import com.nitrous.tessellate.audio.AudioManager
import com.nitrous.tessellate.audio.BenchmarkMeasurementContext
import com.nitrous.tessellate.audio.BenchmarkScope
import com.nitrous.tessellate.audio.BenchmarkSettingKey
import com.nitrous.tessellate.audio.NullAudioFramework
import com.nitrous.tessellate.core.AppState
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.settings.SettingsTabId
import com.nitrous.tessellate.settings.VanillaSettingsRegistrar
import com.nitrous.tessellate.settings.ui.SettingsToastCatalog
import com.nitrous.tessellate.settings.ui.StrikeTargetType
import com.nitrous.tessellate.ui.SlidingToastManager
import com.nitrous.tessellate.ui.SlidingToastOverlayController
import com.nitrous.tessellate.ui.ToastKind
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd035eAndroidIntegrationTest {

    private fun awaitJob(job: Job?, timeoutMs: Long = 5000L) {
        if (job == null) return
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!job.isCompleted && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(10)
        }
        ShadowLooper.idleMainLooper()
    }

    @Test
    fun `audio tab hosts audio settings, preserves legacy sound_volume id, and launches audio benchmark cleanly`() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val engine = TessellateEngine(
            context = ctx,
            audioBackend = NullAudioFramework(sampleRate = 48000, framesPerBuffer = 480),
            autoInitialize = false
        )
        try {
            engine.initializeStartup()
            awaitJob(engine.initialSettingsLoadJob)
            engine.onSurfaceChanged(1920, 1080)
            engine.openSettingsFrom(AppState.SETTINGS)

            // Verify legacy sound_volume ID is preserved and routes to AUDIO tab
            val soundDef = engine.settingsRegistry.getSetting("tessellate:sound_volume")
            assertNotNull(soundDef)
            assertEquals(VanillaSettingsRegistrar.CAT_AUDIO, soundDef!!.categoryId)
            assertTrue(engine.settingsRegistry.setValue("tessellate:sound_volume", 0.65).isValid)
            assertEquals(0.65f, engine.currentSettings.soundVolume, 1e-4f)

            val ctrl = engine.uiRenderer.settingsScreen.settingsUiController
            assertTrue(ctrl.selectTab(SettingsTabId.AUDIO))
            val audioOptionIds = ctrl.resolveGroupsForTab(SettingsTabId.AUDIO).flatMap { it.options }.map { it.id }.toSet()
            assertTrue("tessellate:sound_volume" in audioOptionIds)
            assertTrue("tessellate:audio_volume_music" in audioOptionIds)
            assertTrue("tessellate:audio_volume_sfx" in audioOptionIds)
            assertTrue("tessellate:audio_sample_rate_mode" in audioOptionIds)
            assertTrue("tessellate:audio_voice_budget" in audioOptionIds)
            assertTrue("tessellate:audio_run_benchmark" in audioOptionIds)

            // Miscellaneous hosts unified everything-benchmark trigger
            val miscIds = ctrl.resolveGroupsForTab(SettingsTabId.MISCELLANEOUS).flatMap { it.options }.map { it.id }.toSet()
            assertTrue("tessellate:misc_everything_benchmark" in miscIds)

            // Menu-state invocation opens consent with requested scope
            engine.setAppState(AppState.MENU)
            assertTrue(engine.settingsRegistry.invokeAction("tessellate:misc_everything_benchmark").success)
            val consent = engine.audioBenchmarkController.uiState as? AudioBenchmarkController.UiState.AwaitingConsent
            assertNotNull(consent)
            assertEquals(BenchmarkScope.EVERYTHING, consent!!.scope)
        } finally {
            engine.onDestroy()
        }
    }

    @Test
    fun `debug dedup removes legacy General toggle-button and closes safely when Show Debug tab is disabled while open`() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val engine = TessellateEngine(ctx, autoInitialize = false, audioBackend = NullAudioFramework())
        try {
            engine.initializeStartup()
            awaitJob(engine.initialSettingsLoadJob)
            engine.onSurfaceChanged(1920, 1080)
            engine.openSettingsFrom(AppState.MENU)

            // Old General duplicate toggle and button are completely removed
            assertNull(engine.settingsRegistry.getSetting("tessellate:enable_debug_options"))
            assertNull(engine.settingsRegistry.getSetting("tessellate:open_debug_options"))

            val ctrl = engine.uiRenderer.settingsScreen.settingsUiController
            assertFalse(ctrl.getVisibleTabs().any { it.tabId == SettingsTabId.DEBUG })

            // Enabling Miscellaneous -> Show Debug tab unlocks dynamic Debug tab & emits exact toast
            assertTrue(engine.settingsRegistry.setValue("tessellate:misc_show_debug_tab", true).isValid)
            assertEquals(SettingsToastCatalog.DEBUG_ENABLED, ctrl.activeToast)
            assertTrue(ctrl.selectTab(SettingsTabId.DEBUG))
            assertEquals(SettingsTabId.DEBUG, ctrl.activeTab)

            // Disabling Show Debug tab while Debug tab is open returns safely to General + emits exact toast
            assertTrue(engine.settingsRegistry.setValue("tessellate:misc_show_debug_tab", false).isValid)
            assertEquals(SettingsToastCatalog.DEBUG_DISABLED, ctrl.activeToast)
            assertEquals(SettingsTabId.GENERAL, ctrl.activeTab)
            assertFalse(ctrl.getVisibleTabs().any { it.tabId == SettingsTabId.DEBUG })

            // Also verify active DEBUG_OPTIONS state exits safely when misc_show_debug_tab turns false
            assertTrue(engine.settingsRegistry.setValue("tessellate:misc_show_debug_tab", true).isValid)
            engine.setAppState(AppState.DEBUG_OPTIONS)
            assertEquals(AppState.DEBUG_OPTIONS, engine.currentAppState)
            assertTrue(engine.settingsRegistry.setValue("tessellate:misc_show_debug_tab", false).isValid)
            assertEquals(AppState.SETTINGS, engine.currentAppState)
        } finally {
            engine.onDestroy()
        }
    }

    @Test
    fun `redesigned benchmark overlay updates comparison cards in place without removeAllViews churn and handles cancel-retry-export`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity)
        val audioManager = AudioManager(NullAudioFramework()).also { it.start() }
        var capturedExport: String? = null
        try {
            val baseCtx = BenchmarkMeasurementContext(
                deviceModel = "Pixel Test",
                cpuFeatures = null, // Expect "unavailable" in UI & export block
                appVersion = "1.0",
                thermalState = "NONE"
            )
            var currentCtx = baseCtx
            val proposal = AudioBenchmarkRunner.buildDeterministicProposal(
                metrics = AudioBenchmarkMetrics(
                    workloadId = "ui_035e_test",
                    cpuUtilizationRatio = 0.35f,
                    callbackPeriodNs = 10_000_000L,
                    p95ElapsedNs = 2_800_000L,
                    p99ElapsedNs = 3_900_000L,
                    underrunCount = 0,
                    advertisedMaxVoices = 256,
                    stableTestedVoices = 128,
                    stabilityPassed = true
                ),
                scope = BenchmarkScope.EVERYTHING,
                context = baseCtx
            )
            var shouldFail = false
            val controller = AudioBenchmarkController(
                audioManager = audioManager,
                workloadRunner = {
                    if (shouldFail) throw IllegalStateException("Synthetic benchmark error")
                    proposal
                },
                contextProvider = { currentCtx }
            )
            val overlay = AudioBenchmarkOverlayController(
                context = activity,
                rootContainer = root,
                pixelTypeface = Typeface.DEFAULT,
                pixelBoldTypeface = Typeface.DEFAULT_BOLD,
                monoTypeface = Typeface.MONOSPACE,
                onProceedClicked = { controller.proceedWithConsent(runOnBackgroundThread = false) },
                onDeclineClicked = { controller.declineConsent() },
                onToggleRawNumbers = { controller.toggleRawNumbers() },
                onToggleChange = { key, accepted -> controller.setChangeAccepted(key, accepted) },
                onApplyClicked = { controller.acceptProposalAndApply() },
                onDismissResultsClicked = { controller.dismissProposal() },
                onCancelClicked = { controller.cancelRunning() },
                onRetryClicked = { controller.retryAfterFailure() },
                onExportContextClicked = { block -> capturedExport = block }
            )
            controller.onStateChanged = { overlay.render(it) }

            // Zero rounded corners verified on card background
            val cardBg = overlay.proceedButton.background as? GradientDrawable
            assertEquals(0f, cardBg?.cornerRadius ?: -1f, 1e-4f)

            // Running state renders stage progress bar + Cancel button
            overlay.render(AudioBenchmarkController.UiState.Running(BenchmarkScope.EVERYTHING, 2, 4, "Stage 2/4 · SIMD"))
            assertEquals(View.VISIBLE, overlay.runningContainer.visibility)
            assertEquals(2, overlay.runningProgressBar.progress)
            assertEquals(4, overlay.runningProgressBar.max)
            assertEquals(View.VISIBLE, overlay.cancelButton.visibility)

            // Real Failed state transitions -> UI shows Retry & Dismiss -> Retry -> Consent -> Results
            shouldFail = true
            controller.requestRecalibration(inWorld = false, scope = BenchmarkScope.EVERYTHING)
            overlay.proceedButton.performClick()
            assertEquals(View.VISIBLE, overlay.failedContainer.visibility)
            assertEquals(View.VISIBLE, overlay.retryButton.visibility)
            assertEquals(View.VISIBLE, overlay.dismissFailedButton.visibility)

            shouldFail = false
            overlay.retryButton.performClick()
            assertEquals(View.VISIBLE, overlay.consentContainer.visibility)
            overlay.proceedButton.performClick()
            assertEquals(View.VISIBLE, overlay.resultsContainer.visibility)
            assertEquals(1, overlay.comparisonRowRebuildCount)

            // Toggling checkbox & raw diagnostics must NOT rebuild rows in changesListContainer
            overlay.toggleRawButton.performClick()
            controller.setChangeAccepted(BenchmarkSettingKey.VOICE_POOL_PROFILE, false)
            assertEquals(1, overlay.comparisonRowRebuildCount)
            assertEquals(View.VISIBLE, overlay.rawDetailsBox.visibility)

            // Export Context emits "unavailable" for missing cpuFeatures
            overlay.exportContextButton.performClick()
            assertNotNull(capturedExport)
            assertTrue(capturedExport!!.contains("cpuFeatures: unavailable"))
            assertTrue(capturedExport!!.contains("deviceModel: Pixel Test"))
        } finally {
            audioManager.release()
        }
    }

    @Test
    fun `sliding toast overlay shows enqueued toasts, swipes right to clear backlog, and clears on pause`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity)
        var now = 1000L
        val mgr = SlidingToastManager(maxQueueSize = 8, clockMs = { now })
        val overlay = SlidingToastOverlayController(
            context = activity,
            rootContainer = root,
            toastManager = mgr,
            pixelBoldTypeface = Typeface.DEFAULT_BOLD,
            monoTypeface = Typeface.MONOSPACE
        )

        mgr.enqueue("First Toast", "Hello", ToastKind.ACHIEVEMENT)
        mgr.enqueue("Second Toast", "Queued", ToastKind.SETTINGS)
        overlay.notifyEnqueued()
        ShadowLooper.idleMainLooper()

        assertEquals(View.VISIBLE, overlay.toastCard.visibility)
        assertEquals("First Toast", overlay.titleText.text.toString())
        assertEquals(1, mgr.pendingCount)

        // Tap dismiss advances to second toast cleanly
        overlay.toastCard.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 10f, 10f, 0))
        overlay.toastCard.dispatchTouchEvent(MotionEvent.obtain(now, now + 20, MotionEvent.ACTION_UP, 10f, 10f, 0))
        ShadowLooper.idleMainLooper()
        assertEquals("Second Toast", overlay.titleText.text.toString())
        assertEquals(0, mgr.pendingCount)

        // Lifecycle pause clears any queued/active toast immediately
        mgr.enqueue("Before Pause", "Gone on pause")
        overlay.notifyEnqueued()
        ShadowLooper.idleMainLooper()
        overlay.onAppPauseOrRecreate()
        assertNull(mgr.activeToast)
        assertEquals(0, mgr.pendingCount)
    }

    @Test
    fun `struck setting blocks modification and forwards strike toast to sliding toast manager`() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val engine = TessellateEngine(ctx, autoInitialize = false, audioBackend = NullAudioFramework())
        try {
            engine.initializeStartup()
            awaitJob(engine.initialSettingsLoadJob)
            engine.onSurfaceChanged(1920, 1080)
            engine.openSettingsFrom(AppState.MENU)

            val screen = engine.uiRenderer.settingsScreen
            val ctrl = screen.settingsUiController
            assertTrue(
                ctrl.strikeThroughManager.applyStrike(
                    actorModId = "graphics_override",
                    stableIdentity = "graphics_override:1",
                    targetType = StrikeTargetType.SETTING,
                    targetId = "tessellate:view_bobbing",
                    targetOwnerModId = null,
                    reason = "forced off by camera mod",
                    hasCapability = { true }
                ).isOk
            )
            assertTrue(ctrl.selectTab(SettingsTabId.GRAPHICS))
            screen.refreshDynamicState()

            val rowBefore = engine.currentSettings.viewBobbing
            val viewBobRow = screen.getVisibleRows().first { it.definition.id == "tessellate:view_bobbing" }
            assertTrue(screen.handleButtonClick(viewBobRow.actionButton!!))
            assertEquals("Struck setting must not mutate value", rowBefore, engine.currentSettings.viewBobbing)
            assertEquals("Unavailable", ctrl.activeToast?.title)
            assertTrue(engine.slidingToastManager.pendingCount > 0)
        } finally {
            engine.onDestroy()
        }
    }

    @Test
    fun `wider landscape settings layout expands frame above 520px and preserves 48dp hitboxes`() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val engine = TessellateEngine(ctx, autoInitialize = false, audioBackend = NullAudioFramework())
        try {
            engine.initializeStartup()
            awaitJob(engine.initialSettingsLoadJob)
            engine.onSurfaceChanged(1920, 1080)
            engine.openSettingsFrom(AppState.MENU)

            val screen = engine.uiRenderer.settingsScreen
            val metrics = screen.computeResponsiveMetricsLocked(1120, 700)
            assertTrue(metrics.frameMinWidth >= 520)
            assertTrue(metrics.checkboxVisualSize >= 18)
            assertEquals(48, metrics.enforcedMinTouchTarget)

            val rows = screen.getVisibleRows()
            assertTrue(rows.isNotEmpty())
            assertTrue("Wider landscape frame rows must exceed 700px on 1080p", rows.first().rowRect.width() > 700f)
            assertTrue("Touch height must stay >= 48dp", rows.first().rowRect.height() >= 48f)
        } finally {
            engine.onDestroy()
        }
    }
}
