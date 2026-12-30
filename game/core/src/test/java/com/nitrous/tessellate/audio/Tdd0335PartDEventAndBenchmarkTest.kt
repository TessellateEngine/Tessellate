// Total tests in this file: 14
package com.nitrous.tessellate.audio

import com.nitrous.tessellate.math.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * TDD-033.5 Part D — Event-Driven Audio State Pipeline & Deterministic Benchmark Tests (`:core`).
 */
class Tdd0335PartDEventAndBenchmarkTest {

    private fun makeAudioManager(): AudioManager {
        val backend = NullAudioFramework()
        return AudioManager(backend = backend).also {
            it.start()
            it.atcSystem.setEnabled(false)
        }
    }

    // -------------------------------------------------------------------------
    // D1. Event-Driven Audio State Pipeline
    // -------------------------------------------------------------------------

    @Test
    fun emptyTick_dispatchesNothing_andTracksSkippedCount() {
        val am = makeAudioManager()
        try {
            val dispatchedBatches = AtomicInteger(0)
            val pipeline = AudioEventPipeline(
                spatialAudioSystem = am.spatialAudioSystem,
                atcSystem = am.atcSystem,
                voiceManager = am.voiceManager,
                dispatchExecutor = { task ->
                    dispatchedBatches.incrementAndGet()
                    task()
                }
            )
            val didWork1 = pipeline.onGameTick()
            val didWork2 = pipeline.onGameTick()
            val didWork3 = pipeline.onGameTick()

            assertFalse(didWork1)
            assertFalse(didWork2)
            assertFalse(didWork3)
            assertEquals(0, dispatchedBatches.get())
            assertEquals(0L, pipeline.getDispatchedBatchCount())
            assertEquals(3L, pipeline.getEmptyTickSkippedCount())
        } finally {
            am.release()
        }
    }

    @Test
    fun lagBurstEvents_automaticallyBatchedIntoSingleDispatch() {
        val am = makeAudioManager()
        try {
            val dispatchedBatches = AtomicInteger(0)
            val pipeline = AudioEventPipeline(
                spatialAudioSystem = am.spatialAudioSystem,
                atcSystem = am.atcSystem,
                voiceManager = am.voiceManager,
                dispatchExecutor = { task ->
                    dispatchedBatches.incrementAndGet()
                    task()
                }
            )

            // Simulate multiple events arriving during a lag spike before next tick
            pipeline.publish(AudioStateEvent.BlockChanged(1, 64, 1))
            pipeline.publish(AudioStateEvent.BlockChanged(2, 64, 1))
            pipeline.publish(AudioStateEvent.ChunkChanged(0, 0))
            pipeline.publish(AudioStateEvent.ListenerMoved(Vec3(1.0, 64.0, 0.0), Vec3(0.0, 0.0, -1.0)))
            pipeline.publish(AudioStateEvent.ListenerMoved(Vec3(5.0, 64.0, 0.0), Vec3(0.0, 0.0, -1.0)))

            assertEquals(5, pipeline.getPendingEventCount())
            assertTrue(pipeline.onGameTick())
            assertEquals(1, dispatchedBatches.get())
            assertEquals(1L, pipeline.getDispatchedBatchCount())
            assertEquals(5L, pipeline.getDispatchedEventCount())
            assertEquals(0, pipeline.getPendingEventCount())
            // Coalesced to latest listener transform
            assertEquals(5.0, am.spatialAudioSystem.listenerState.position.x, 1e-5)
            assertTrue(pipeline.listenerMoveInvalidationPending)
        } finally {
            am.release()
        }
    }

