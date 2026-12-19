package com.nitrous.tessellate.audio

import com.nitrous.tessellate.math.Vec3
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil

/**
 * Exact locked consent prompt text required by TDD-033.5 Part D2.
 */
object AudioBenchmarkConsentCopy {
    const val TITLE = "TESSELATE WANTS TO TEST"

    const val BODY =
        "Hey, it's me, Nitrous here.\n" +
            "Testing will let the app know your limits (without frying your phone)\n" +
            "and make performance tweaks accordingly.\n" +
            "You will see every proposed change before you accept.\n" +
            "Soooo do you consent, yo?\n" +
            "You can always do it again in Debug Settings."

    const val PROCEED_BUTTON = "[ PROCEED. ]"
    const val DECLINE_BUTTON = "[ NO THANKS ]"
}

/**
 * Deterministic, repeatable benchmark workload specification (0.2 correction 3).
 * Running the same workload twice must produce identical tuning proposals.
 */
data class BenchmarkWorkload(
    val id: String = "mn_standard_v1",
    val sampleRateHz: Int = 48000,
    val framesPerBuffer: Int = 480, // 48,000 / 480 = 100 blocks/sec (10ms callback period)
    val blocksPerStage: Int = 20,
    val voiceStages: List<Int> = listOf(32, 64, 128),
    val advertisedMaxVoices: Int = 256
) {
    val callbackPeriodNs: Long
        get() = ((framesPerBuffer.toDouble() / sampleRateHz.toDouble()) * 1_000_000_000.0).toLong()
}

/**
 * Measured metrics returned by a single benchmark run (callback-period-relative).
 */
data class AudioBenchmarkMetrics(
    val workloadId: String,
    val cpuUtilizationRatio: Float,
    val callbackPeriodNs: Long,
    val p95ElapsedNs: Long,
    val p99ElapsedNs: Long,
    val underrunCount: Int,
    val advertisedMaxVoices: Int,
    val stableTestedVoices: Int,
    val stabilityPassed: Boolean
) {
    val p95PeriodRatio: Float
        get() = if (callbackPeriodNs > 0L) p95ElapsedNs.toFloat() / callbackPeriodNs.toFloat() else 0.0f

    val p99PeriodRatio: Float
        get() = if (callbackPeriodNs > 0L) p99ElapsedNs.toFloat() / callbackPeriodNs.toFloat() else 0.0f
}

/**
 * Stable identifier for each tweak proposed by the deterministic benchmark mapper.
 */
enum class BenchmarkSettingKey {
    VOICE_POOL_PROFILE,
    RESAMPLING_QUALITY,
    OCCLUSION_GRID_SIZE,
    RECOMPUTE_INTERVAL_TICKS,
    PERFORMANCE_MODE
}

/**
 * A single proposed setting tweak with human-readable labels and expandable raw diagnostics.
 */
data class ProposedSettingChange(
    val key: BenchmarkSettingKey,
    val label: String,
    val recommendedDisplayValue: String,
    val rawValue: String,
    val reason: String,
    var accepted: Boolean = true
)

/**
 * Full deterministic benchmark outcome ready for player review.
 */
data class AudioBenchmarkProposal(
    val metrics: AudioBenchmarkMetrics,
    val recommendedProfile: VoicePoolProfile,
    val recommendedResampling: ResamplingQuality,
    val recommendedOcclusionGridSize: Int,
    val recommendedRecomputeIntervalTicks: Int,
    val recommendedPerformanceMode: Boolean,
    val changes: List<ProposedSettingChange>,
    val isConservativeDefault: Boolean = false
)

/**
 * Locked conservative defaults applied when the player chooses `[ NO THANKS ]` (Appendix A1).
 */
object ConservativeAudioDefaults {
    val voiceProfile: VoicePoolProfile = VoicePoolProfile.LOW
    const val voiceCap: Int = 64
    val resamplingQuality: ResamplingQuality = ResamplingQuality.LINEAR
    const val occlusionGridSize: Int = 16
    const val recomputeIntervalTicks: Int = 10
    const val performanceMode: Boolean = true

