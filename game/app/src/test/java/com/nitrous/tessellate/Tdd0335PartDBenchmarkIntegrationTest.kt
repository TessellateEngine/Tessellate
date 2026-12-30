// Total tests in this file: 3
package com.nitrous.tessellate

import android.app.Activity
import android.graphics.Typeface
import android.view.View
import android.widget.FrameLayout
import com.nitrous.tessellate.audio.AudioBenchmarkConsentCopy
import com.nitrous.tessellate.audio.AudioBenchmarkController
import com.nitrous.tessellate.audio.AudioBenchmarkMetrics
import com.nitrous.tessellate.audio.AudioBenchmarkOverlayController
import com.nitrous.tessellate.audio.AudioBenchmarkRunner
import com.nitrous.tessellate.audio.AudioManager
import com.nitrous.tessellate.audio.NullAudioFramework
import com.nitrous.tessellate.core.AppState
import com.nitrous.tessellate.core.TessellateEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * TDD-033.5 Part D — Android integration tests for the Nitrous benchmark overlay UI
 * and Debug Settings `Debug.runAudioBenchmark` action guard.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd0335PartDBenchmarkIntegrationTest {

    @Test
    fun benchmarkOverlay_rendersExactNitrousCopy_andExpandableRawNumbers() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity)
        val audioManager = AudioManager(NullAudioFramework()).also { it.start() }
        try {
            val proposal = AudioBenchmarkRunner.buildDeterministicProposal(
                AudioBenchmarkMetrics(
                    workloadId = "ui_test_v1",
                    cpuUtilizationRatio = 0.42f,
                    callbackPeriodNs = 10_000_000L,
                    p95ElapsedNs = 3_500_000L,
                    p99ElapsedNs = 4_900_000L,
                    underrunCount = 0,
                    advertisedMaxVoices = 256,
                    stableTestedVoices = 128,
                    stabilityPassed = true
                )
            )
            val controller = AudioBenchmarkController(
                audioManager = audioManager,
                workloadRunner = { proposal }
            )
            val overlay = AudioBenchmarkOverlayController(
                context = activity,
                rootContainer = root,
                pixelTypeface = Typeface.MONOSPACE,
                pixelBoldTypeface = Typeface.DEFAULT_BOLD,
                onProceedClicked = { controller.proceedWithConsent(runOnBackgroundThread = false) },
                onDeclineClicked = { controller.declineConsent() },
                onToggleRawNumbers = { controller.toggleRawNumbers() },
                onToggleChange = { key, accepted -> controller.setChangeAccepted(key, accepted) },
                onApplyClicked = { controller.acceptProposalAndApply() },
                onDismissResultsClicked = { controller.dismissProposal() }
            )
            controller.onStateChanged = { overlay.render(it) }

            // 1. Consent prompt displays exact locked text
            controller.maybeOfferFirstLaunch(inWorld = false)
            assertTrue(overlay.isVisible)
            assertEquals(View.VISIBLE, overlay.consentContainer.visibility)
            assertEquals(AudioBenchmarkConsentCopy.TITLE, overlay.titleText.text.toString())
            assertEquals(AudioBenchmarkConsentCopy.BODY, overlay.consentBodyText.text.toString())
            assertEquals(AudioBenchmarkConsentCopy.PROCEED_BUTTON, overlay.proceedButton.text.toString())
            assertEquals(AudioBenchmarkConsentCopy.DECLINE_BUTTON, overlay.declineButton.text.toString())

            // 2. Proceeding transitions to results review with readable labels and raw numbers collapsed
            overlay.proceedButton.performClick()
            assertEquals(View.VISIBLE, overlay.resultsContainer.visibility)
            assertEquals(View.GONE, overlay.rawDetailsBox.visibility)
            assertEquals("Show Raw Numbers", overlay.toggleRawButton.text.toString())
            assertEquals(proposal.changes.size, overlay.changesListContainer.childCount)

            // 3. Expanding raw numbers shows callback-period-relative metrics
            overlay.toggleRawButton.performClick()
            assertEquals(View.VISIBLE, overlay.rawDetailsBox.visibility)
            assertEquals("Hide Raw Numbers", overlay.toggleRawButton.text.toString())
            assertTrue(overlay.rawDetailsText.text.toString().contains("p95:"))
            assertTrue(overlay.rawDetailsText.text.toString().contains("p99:"))

            // 4. Applying closes overlay cleanly
            overlay.applyButton.performClick()
            assertFalse(overlay.isVisible)
        } finally {
            audioManager.release()
        }
    }

    @Test
    fun debugSettings_registersAudioBenchmarkButton_andOpensConsentOnMenu() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val engine = TessellateEngine(
            context = activity,
            audioBackend = NullAudioFramework(sampleRate = 48000, framesPerBuffer = 480),
            autoInitialize = false
        )
        try {
            val def = engine.settingsRegistry.getSetting("tessellate:debug_audio_benchmark")
            assertEquals("Debug.runAudioBenchmark", def?.referenceId)

            engine.setAppState(AppState.MENU)
            val result = engine.settingsRegistry.invokeAction("tessellate:debug_audio_benchmark")
            assertTrue(result.success)
            assertTrue(engine.audioBenchmarkController.uiState is AudioBenchmarkController.UiState.AwaitingConsent)
        } finally {
            engine.onActivityDestroy()
        }
    }

    @Test
    fun debugSettings_refusesAudioBenchmarkWhileInsideActiveWorld() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val engine = TessellateEngine(
            context = activity,
            audioBackend = NullAudioFramework(sampleRate = 48000, framesPerBuffer = 480),
            autoInitialize = false
        )
        try {
            engine.setAppState(AppState.PLAYING)
            assertTrue(engine.isInActiveWorld())

            var threw = false
            try {
                engine.requestAudioBenchmarkRecalibration()
            } catch (_: IllegalStateException) {
                threw = true
            }
            assertTrue("Engine must throw IllegalStateException when recalibrating in-world", threw)

            val actionResult = engine.settingsRegistry.invokeAction("tessellate:debug_audio_benchmark")
            assertFalse(actionResult.success)
        } finally {
            engine.onActivityDestroy()
        }
    }
}