    @Test
    fun listenerMoveRecompute_defaultsTo10Ticks_andHonorsConfigurableBounds5To30() {
        val am = makeAudioManager()
        try {
            val pipeline = AudioEventPipeline(
                spatialAudioSystem = am.spatialAudioSystem,
                atcSystem = am.atcSystem,
                voiceManager = am.voiceManager
            )

            assertEquals(10, pipeline.recomputeIntervalTicks)
            assertEquals(5, pipeline.minIntervalTicks)
            assertEquals(30, pipeline.maxIntervalTicks)

            // Clamp outside 5..30
            assertEquals(5, pipeline.setRecomputeIntervalTicks(1))
            assertEquals(30, pipeline.setRecomputeIntervalTicks(99))
            assertEquals(12, pipeline.setRecomputeIntervalTicks(12))

            // Dynamic min/max bounds clamp active interval
            pipeline.setIntervalBounds(minTicks = 8, maxTicks = 10)
            assertEquals(8, pipeline.minIntervalTicks)
            assertEquals(10, pipeline.maxIntervalTicks)
            assertEquals(10, pipeline.recomputeIntervalTicks)
            assertEquals(8, pipeline.setRecomputeIntervalTicks(5))
        } finally {
            am.release()
        }
    }

    @Test
    fun stationarySource_updatesRelativeToMovingListenerOnNextTickwiseRecompute() {
        val am = makeAudioManager()
        try {
            val clip = WavSoundDecoder.generateSine(frequencyHz = 440.0, durationSeconds = 1.0, sampleRate = 48000)
            am.soundRegistry.registerBuiltIn(SoundDefinition("test:beacon", "builtin://sine", maxDistance = 32.0f), clip)

            am.eventPipeline.setRecomputeIntervalTicks(5)
            am.updateListenerTransform(Vec3(0.0, 64.0, 0.0), Vec3(0.0, 0.0, -1.0))
            val handle = am.playSound("test:beacon", "mod_a", position = Vec3(8.0, 64.0, 0.0), looping = true)

            // Seed initial spatial state at origin (sound is to the RIGHT)
            am.onAudioTick()
            val panBefore = am.voiceManager.getVoice(handle.id)!!.stereoPan
            assertTrue("Expected positive right pan before move, got $panBefore", panBefore > 0.2f)

            // Move listener to x=16 so the stationary sound at x=8 is now to the LEFT
            am.updateListenerTransform(Vec3(16.0, 64.0, 0.0), Vec3(0.0, 0.0, -1.0))
            val recomputesBefore = am.eventPipeline.getTickwiseRecomputeCount()

            // First 4 ticks should not trigger tickwise recompute yet
            repeat(4) { am.onGameTick() }
            assertEquals(recomputesBefore, am.eventPipeline.getTickwiseRecomputeCount())

            // 5th tick triggers tickwise recompute and updates stationary source pan
            am.onGameTick()
            assertEquals(recomputesBefore + 1L, am.eventPipeline.getTickwiseRecomputeCount())
            val panAfter = am.voiceManager.getVoice(handle.id)!!.stereoPan
            assertTrue("Expected negative left pan after listener moved past source, got $panAfter", panAfter < -0.2f)
        } finally {
            am.release()
        }
    }

    @Test
    fun oneShotAndLooping_areTrackedSeparately() {
        val am = makeAudioManager()
        try {
            val shortClip = WavSoundDecoder.generateSine(frequencyHz = 440.0, durationSeconds = 0.2, sampleRate = 48000)
            val longClip = WavSoundDecoder.generateSine(frequencyHz = 440.0, durationSeconds = 1.5, sampleRate = 48000)
            am.soundRegistry.registerBuiltIn(SoundDefinition("test:short", "builtin://short"), shortClip)
            am.soundRegistry.registerBuiltIn(SoundDefinition("test:loop", "builtin://loop"), longClip)

            val oneShotHandle = am.playSound("test:short", "mod_a", position = Vec3(1.0, 64.0, 0.0), looping = false)
            val loopHandle = am.playSound("test:loop", "mod_a", position = Vec3(2.0, 64.0, 0.0), looping = true)

            assertNotNull(am.eventPipeline.getOneShot(oneShotHandle.id))
            assertNull(am.eventPipeline.getLoop(oneShotHandle.id))
            assertNotNull(am.eventPipeline.getLoop(loopHandle.id))
            assertNull(am.eventPipeline.getOneShot(loopHandle.id))
            assertEquals(1, am.eventPipeline.getTrackedOneShotCount())
            assertEquals(1, am.eventPipeline.getTrackedLoopCount())

            am.stopSound(oneShotHandle, "mod_a", allowCrossMod = false)
            assertEquals(0, am.eventPipeline.getTrackedOneShotCount())
            assertEquals(1, am.eventPipeline.getTrackedLoopCount())

            am.stopSound(loopHandle, "mod_a", allowCrossMod = false)
            assertEquals(0, am.eventPipeline.getTrackedLoopCount())
        } finally {
            am.release()
        }
    }