    fun applyTo(audioManager: AudioManager) {
        audioManager.applyBenchmarkVoiceProfile(
            advertisedMaxVoices = audioManager.getCapabilities().maxVoices.coerceAtLeast(voiceCap),
            stableTestedVoices = voiceCap,
            hasSevereUnderruns = false
        )
        audioManager.setVoicePoolProfile(voiceProfile)
        audioManager.setResamplingQuality(resamplingQuality)
        audioManager.occlusionSystem.updateConfig(
            audioManager.occlusionSystem.config.copy(
                gridSize = occlusionGridSize,
                recomputeIntervalTicks = recomputeIntervalTicks
            )
        )
        audioManager.eventPipeline.setRecomputeIntervalTicks(recomputeIntervalTicks)
        audioManager.setAdaptiveRatePerformanceMode(performanceMode)
    }

    fun asProposal(advertisedMaxVoices: Int = voiceCap): AudioBenchmarkProposal {
        val metrics = AudioBenchmarkMetrics(
            workloadId = "conservative_defaults",
            cpuUtilizationRatio = 0.0f,
            callbackPeriodNs = 10_000_000L,
            p95ElapsedNs = 0L,
            p99ElapsedNs = 0L,
            underrunCount = 0,
            advertisedMaxVoices = advertisedMaxVoices,
            stableTestedVoices = voiceCap,
            stabilityPassed = true
        )
        return AudioBenchmarkProposal(
            metrics = metrics,
            recommendedProfile = voiceProfile,
            recommendedResampling = resamplingQuality,
            recommendedOcclusionGridSize = occlusionGridSize,
            recommendedRecomputeIntervalTicks = recomputeIntervalTicks,
            recommendedPerformanceMode = performanceMode,
            changes = listOf(
                ProposedSettingChange(
                    key = BenchmarkSettingKey.VOICE_POOL_PROFILE,
                    label = "Voice Pool",
                    recommendedDisplayValue = "Low (64 voices)",
                    rawValue = "profile=low; maxVoices=64",
                    reason = "Conservative default applied because benchmark was skipped."
                ),
                ProposedSettingChange(
                    key = BenchmarkSettingKey.RESAMPLING_QUALITY,
                    label = "Audio Resampling",
                    recommendedDisplayValue = "Linear (Lightweight)",
                    rawValue = "quality=linear",
                    reason = "Lowest CPU overhead until calibrated."
                ),
                ProposedSettingChange(
                    key = BenchmarkSettingKey.OCCLUSION_GRID_SIZE,
                    label = "Occlusion Cache",
                    recommendedDisplayValue = "16×16 grid",
                    rawValue = "gridSize=16; bytes=128",
                    reason = "Conservative 4-bit memory & recompute footprint."
                )
            ),
            isConservativeDefault = true
        )
    }
}

/**
 * Runs repeatable audio benchmark workloads on a background thread and maps measured metrics
 * deterministically (Appendix A1) to proposed setting tweaks.
 */
object AudioBenchmarkRunner {

