package com.nitrous.tessellate

import android.app.Activity
import android.content.Context
import android.graphics.Typeface
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.audio.AudioBenchmarkConsentCopy
import com.nitrous.tessellate.audio.AudioBenchmarkController
import com.nitrous.tessellate.audio.AudioBenchmarkMetrics
import com.nitrous.tessellate.audio.AudioBenchmarkOverlayController
import com.nitrous.tessellate.audio.AudioBenchmarkRunner
import com.nitrous.tessellate.audio.AudioManager
import com.nitrous.tessellate.audio.NullAudioFramework
import com.nitrous.tessellate.audio.VoicePoolProfile
import com.nitrous.tessellate.core.AppState
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.math.Vec3
import com.nitrous.tessellate.modding.ModCapabilities
import com.nitrous.tessellate.modding.ModConsentStore
import com.nitrous.tessellate.modding.ModManifestPermissions
import com.nitrous.tessellate.modding.ModRegistry
import com.nitrous.tessellate.modding.ModScanner
import com.nitrous.tessellate.save.WorldSaveManager
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Robolectric integration tests connecting TDD-033.5 Part B voice management
 * with Lua Audio Mod API and TDD-033.5 Part A spatial/ATC pipeline.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd0335PartBIntegrationTest {

    private lateinit var context: Context
    private lateinit var baseFilesDir: File
    private lateinit var modsDir: File
    private lateinit var engine: TessellateEngine

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        baseFilesDir = WorldSaveManager.getBaseFilesDir(context)
        modsDir = File(baseFilesDir, ModScanner.MODS_DIR_NAME)
        cleanAll()
        engine = TessellateEngine(
            context = context,
            audioBackend = NullAudioFramework(sampleRate = 48000, framesPerBuffer = 480, maxVoices = 256)
        )
    }

    @After
    fun tearDown() {
        engine.onDestroy()
        cleanAll()
    }

    private fun cleanAll() {
        modsDir.deleteRecursively()
        File(baseFilesDir, ModRegistry.MODS_STATE_FILE_NAME).delete()
        File(baseFilesDir, ModConsentStore.CONSENTS_FILE_NAME).delete()
    }

    @Test
    fun `audio registerSound parses genre importance and sum_mixable and exposes them via Lua`() {
        val rt = engine.luaModRuntime
        val caps = setOf(
            ModCapabilities.AUDIO_PLAY,
            ModCapabilities.AUDIO_REGISTER,
            ModCapabilities.AUDIO_QUERY
        )
        rt.loadMod(
            "m_partb",
            """
                audio.registerSound('{"id":"m_partb:click","file":"builtin://sine","category":"sfx","genre":"ui","importance":8.5,"sum_mixable":false}')
                audio.registerSound('{"id":"m_partb:hound","file":"builtin://noise","category":"sfx","genre":"monster","importance":4.0,"sum_mixable":true}')
                audio.playSound("m_partb:click", 1.0, 1.0)
                audio.playSoundAt("m_partb:hound", 2, 64, 0, 0.9, 1.0)
            """.trimIndent(),
            manifestPermissions = ModManifestPermissions(capabilities = caps)
        )

        val list = rt.evalInMod("m_partb", "return audio.getActiveSounds()").checktable()
        assertEquals(2, list.length())
        val first = list.get(1).checktable()
        val second = list.get(2).checktable()
        assertEquals("ui", first.get("genre").tojstring())
        assertEquals(8.5, first.get("importance").todouble(), 1e-4)
        assertFalse(first.get("sumMixable").toboolean())
        assertTrue(first.get("protectedPriority").toboolean())

        assertEquals("monster", second.get("genre").tojstring())
        assertEquals(4.0, second.get("importance").todouble(), 1e-4)
        assertTrue(second.get("sumMixable").toboolean())
    }

    @Test
    fun `priority reserve protects UI sounds played through Lua during heavy monster swarm`() {
        engine.audioManager.setVoicePoolProfile(VoicePoolProfile.LUBRICIOUS, customLubriciousVoices = 12)
        engine.audioManager.setPriorityReserveCount(4)

        val rt = engine.luaModRuntime
        val caps = setOf(
            ModCapabilities.AUDIO_PLAY,
            ModCapabilities.AUDIO_LOOP,
            ModCapabilities.AUDIO_REGISTER,
            ModCapabilities.AUDIO_QUERY
        )
        rt.loadMod(
            "swarm_mod",
            """
                audio.registerSound('{"id":"swarm_mod:grunt","file":"builtin://noise","genre":"monster","importance":2.0,"sum_mixable":true}')
                audio.registerSound('{"id":"swarm_mod:ui_ping","file":"builtin://sine","genre":"ui","importance":9.0,"sum_mixable":false}')
                for i = 1, 15 do
                    audio.playLoop("swarm_mod:grunt", 1, 64, 1, 0.8, 1.0)
                end
            """.trimIndent(),
            manifestPermissions = ModManifestPermissions(capabilities = caps)
        )
        assertEquals(8, engine.audioManager.voiceManager.activeVoiceCount())

        rt.evalInMod("swarm_mod", "uiHandle = audio.playSound('swarm_mod:ui_ping', 1.0, 1.0)")
        assertTrue(rt.evalInMod("swarm_mod", "return audio.isPlaying(uiHandle)").toboolean())
        assertEquals(9, engine.audioManager.voiceManager.activeVoiceCount())
    }

    @Test
    fun `sum-mixed hound growls collapse effective mixer voices while UI clicks stay individual`() {
        engine.audioManager.atcSystem.setEnabled(false)
        engine.audioManager.setSumMixCentroidRange(minBlocks = 0.0f, maxBlocks = 10.0f)
        engine.audioManager.updateListenerTransform(Vec3(0.0, 64.0, 0.0), Vec3(0.0, 0.0, -1.0))

        val rt = engine.luaModRuntime
        val caps = setOf(
            ModCapabilities.AUDIO_PLAY,
            ModCapabilities.AUDIO_LOOP,
            ModCapabilities.AUDIO_REGISTER,
            ModCapabilities.AUDIO_QUERY
        )
        rt.loadMod(
            "pack_mod",
            """
                audio.registerSound('{"id":"pack_mod:growl","file":"builtin://sine","genre":"monster","importance":4.0,"sum_mixable":true}')
                audio.registerSound('{"id":"pack_mod:ui","file":"builtin://sine","genre":"ui","importance":8.0,"sum_mixable":false}')
                for i = 1, 8 do
                    audio.playLoop("pack_mod:growl", 15.2, 64, 0.2, 0.8, 1.0)
                end
                audio.playSound("pack_mod:ui", 1.0, 1.0)
            """.trimIndent(),
            manifestPermissions = ModManifestPermissions(capabilities = caps)
        )

        // Recycle buffer slots consumed by NullAudioFramework's lack of a real-time consumer thread
        while (true) {
            val slot = engine.audioManager.readyQueue.poll()
            if (slot == com.nitrous.tessellate.audio.AudioBufferQueue.EMPTY) break
            engine.audioManager.freeQueue.offer(slot)
        }
        assertEquals(1, engine.audioManager.pumpMixer(1))
        assertEquals(9, engine.audioManager.mixer.getLastLogicalVoiceCount())
        assertEquals(2, engine.audioManager.mixer.getLastEffectiveCallbackVoiceCount()) // 1 summed pack + 1 UI click
        assertEquals(1, engine.audioManager.mixer.getLastSumMixedGroupCount())
    }
}


// Consolidated suite (TDD-035.9 §7)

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