    @Test
    fun longOneShot_isTickUpdated_andSupportsFieldOverrides() {
        val am = makeAudioManager()
        try {
            val shortClip = WavSoundDecoder.generateSine(frequencyHz = 440.0, durationSeconds = 0.1, sampleRate = 48000)
            val longClip = WavSoundDecoder.generateSine(frequencyHz = 440.0, durationSeconds = 1.2, sampleRate = 48000)
            am.soundRegistry.registerBuiltIn(SoundDefinition("test:short_os", "builtin://s"), shortClip)
            am.soundRegistry.registerBuiltIn(SoundDefinition("test:long_os", "builtin://l"), longClip)

            val shortHandle = am.playSound("test:short_os", "mod_a", position = Vec3(0.0, 64.0, 0.0), looping = false)
            val longHandle = am.playSound("test:long_os", "mod_a", position = Vec3(0.0, 64.0, 0.0), looping = false)

            am.onGameTick()
            am.onGameTick()

            assertEquals(0L, am.eventPipeline.getOneShot(shortHandle.id)!!.tickUpdateCount)
            assertTrue(am.eventPipeline.getOneShot(longHandle.id)!!.tickUpdateCount >= 2L)

            // Field override updates even an active one-shot
            am.eventPipeline.publish(
                AudioStateEvent.OneShotFieldUpdated(
                    handleId = longHandle.id,
                    position = Vec3(9.0, 64.0, 0.0),
                    updatePosition = true,
                    volume = 0.42f,
                    pitch = 1.3f
                )
            )
            am.onGameTick()

            val entry = am.eventPipeline.getOneShot(longHandle.id)!!
            val voice = am.voiceManager.getVoice(longHandle.id)!!
            assertTrue(entry.fieldOverrideApplied)
            assertEquals(9.0, voice.position!!.x, 1e-5)
            assertEquals(0.42f, voice.volume, 1e-5f)
            assertEquals(1.3f, voice.pitch, 1e-5f)
        } finally {
            am.release()
        }
    }

    // -------------------------------------------------------------------------
    // D2. Benchmark Consent, Background Execution, Reproducibility & Defaults
    // -------------------------------------------------------------------------

    @Test
    fun benchmarkConsentCopy_matchesExactLockedText() {
        assertEquals("TESSELATE WANTS TO TEST", AudioBenchmarkConsentCopy.TITLE)
        val expectedBody =
            "Hey, it's me, Nitrous here.\n" +
                "Testing will let the app know your limits (without frying your phone)\n" +
                "and make performance tweaks accordingly.\n" +
                "You will see every proposed change before you accept.\n" +
                "Soooo do you consent, yo?\n" +
                "You can always do it again in Miscellaneous or Audio settings."
        assertEquals(expectedBody, AudioBenchmarkConsentCopy.BODY)
        assertEquals("[ PROCEED. ]", AudioBenchmarkConsentCopy.PROCEED_BUTTON)
        assertEquals("[ NO THANKS ]", AudioBenchmarkConsentCopy.DECLINE_BUTTON)
    }

    @Test
    fun benchmarkExecution_runsOnBackgroundThread_andPausesGameplayWhileRunning() {
        val am = makeAudioManager()
        try {
            val pauseHistory = mutableListOf<Boolean>()
            val doneLatch = CountDownLatch(1)
            val callerThread = Thread.currentThread().name

            val controller = AudioBenchmarkController(
                audioManager = am,
                workloadRunner = { metrics ->
                    AudioBenchmarkRunner.buildDeterministicProposal(
                        AudioBenchmarkMetrics(
                            workloadId = metrics.id,
                            cpuUtilizationRatio = 0.30f,
                            callbackPeriodNs = 10_000_000L,
                            p95ElapsedNs = 2_000_000L,
                            p99ElapsedNs = 3_000_000L,
                            underrunCount = 0,
                            advertisedMaxVoices = 256,
                            stableTestedVoices = 256,
                            stabilityPassed = true
                        )
                    )
                },
                onPauseGameplayChanged = { paused -> pauseHistory.add(paused) }
            )

            controller.requestRecalibration(inWorld = false)
            controller.proceedWithConsent(runOnBackgroundThread = true) {
                doneLatch.countDown()
            }

            assertTrue("Benchmark did not finish in time", doneLatch.await(5, TimeUnit.SECONDS))
            assertEquals("Tessellate-AudioBenchmark", controller.lastRunThreadName)
            assertTrue(controller.lastRunThreadName != callerThread)
            assertEquals(listOf(true, false), pauseHistory)
            assertTrue(controller.uiState is AudioBenchmarkController.UiState.ReviewingResults)
        } finally {
            am.release()
        }
    }