    /**
     * Pure deterministic decision mapping (Appendix A1).
     * Given identical [AudioBenchmarkMetrics], always returns the exact same [AudioBenchmarkProposal].
     */
    fun buildDeterministicProposal(metrics: AudioBenchmarkMetrics): AudioBenchmarkProposal {
        val recurringUnderruns = metrics.underrunCount >= 2 || !metrics.stabilityPassed
        val profile = if (recurringUnderruns) {
            ConservativeAudioDefaults.voiceProfile
        } else {
            VoicePoolProfile.selectFromBenchmark(
                advertisedMaxVoices = metrics.advertisedMaxVoices,
                stableTestedVoices = metrics.stableTestedVoices,
                hasSevereUnderruns = false
            )
        }

        val p95 = metrics.p95PeriodRatio
        val p99 = metrics.p99PeriodRatio
        val p99Exceeded = p99 >= ResamplingBenchmarkStats.DEFAULT_LINEAR_FALLBACK_P99_RATIO
        val (resampling, resamplingLabel, resamplingReason) = when {
            recurringUnderruns -> Triple(
                ResamplingQuality.LINEAR,
                "Linear (Conservative Config)",
                "Recurring underruns detected — using conservative defaults for stability."
            )
            p95 > ResamplingBenchmarkStats.DEFAULT_LINEAR_FALLBACK_P95_RATIO || p99Exceeded -> Triple(
                ResamplingQuality.LINEAR,
                "Linear (Lightweight)",
                "Callback p95 exceeded 70% (or high p99) — switching to linear for headroom."
            )
            p95 >= 0.50f -> Triple(
                ResamplingQuality.CUBIC,
                "Cubic (Linear Candidate)",
                "p95 is 50–70% of callback period; linear is recommended if spikes appear."
            )
            p95 >= 0.25f -> Triple(
                ResamplingQuality.CUBIC,
                "Cubic (Monitor p99)",
                "p95 is 25–50% of callback period; monitoring p99 stability."
            )
            else -> Triple(
                ResamplingQuality.CUBIC,
                "Cubic (High Clarity)",
                "p95 is under 25% of callback period — plenty of headroom for cubic."
            )
        }

        val occlusionGrid = when {
            recurringUnderruns || p95 > 0.70f -> ConservativeAudioDefaults.occlusionGridSize
            p95 >= 0.40f || profile == VoicePoolProfile.MEDIUM -> 24
            profile == VoicePoolProfile.ULTRA -> 48
            else -> 32
        }

        val recomputeTicks = when {
            recurringUnderruns || metrics.cpuUtilizationRatio >= 0.75f -> 20
            metrics.cpuUtilizationRatio >= 0.50f -> 15
            else -> 10
        }

        val perfMode = recurringUnderruns || profile == VoicePoolProfile.LOW || p95 > 0.70f

        val changes = listOf(
            ProposedSettingChange(
                key = BenchmarkSettingKey.VOICE_POOL_PROFILE,
                label = "Voice Pool",
                recommendedDisplayValue = "${profile.name.lowercase().replaceFirstChar { it.uppercase() }} (${profile.targetVoices} voices)",
                rawValue = "advertised=${metrics.advertisedMaxVoices}; stable=${metrics.stableTestedVoices}; underruns=${metrics.underrunCount}",
                reason = if (recurringUnderruns) {
                    "Recurring underruns detected — conservative Low (64) profile selected."
                } else {
                    "Matched to measured stable voice capacity."
                }
            ),
            ProposedSettingChange(
                key = BenchmarkSettingKey.RESAMPLING_QUALITY,
                label = "Audio Resampling",
                recommendedDisplayValue = resamplingLabel,
                rawValue = "p95=${formatPct(p95)}; p99=${formatPct(p99)}",
                reason = resamplingReason
            ),
            ProposedSettingChange(
                key = BenchmarkSettingKey.OCCLUSION_GRID_SIZE,
                label = "Occlusion Cache",
                recommendedDisplayValue = "${occlusionGrid}×${occlusionGrid} grid",
                rawValue = "gridSize=$occlusionGrid; bytes=${(occlusionGrid * occlusionGrid + 1) / 2}",
                reason = "Balanced 4-bit cache size for your device speed."
            ),
            ProposedSettingChange(
                key = BenchmarkSettingKey.RECOMPUTE_INTERVAL_TICKS,
                label = "Spatial Refresh Rate",
                recommendedDisplayValue = "Every $recomputeTicks ticks",
                rawValue = "intervalTicks=$recomputeTicks; range=5..30",
                reason = "Tickwise spatial update cadence tuned to CPU load."
            ),
            ProposedSettingChange(
                key = BenchmarkSettingKey.PERFORMANCE_MODE,
                label = "Tier Hold Mode",
                recommendedDisplayValue = if (perfMode) "On (Performance Hold)" else "Off (Contiguous Tiers)",
                rawValue = "performanceMode=$perfMode; cpu=${formatPct(metrics.cpuUtilizationRatio)}",
                reason = if (perfMode) {
                    "Reduces sample-rate tier switching on tighter headroom."
                } else {
                    "Uses smooth contiguous quality transitions."
                }
            )
        )

        return AudioBenchmarkProposal(
            metrics = metrics,
            recommendedProfile = profile,
            recommendedResampling = resampling,
            recommendedOcclusionGridSize = occlusionGrid,
            recommendedRecomputeIntervalTicks = recomputeTicks,
            recommendedPerformanceMode = perfMode,
            changes = changes,
            isConservativeDefault = false
        )
    }