    @Test
    fun decliningBenchmark_appliesConservativeDefaults() {
        val am = makeAudioManager()
        try {
            // Start from higher values so we verify conservative defaults overwrite them
            am.setVoicePoolProfile(VoicePoolProfile.HIGH)
            am.setResamplingQuality(ResamplingQuality.CUBIC)
            am.occlusionSystem.updateConfig(am.occlusionSystem.config.copy(gridSize = 48))

            val controller = AudioBenchmarkController(audioManager = am)
            assertTrue(controller.maybeOfferFirstLaunch(inWorld = false))

            val proposal = controller.declineConsent()
            assertTrue(proposal.isConservativeDefault)
            assertEquals(VoicePoolProfile.LOW, am.getVoicePoolProfile())
            assertEquals(64, am.getVoiceBudget().maxVoices)
            assertEquals(ResamplingQuality.LINEAR, am.getResamplingQuality())
            assertEquals(16, am.occlusionSystem.config.gridSize)
            assertEquals(AudioBenchmarkController.UiState.Idle, controller.uiState)
        } finally {
            am.release()
        }
    }

    @Test
    fun firstLaunchAutoOffer_firesOnce_andNeverRepromptsAutomatically() {
        val am = makeAudioManager()
        try {
            var persistCount = 0
            val controller = AudioBenchmarkController(
                audioManager = am,
                onFirstLaunchOfferPersisted = { persistCount++ }
            )

            assertTrue(controller.maybeOfferFirstLaunch(inWorld = false))
            assertEquals(1, persistCount)
            assertTrue(controller.firstLaunchOfferShown)
            controller.declineConsent()

            // Never auto-prompts again
            assertFalse(controller.maybeOfferFirstLaunch(inWorld = false))
            assertEquals(1, persistCount)
            assertEquals(AudioBenchmarkController.UiState.Idle, controller.uiState)

            // Manual recalibration ALWAYS requires fresh consent
            controller.requestRecalibration(inWorld = false)
            assertTrue(controller.uiState is AudioBenchmarkController.UiState.AwaitingConsent)
            val state = controller.uiState as AudioBenchmarkController.UiState.AwaitingConsent
            assertTrue(state.isManualRecalibration)
        } finally {
            am.release()
        }
    }

    @Test
    fun recalibration_insideActiveWorld_throwsIllegalStateException() {
        val am = makeAudioManager()
        try {
            val controller = AudioBenchmarkController(audioManager = am)
            var threw = false
            try {
                controller.requestRecalibration(inWorld = true)
            } catch (_: IllegalStateException) {
                threw = true
            }
            assertTrue("Expected IllegalStateException when recalibrating inside a world", threw)
            assertEquals(AudioBenchmarkController.UiState.Idle, controller.uiState)
        } finally {
            am.release()
        }
    }

    @Test
    fun sameBenchmarkMetrics_produceIdenticalDeterministicProposal() {
        val metrics = AudioBenchmarkMetrics(
            workloadId = "mn_standard_v1",
            cpuUtilizationRatio = 0.54f,
            callbackPeriodNs = 10_000_000L,
            p95ElapsedNs = 4_800_000L,
            p99ElapsedNs = 6_100_000L,
            underrunCount = 0,
            advertisedMaxVoices = 256,
            stableTestedVoices = 128,
            stabilityPassed = true
        )

        val run1 = AudioBenchmarkRunner.buildDeterministicProposal(metrics)
        val run2 = AudioBenchmarkRunner.buildDeterministicProposal(metrics)

        assertEquals(run1, run2)
        assertEquals(VoicePoolProfile.MEDIUM, run1.recommendedProfile)
        assertEquals(ResamplingQuality.CUBIC, run1.recommendedResampling)
        assertEquals(15, run1.recommendedRecomputeIntervalTicks)
    }