    /**
     * Executes a deterministic synthetic audio workload using an isolated `:core` mixer pipeline
     * so live game audio is never disturbed. Safe to invoke on a background thread.
     */
    fun runWorkload(workload: BenchmarkWorkload = BenchmarkWorkload()): AudioBenchmarkProposal {
        val clip = WavSoundDecoder.generateSine(frequencyHz = 440.0, durationSeconds = 0.25, sampleRate = workload.sampleRateHz)
        val periodNs = workload.callbackPeriodNs.coerceAtLeast(1L)
        val blockTimings = ArrayList<Long>(workload.blocksPerStage * workload.voiceStages.size)

        var maxStableVoices = workload.voiceStages.firstOrNull() ?: 64
        var underruns = 0
        var totalElapsedNs = 0L

        for (stageVoices in workload.voiceStages) {
            val vm = VoiceManager(initialHardwareMaxVoices = workload.advertisedMaxVoices)
            vm.setVoiceBudget(stageVoices)
            vm.priorityReserveCount = 0
            val pool = AudioBufferPool(slotCount = 4, maxFramesPerBuffer = workload.framesPerBuffer, channels = 2)
            val freeQ = AudioBufferQueue(4)
            val readyQ = AudioBufferQueue(4)
            pool.seedFreeQueue(freeQ)
            val mixer = AudioMixer(vm, pool, freeQ, readyQ)
            mixer.atcSystem.setEnabled(false)
            mixer.spatialAudioSystem.updateListener(
                SpatialListenerState.fromPositionAndForward(Vec3(0.0, 64.0, 0.0), Vec3(0.0, 0.0, -1.0))
            )

            // Deterministic ring placement so every run evaluates the exact same workload
            for (i in 0 until stageVoices) {
                val angle = (i.toDouble() / stageVoices.toDouble()) * Math.PI * 2.0
                val x = kotlin.math.cos(angle) * 4.0
                val z = kotlin.math.sin(angle) * 4.0
                vm.spawnVoice(
                    event = SoundEvent(
                        id = "bench:v_${i % 6}",
                        file = "builtin://sine",
                        position = Vec3(x, 64.0, z),
                        volume = 0.6f,
                        pitch = 1.0f,
                        looping = true,
                        category = SoundCategory.SFX,
                        genre = SoundGenre.MONSTER,
                        importance = 5.0f,
                        sumMixable = (i % 2 == 0)
                    ),
                    ownerModId = "benchmark",
                    clip = clip
                )
            }

            var stageUnderruns = 0
            for (b in 0 until workload.blocksPerStage) {
                val t0 = System.nanoTime()
                val slotIdx = mixer.mixNextBlock(workload.sampleRateHz, workload.framesPerBuffer)
                val dt = (System.nanoTime() - t0).coerceAtLeast(1L)
                blockTimings.add(dt)
                totalElapsedNs += dt
                if (dt > periodNs) {
                    stageUnderruns++
                }
                if (slotIdx != AudioBufferQueue.EMPTY) {
                    readyQ.poll()
                    freeQ.offer(slotIdx)
                }
            }

            underruns += stageUnderruns
            if (stageUnderruns == 0) {
                maxStableVoices = stageVoices
            }
        }

        val sorted = blockTimings.toLongArray().also { it.sort() }
        val p95 = if (sorted.isNotEmpty()) sorted[(ceil(sorted.size * 0.95).toInt() - 1).coerceIn(0, sorted.lastIndex)] else 0L
        val p99 = if (sorted.isNotEmpty()) sorted[(ceil(sorted.size * 0.99).toInt() - 1).coerceIn(0, sorted.lastIndex)] else 0L
        val totalBudgetNs = (periodNs * blockTimings.size.coerceAtLeast(1)).toDouble()
        val cpuRatio = (totalElapsedNs.toDouble() / totalBudgetNs).toFloat().coerceIn(0.0f, 1.0f)
        val stabilityPassed = underruns < 2 && p99.toFloat() / periodNs.toFloat() < 1.25f

        val metrics = AudioBenchmarkMetrics(
            workloadId = workload.id,
            cpuUtilizationRatio = cpuRatio,
            callbackPeriodNs = periodNs,
            p95ElapsedNs = p95,
            p99ElapsedNs = p99,
            underrunCount = underruns,
            advertisedMaxVoices = workload.advertisedMaxVoices,
            stableTestedVoices = maxStableVoices,
            stabilityPassed = stabilityPassed
        )
        return buildDeterministicProposal(metrics)
    }