    @Test
    fun partialProposalAcceptance_onlyAppliesToggledChanges() {
        val am = makeAudioManager()
        try {
            am.setResamplingQuality(ResamplingQuality.CUBIC)
            am.occlusionSystem.updateConfig(am.occlusionSystem.config.copy(gridSize = 32))

            val proposal = AudioBenchmarkRunner.buildDeterministicProposal(
                AudioBenchmarkMetrics(
                    workloadId = "partial_test",
                    cpuUtilizationRatio = 0.85f,
                    callbackPeriodNs = 10_000_000L,
                    p95ElapsedNs = 9_200_000L,
                    p99ElapsedNs = 11_000_000L,
                    underrunCount = 3,
                    advertisedMaxVoices = 256,
                    stableTestedVoices = 64,
                    stabilityPassed = false
                )
            )
            val controller = AudioBenchmarkController(
                audioManager = am,
                workloadRunner = { proposal }
            )

            controller.requestRecalibration(inWorld = false)
            controller.proceedWithConsent(runOnBackgroundThread = false)
            // Reject resampling change, keep occlusion change
            controller.setChangeAccepted(BenchmarkSettingKey.RESAMPLING_QUALITY, false)
            controller.acceptProposalAndApply()

            // Resampling stayed CUBIC (rejected), occlusion updated to 16 (accepted)
            assertEquals(ResamplingQuality.CUBIC, am.getResamplingQuality())
            assertEquals(16, am.occlusionSystem.config.gridSize)
            assertEquals(AudioBenchmarkController.UiState.Idle, controller.uiState)
        } finally {
            am.release()
        }
    }

    @Test
    fun appendixA1_benchmarkDecisionBands_andRecurringUnderruns() {
        fun metrics(p95Ns: Long, underruns: Int = 0, stable: Boolean = true) = AudioBenchmarkMetrics(
            workloadId = "a1_test",
            cpuUtilizationRatio = 0.30f,
            callbackPeriodNs = 10_000_000L,
            p95ElapsedNs = p95Ns,
            p99ElapsedNs = p95Ns,
            underrunCount = underruns,
            advertisedMaxVoices = 512,
            stableTestedVoices = 512,
            stabilityPassed = stable
        )

        val under25 = AudioBenchmarkRunner.buildDeterministicProposal(metrics(2_000_000L))
        assertEquals(ResamplingQuality.CUBIC, under25.recommendedResampling)
        assertTrue(under25.changes.first { it.key == BenchmarkSettingKey.RESAMPLING_QUALITY }.recommendedDisplayValue.contains("High Clarity"))

        val mid25to50 = AudioBenchmarkRunner.buildDeterministicProposal(metrics(3_500_000L))
        assertEquals(ResamplingQuality.CUBIC, mid25to50.recommendedResampling)
        assertTrue(mid25to50.changes.first { it.key == BenchmarkSettingKey.RESAMPLING_QUALITY }.recommendedDisplayValue.contains("Monitor p99"))

        val mid50to70 = AudioBenchmarkRunner.buildDeterministicProposal(metrics(6_000_000L))
        assertEquals(ResamplingQuality.CUBIC, mid50to70.recommendedResampling)
        assertTrue(mid50to70.changes.first { it.key == BenchmarkSettingKey.RESAMPLING_QUALITY }.recommendedDisplayValue.contains("Linear Candidate"))

        val over70 = AudioBenchmarkRunner.buildDeterministicProposal(metrics(7_500_000L))
        assertEquals(ResamplingQuality.LINEAR, over70.recommendedResampling)

        val recurring = AudioBenchmarkRunner.buildDeterministicProposal(metrics(2_000_000L, underruns = 2, stable = false))
        assertEquals(VoicePoolProfile.LOW, recurring.recommendedProfile)
        assertEquals(ResamplingQuality.LINEAR, recurring.recommendedResampling)
        assertEquals(16, recurring.recommendedOcclusionGridSize)
    }
}