    /**
     * Applies only the accepted [ProposedSettingChange] entries to [audioManager].
     */
    fun applyAcceptedChanges(audioManager: AudioManager, proposal: AudioBenchmarkProposal) {
        for (change in proposal.changes) {
            if (!change.accepted) continue
            when (change.key) {
                BenchmarkSettingKey.VOICE_POOL_PROFILE -> {
                    audioManager.applyBenchmarkVoiceProfile(
                        advertisedMaxVoices = proposal.metrics.advertisedMaxVoices.coerceAtLeast(64),
                        stableTestedVoices = proposal.metrics.stableTestedVoices,
                        hasSevereUnderruns = !proposal.metrics.stabilityPassed
                    )
                    audioManager.setVoicePoolProfile(proposal.recommendedProfile)
                }
                BenchmarkSettingKey.RESAMPLING_QUALITY -> {
                    audioManager.setResamplingQuality(proposal.recommendedResampling)
                }
                BenchmarkSettingKey.OCCLUSION_GRID_SIZE -> {
                    audioManager.occlusionSystem.updateConfig(
                        audioManager.occlusionSystem.config.copy(gridSize = proposal.recommendedOcclusionGridSize)
                    )
                }
                BenchmarkSettingKey.RECOMPUTE_INTERVAL_TICKS -> {
                    audioManager.eventPipeline.setRecomputeIntervalTicks(proposal.recommendedRecomputeIntervalTicks)
                }
                BenchmarkSettingKey.PERFORMANCE_MODE -> {
                    audioManager.setAdaptiveRatePerformanceMode(proposal.recommendedPerformanceMode)
                }
            }
        }
    }

    private fun formatPct(ratio: Float): String = "${"%.1f".format(ratio * 100.0f)}%"
}

/**
 * State machine enforcing Part D2 consent, background execution, gameplay pause,
 * first-launch auto-offer once, and strict prohibition of in-world recalibration.
 */
class AudioBenchmarkController(
    private val audioManager: AudioManager,
    private val workloadRunner: (BenchmarkWorkload) -> AudioBenchmarkProposal = { AudioBenchmarkRunner.runWorkload(it) },
    private val onPauseGameplayChanged: (Boolean) -> Unit = {},
    private val onFirstLaunchOfferPersisted: () -> Unit = {},
    initialFirstLaunchOffered: Boolean = false
) {
    sealed class UiState {
        data object Idle : UiState()
        data class AwaitingConsent(val isManualRecalibration: Boolean) : UiState()
        data object Running : UiState()
        data class ReviewingResults(
            val proposal: AudioBenchmarkProposal,
            val showRawNumbers: Boolean = false
        ) : UiState()
    }

    @Volatile
    var uiState: UiState = UiState.Idle
        private set

    @Volatile
    var firstLaunchOfferShown: Boolean = initialFirstLaunchOffered
        private set

    @Volatile
    var lastRunThreadName: String? = null
        private set

    @Volatile
    var onStateChanged: ((UiState) -> Unit)? = null

    private val running = AtomicBoolean(false)

    /**
     * Auto-offers the benchmark ONCE after the main menu loads.
     * Never prompts again automatically after declining or proceeding.
     */
    fun maybeOfferFirstLaunch(inWorld: Boolean): Boolean {
        if (inWorld || firstLaunchOfferShown || uiState != UiState.Idle) return false
        firstLaunchOfferShown = true
        onFirstLaunchOfferPersisted()
        setState(UiState.AwaitingConsent(isManualRecalibration = false))
        return true
    }

    /**
     * Requests manual recalibration (e.g., from Debug Settings).
     *
     * Rules:
     * - **Prohibited inside an active world** (throws [IllegalStateException] consistently).
     * - **Requires fresh consent every run** (always transitions to [UiState.AwaitingConsent]).
     */
    fun requestRecalibration(inWorld: Boolean) {
        if (inWorld) {
            throw IllegalStateException(
                "Audio benchmark recalibration is prohibited while inside an active world."
            )
        }
        setState(UiState.AwaitingConsent(isManualRecalibration = true))
    }

    /**
     * Handles `[ NO THANKS ]`: applies locked conservative defaults (Appendix A1) and closes prompt.
     */
    fun declineConsent(): AudioBenchmarkProposal {
        ConservativeAudioDefaults.applyTo(audioManager)
        onPauseGameplayChanged(false)
        setState(UiState.Idle)
        return ConservativeAudioDefaults.asProposal(audioManager.getCapabilities().maxVoices)
    }

    /**
     * Handles `[ PROCEED. ]`: pauses gameplay and executes the deterministic benchmark
     * strictly on a background thread (`Tessellate-AudioBenchmark`).
     */
    fun proceedWithConsent(
        workload: BenchmarkWorkload = BenchmarkWorkload(
            advertisedMaxVoices = audioManager.getCapabilities().maxVoices.coerceAtLeast(64)
        ),
        runOnBackgroundThread: Boolean = true,
        onComplete: ((AudioBenchmarkProposal) -> Unit)? = null
    ) {
        if (uiState !is UiState.AwaitingConsent) {
            throw IllegalStateException("Consent prompt must be accepted before running benchmark.")
        }
        if (!running.compareAndSet(false, true)) return
        onPauseGameplayChanged(true)
        setState(UiState.Running)

        val task = Runnable {
            try {
                lastRunThreadName = Thread.currentThread().name
                val proposal = workloadRunner(workload)
                setState(UiState.ReviewingResults(proposal = proposal, showRawNumbers = false))
                onComplete?.invoke(proposal)
            } finally {
                running.set(false)
                onPauseGameplayChanged(false)
            }
        }

        if (runOnBackgroundThread) {
            Thread(task, "Tessellate-AudioBenchmark").apply {
                priority = Thread.NORM_PRIORITY
                isDaemon = true
                start()
            }
        } else {
            task.run()
        }
    }

    fun toggleRawNumbers() {
        val cur = uiState
        if (cur is UiState.ReviewingResults) {
            setState(cur.copy(showRawNumbers = !cur.showRawNumbers))
        }
    }

    fun setChangeAccepted(key: BenchmarkSettingKey, accepted: Boolean) {
        val cur = uiState
        if (cur is UiState.ReviewingResults) {
            cur.proposal.changes.firstOrNull { it.key == key }?.accepted = accepted
            setState(cur.copy())
        }
    }

    fun acceptProposalAndApply() {
        val cur = uiState
        if (cur is UiState.ReviewingResults) {
            AudioBenchmarkRunner.applyAcceptedChanges(audioManager, cur.proposal)
        }
        setState(UiState.Idle)
    }

    fun dismissProposal() {
        setState(UiState.Idle)
    }

    private fun setState(next: UiState) {
        uiState = next
        onStateChanged?.invoke(next)
    }
}
