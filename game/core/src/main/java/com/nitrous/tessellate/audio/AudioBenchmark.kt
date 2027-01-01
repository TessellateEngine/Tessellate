package com.nitrous.tessellate.audio

import com.nitrous.tessellate.api.ApiResult
import com.nitrous.tessellate.api.ApiResultCode
import com.nitrous.tessellate.api.BenchmarkCode
import com.nitrous.tessellate.api.QueryResult
import com.nitrous.tessellate.math.Vec3
import com.nitrous.tessellate.simd.SimdPath
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil

/**
 * Exact locked consent prompt text required by TDD-033.5 Part D2 / TDD-035e §2.3.
 */
object AudioBenchmarkConsentCopy {
    const val TITLE = "TESSELATE WANTS TO TEST"

    const val BODY =
        "Hey, it's me, Nitrous here.\n" +
            "Testing will let the app know your limits (without frying your phone)\n" +
            "and make performance tweaks accordingly.\n" +
            "You will see every proposed change before you accept.\n" +
            "Soooo do you consent, yo?\n" +
            "You can always do it again in Miscellaneous or Audio settings."

    const val PROCEED_BUTTON = "[ PROCEED. ]"
    const val DECLINE_BUTTON = "[ NO THANKS ]"
}

/**
 * Benchmark execution scope using the single unified everything-benchmark controller (TDD-035e §2.5-2.6).
 */
enum class BenchmarkScope(val displayName: String) {
    EVERYTHING("Everything Benchmark"),
    AUDIO_ONLY("Audio Benchmark")
}

/**
 * Eligibility classification for the TDD-035e §2.1 everything-benchmark inventory.
 * Non-eligible settings are surfaced explicitly as "not benchmarkable", never silently omitted.
 */
enum class BenchmarkEligibility(val displayLabel: String) {
    ELIGIBLE("eligible"),
    NOT_BENCHMARKABLE("not benchmarkable")
}

/**
 * Single path entry in the unified everything-benchmark catalog.
 */
data class BenchmarkPathDescriptor(
    val id: String,
    val label: String,
    val category: String,
    val eligibility: BenchmarkEligibility,
    val reason: String
)

/**
 * Single source of truth listing both eligible performance-relevant paths (audio, SIMD, lighting,
 * tick rate/throttling, render distance/culling) and non-eligible settings explicitly tagged
 * "not benchmarkable" (TDD-035e §2.1).
 */
object BenchmarkPathCatalog {
    val ALL_PATHS: List<BenchmarkPathDescriptor> = buildList {
        // --- Eligible: Audio ---
        add(BenchmarkPathDescriptor("audio.voice_budget", "Voice Budget", "Audio", BenchmarkEligibility.ELIGIBLE, "Scales active voice mixing CPU cost."))
        add(BenchmarkPathDescriptor("audio.resampling_quality", "Resampling Quality", "Audio", BenchmarkEligibility.ELIGIBLE, "Linear vs cubic interpolation overhead."))
        add(BenchmarkPathDescriptor("audio.occlusion_grid", "Audio Occlusion Cache", "Audio", BenchmarkEligibility.ELIGIBLE, "4-bit spatial occlusion grid memory & recompute."))
        add(BenchmarkPathDescriptor("audio.recompute_interval", "Spatial Refresh Interval", "Audio", BenchmarkEligibility.ELIGIBLE, "Tick cadence for spatial audio updates."))
        add(BenchmarkPathDescriptor("audio.performance_mode", "Adaptive Rate Tier Hold", "Audio", BenchmarkEligibility.ELIGIBLE, "Reduces sample-rate tier thrashing."))

        // --- Eligible: SIMD kernels (TDD-035d) ---
        for (simdPath in SimdPath.entries) {
            add(
                BenchmarkPathDescriptor(
                    id = "simd.${simdPath.wireId}",
                    label = simdPath.displayName,
                    category = "SIMD",
                    eligibility = BenchmarkEligibility.ELIGIBLE,
                    reason = "Native kernel parity & speedup vs scalar Kotlin."
                )
            )
        }

        // --- Eligible: Lighting, Tick, Rendering & Culling (TDD-035c / 034b) ---
        add(BenchmarkPathDescriptor("lighting.mode_threshold", "Lighting Mode & Threshold", "Lighting", BenchmarkEligibility.ELIGIBLE, "Propagation latency & BFS queue pressure."))
        add(BenchmarkPathDescriptor("tick.rate_throttling", "Tick Rate & Throttling", "Simulation", BenchmarkEligibility.ELIGIBLE, "Simulation cadence under bounded queues."))
        add(BenchmarkPathDescriptor("renderer.render_distance", "Render Distance", "Rendering", BenchmarkEligibility.ELIGIBLE, "Chunk draw & mesh volume scales cubically."))
        add(BenchmarkPathDescriptor("renderer.occlusion_culling", "Occlusion Culling", "Culling", BenchmarkEligibility.ELIGIBLE, "Visibility pass overhead vs saved overdraw."))
        add(BenchmarkPathDescriptor("Renderer.parallelChunkMeshing", "Parallel Chunk Meshing", "Rendering", BenchmarkEligibility.ELIGIBLE, "Multi-thread mesh throughput."))
        add(BenchmarkPathDescriptor("World.asyncMeshPrebuild", "Async Mesh Prebuild", "Rendering", BenchmarkEligibility.ELIGIBLE, "Background chunk rebuild contention."))
        add(BenchmarkPathDescriptor("Renderer.enableChunkSubDataUpload", "Chunk Sub-Data Upload", "Rendering", BenchmarkEligibility.ELIGIBLE, "Partial VBO upload vs full reallocation."))
        add(BenchmarkPathDescriptor("Hud.enableUiFrequencyDecoupling", "HUD Frequency Decoupling", "UI", BenchmarkEligibility.ELIGIBLE, "HUD redraw cadence impact."))
        add(BenchmarkPathDescriptor("Boot.enableFastBootPrefetch", "FastBoot Prefetch", "Boot", BenchmarkEligibility.ELIGIBLE, "Class prefetch startup cost."))
        add(BenchmarkPathDescriptor("Ui.enableTextLayoutCache", "Text Layout Cache", "UI", BenchmarkEligibility.ELIGIBLE, "Glyph measurement cache hit rate."))
        add(BenchmarkPathDescriptor("Renderer.useNativeMemoryPooling", "Native Memory Pooling", "Memory", BenchmarkEligibility.ELIGIBLE, "Direct ByteBuffer GC avoidance."))
        // --- Eligible: TDD-036 Expanded Paths (Clouds, Skybox, Distant View, Physics, Save, Codecs, Scripting) ---
        add(BenchmarkPathDescriptor("renderer.clouds", "Cloud Canopy & Blobs", "Rendering", BenchmarkEligibility.ELIGIBLE, "Blob batching, frustum culling, and flat vs fancy prisms."))
        add(BenchmarkPathDescriptor("renderer.skybox", "Skybox Pass", "Rendering", BenchmarkEligibility.ELIGIBLE, "Rotation-only sky shader cost per frame."))
        add(BenchmarkPathDescriptor("renderer.distant_view", "Distant View LOD", "Rendering", BenchmarkEligibility.ELIGIBLE, "Layer 3 far terrain draw and fog cost."))
        add(BenchmarkPathDescriptor("physics.fixed_timestep", "Fixed-Timestep Physics", "Simulation", BenchmarkEligibility.ELIGIBLE, "60Hz substep accumulator cost under lag spikes."))
        add(BenchmarkPathDescriptor("physics.collision_depenetration", "Collision & Depenetration", "Simulation", BenchmarkEligibility.ELIGIBLE, "Axis-separated AABB resolution and clamped push-out."))
        add(BenchmarkPathDescriptor("save.tmcf_roundtrip", "TMCF Region Save I/O", "Storage", BenchmarkEligibility.ELIGIBLE, "Region container encode/decode latency."))
        add(BenchmarkPathDescriptor("codec.karmi_json", "Karmi JSON Codec", "Codecs", BenchmarkEligibility.ELIGIBLE, "Forked JSON encode/decode throughput & allocations."))
        add(BenchmarkPathDescriptor("codec.cborealis", "CBORealis Codec", "Codecs", BenchmarkEligibility.ELIGIBLE, "Forked CBOR encode/decode throughput & allocations."))
        add(BenchmarkPathDescriptor("scripting.luakt", "LuaKT Runtime", "Scripting", BenchmarkEligibility.ELIGIBLE, "Mod script execution & bridge call overhead."))

        // --- Explicitly NOT benchmarkable (TDD-035e §2.1) ---
        add(BenchmarkPathDescriptor("settings.keybinds", "Keybinds", "Controls", BenchmarkEligibility.NOT_BENCHMARKABLE, "User input preference with zero runtime cost."))
        add(BenchmarkPathDescriptor("settings.color_pickers", "Color Pickers", "Appearance", BenchmarkEligibility.NOT_BENCHMARKABLE, "Visual color choice with no frame-time cost."))
        add(BenchmarkPathDescriptor("settings.accessibility_toggles", "Accessibility Toggles", "Accessibility", BenchmarkEligibility.NOT_BENCHMARKABLE, "User accommodation preference."))
        add(BenchmarkPathDescriptor("settings.preference_toggles", "Preference Toggles", "Preferences", BenchmarkEligibility.NOT_BENCHMARKABLE, "UX toggle (e.g. invert Y, auto-jump) with no measurable runtime cost."))
    }

    val ELIGIBLE_PATHS: List<BenchmarkPathDescriptor>
        get() = ALL_PATHS.filter { it.eligibility == BenchmarkEligibility.ELIGIBLE }

    val NON_BENCHMARKABLE_PATHS: List<BenchmarkPathDescriptor>
        get() = ALL_PATHS.filter { it.eligibility == BenchmarkEligibility.NOT_BENCHMARKABLE }

    fun eligibilityFor(pathId: String): BenchmarkEligibility =
        ALL_PATHS.firstOrNull { it.id == pathId }?.eligibility ?: BenchmarkEligibility.NOT_BENCHMARKABLE
}

/**
 * Captured measurement context for benchmark validity, staleness checks, and export (TDD-035e §2.4 & §3).
 * Missing/unknown fields MUST remain `"unavailable"`, never silently faked as valid measurements.
 */
data class BenchmarkMeasurementContext(
    val deviceModel: String? = null,
    val cpuFeatures: String? = null,
    val compiledInFlags: Map<String, Boolean> = emptyMap(),
    val appVersion: String? = null,
    val engineVersion: String? = null,
    val tickRateHz: Int? = null,
    val thermalState: String? = null,
    val capturedAtEpochMs: Long = 0L
) {
    fun displayOrUnavailable(value: String?): String =
        if (value.isNullOrBlank()) UNAVAILABLE else value

    /**
     * Returns true if any staleness-defining field differs from [current] (TDD-035e §2.4).
     */
    fun isStaleComparedTo(current: BenchmarkMeasurementContext): Boolean {
        if (displayOrUnavailable(deviceModel) != displayOrUnavailable(current.deviceModel)) return true
        if (displayOrUnavailable(appVersion) != displayOrUnavailable(current.appVersion)) return true
        if (displayOrUnavailable(engineVersion) != displayOrUnavailable(current.engineVersion)) return true
        if (displayOrUnavailable(cpuFeatures) != displayOrUnavailable(current.cpuFeatures)) return true
        if (displayOrUnavailable(thermalState) != displayOrUnavailable(current.thermalState)) return true
        return false
    }

    /**
     * Plain-text exportable measurement context block (TDD-035e §3).
     * Missing fields are explicitly marked `"unavailable"`.
     */
    fun toExportBlock(isStale: Boolean = false): String = buildString {
        appendLine("=== Tessellate Benchmark Context ===")
        appendLine("status: ${if (isStale) "STALE" else "CURRENT"}")
        appendLine("deviceModel: ${displayOrUnavailable(deviceModel)}")
        appendLine("cpuFeatures: ${displayOrUnavailable(cpuFeatures)}")
        appendLine("appVersion: ${displayOrUnavailable(appVersion)}")
        appendLine("engineVersion: ${displayOrUnavailable(engineVersion)}")
        appendLine("tickRateHz: ${tickRateHz?.toString() ?: UNAVAILABLE}")
        appendLine("thermalState: ${displayOrUnavailable(thermalState)}")
        if (compiledInFlags.isEmpty()) {
            appendLine("compiledIn: $UNAVAILABLE")
        } else {
            val flags = compiledInFlags.entries.sortedBy { it.key }.joinToString(", ") { "${it.key}=${it.value}" }
            appendLine("compiledIn: $flags")
        }
        append("capturedAtEpochMs: $capturedAtEpochMs")
    }

    companion object {
        const val UNAVAILABLE = "unavailable"
    }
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
    val advertisedMaxVoices: Int = 256,
    val scope: BenchmarkScope = BenchmarkScope.EVERYTHING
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
    PERFORMANCE_MODE,
    CLOUD_TIER,
    CLOUD_DISTANCE_CHUNKS,
    RENDER_DISTANCE_CHUNKS,
    DISTANT_VIEW_ENABLED,
    SMOOTH_LIGHTING_PROFILE,
    FIXED_PHYSICS_SUBSTEPS
}

/**
 * A single proposed setting tweak with current-vs-proposed labels and raw diagnostics (TDD-035e §3).
 */
data class ProposedSettingChange(
    val key: BenchmarkSettingKey,
    val label: String,
    val recommendedDisplayValue: String,
    val rawValue: String,
    val reason: String,
    var accepted: Boolean = true,
    val currentDisplayValue: String = "Current"
)

/**
 * Full deterministic benchmark outcome ready for player review (renamed from `AudioBenchmarkProposal`
 * in TDD-035e §2.2 — single settings-agnostic model, no fork).
 */
data class BenchmarkProposal(
    val metrics: AudioBenchmarkMetrics,
    val recommendedProfile: VoicePoolProfile,
    val recommendedResampling: ResamplingQuality,
    val recommendedOcclusionGridSize: Int,
    val recommendedRecomputeIntervalTicks: Int,
    val recommendedPerformanceMode: Boolean,
    val changes: List<ProposedSettingChange>,
    val isConservativeDefault: Boolean = false,
    val scope: BenchmarkScope = BenchmarkScope.EVERYTHING,
    val context: BenchmarkMeasurementContext = BenchmarkMeasurementContext()
) {
    fun isStaleComparedTo(current: BenchmarkMeasurementContext): Boolean =
        context.isStaleComparedTo(current)
}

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

    fun asProposal(
        advertisedMaxVoices: Int = voiceCap,
        scope: BenchmarkScope = BenchmarkScope.EVERYTHING,
        context: BenchmarkMeasurementContext = BenchmarkMeasurementContext()
    ): BenchmarkProposal {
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
        return BenchmarkProposal(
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
                    reason = "Conservative default applied because benchmark was skipped.",
                    currentDisplayValue = "Auto"
                ),
                ProposedSettingChange(
                    key = BenchmarkSettingKey.RESAMPLING_QUALITY,
                    label = "Audio Resampling",
                    recommendedDisplayValue = "Linear (Lightweight)",
                    rawValue = "quality=linear",
                    reason = "Lowest CPU overhead until calibrated.",
                    currentDisplayValue = "Auto"
                ),
                ProposedSettingChange(
                    key = BenchmarkSettingKey.OCCLUSION_GRID_SIZE,
                    label = "Occlusion Cache",
                    recommendedDisplayValue = "16×16 grid",
                    rawValue = "gridSize=16; bytes=128",
                    reason = "Conservative 4-bit memory & recompute footprint.",
                    currentDisplayValue = "Auto"
                )
            ),
            isConservativeDefault = true,
            scope = scope,
            context = context
        )
    }
}

/**
 * Runs repeatable benchmark workloads on a background thread and maps measured metrics
 * deterministically (Appendix A1 / TDD-035e §2) to proposed setting tweaks.
 */
object AudioBenchmarkRunner {

    /**
     * Pure deterministic decision mapping (Appendix A1 / TDD-035e §2.2).
     * Given identical [AudioBenchmarkMetrics], always returns the exact same [BenchmarkProposal].
     */
    fun buildDeterministicProposal(
        metrics: AudioBenchmarkMetrics,
        scope: BenchmarkScope = BenchmarkScope.EVERYTHING,
        context: BenchmarkMeasurementContext = BenchmarkMeasurementContext(),
        currentProfile: VoicePoolProfile? = null,
        currentResampling: ResamplingQuality? = null,
        currentOcclusionGrid: Int? = null,
        currentRecomputeTicks: Int? = null,
        currentPerfMode: Boolean? = null
    ): BenchmarkProposal {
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
                },
                currentDisplayValue = currentProfile?.let { "${it.name.lowercase().replaceFirstChar { c -> c.uppercase() }} (${it.targetVoices} voices)" } ?: "Default"
            ),
            ProposedSettingChange(
                key = BenchmarkSettingKey.RESAMPLING_QUALITY,
                label = "Audio Resampling",
                recommendedDisplayValue = resamplingLabel,
                rawValue = "p95=${formatPct(p95)}; p99=${formatPct(p99)}",
                reason = resamplingReason,
                currentDisplayValue = currentResampling?.name?.lowercase()?.replaceFirstChar { it.uppercase() } ?: "Default"
            ),
            ProposedSettingChange(
                key = BenchmarkSettingKey.OCCLUSION_GRID_SIZE,
                label = "Occlusion Cache",
                recommendedDisplayValue = "${occlusionGrid}×${occlusionGrid} grid",
                rawValue = "gridSize=$occlusionGrid; bytes=${(occlusionGrid * occlusionGrid + 1) / 2}",
                reason = "Balanced 4-bit cache size for your device speed.",
                currentDisplayValue = currentOcclusionGrid?.let { "${it}×${it} grid" } ?: "Default"
            ),
            ProposedSettingChange(
                key = BenchmarkSettingKey.RECOMPUTE_INTERVAL_TICKS,
                label = "Spatial Refresh Rate",
                recommendedDisplayValue = "Every $recomputeTicks ticks",
                rawValue = "intervalTicks=$recomputeTicks; range=5..30",
                reason = "Tickwise spatial update cadence tuned to CPU load.",
                currentDisplayValue = currentRecomputeTicks?.let { "Every $it ticks" } ?: "Default"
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
                },
                currentDisplayValue = currentPerfMode?.let { if (it) "On (Performance Hold)" else "Off (Contiguous Tiers)" } ?: "Default"
            ),
            ProposedSettingChange(
                key = BenchmarkSettingKey.CLOUD_TIER,
                label = "Cloud Quality",
                recommendedDisplayValue = if (recurringUnderruns || p95 > 0.75f) "Flat (2D Quads)" else "Fancy (3D Prisms)",
                rawValue = if (recurringUnderruns || p95 > 0.75f) "tier=flat" else "tier=fancy",
                reason = "Matches cloud prism vs quad fill cost to measured headroom.",
                currentDisplayValue = "Default"
            ),
            ProposedSettingChange(
                key = BenchmarkSettingKey.CLOUD_DISTANCE_CHUNKS,
                label = "Cloud Distance",
                recommendedDisplayValue = if (recurringUnderruns || p95 > 0.70f) "12 chunks" else if (p95 > 0.45f) "16 chunks" else "24 chunks",
                rawValue = "chunks=${if (recurringUnderruns || p95 > 0.70f) 12 else if (p95 > 0.45f) 16 else 24}",
                reason = "Distance-skips distant cloud blobs prior to frustum culling.",
                currentDisplayValue = "Default"
            ),
            ProposedSettingChange(
                key = BenchmarkSettingKey.RENDER_DISTANCE_CHUNKS,
                label = "Render Distance",
                recommendedDisplayValue = if (recurringUnderruns || p95 > 0.75f) "4 chunks" else if (p95 > 0.45f) "6 chunks" else "8 chunks",
                rawValue = "chunks=${if (recurringUnderruns || p95 > 0.75f) 4 else if (p95 > 0.45f) 6 else 8}",
                reason = "Chunk draw volume scales quadratically with radius.",
                currentDisplayValue = "Default"
            ),
            ProposedSettingChange(
                key = BenchmarkSettingKey.DISTANT_VIEW_ENABLED,
                label = "Distant View (LOD)",
                recommendedDisplayValue = if (recurringUnderruns || p95 > 0.80f) "Off" else "On",
                rawValue = "enabled=${!(recurringUnderruns || p95 > 0.80f)}",
                reason = "Keeps Layer 3 horizon active while headroom permits.",
                currentDisplayValue = "Default"
            ),
            ProposedSettingChange(
                key = BenchmarkSettingKey.SMOOTH_LIGHTING_PROFILE,
                label = "Smooth Lighting Profile",
                recommendedDisplayValue = if (recurringUnderruns || p95 > 0.75f) "Basic" else if (p95 > 0.45f) "Medium" else "Agony",
                rawValue = "profile=${if (recurringUnderruns || p95 > 0.75f) "Basic" else if (p95 > 0.45f) "Medium" else "Agony"}",
                reason = "Balances per-vertex light sampling against frame headroom.",
                currentDisplayValue = "Default"
            ),
            ProposedSettingChange(
                key = BenchmarkSettingKey.FIXED_PHYSICS_SUBSTEPS,
                label = "Physics Substep Cap",
                recommendedDisplayValue = if (recurringUnderruns || p95 > 0.75f) "6 substeps" else "12 substeps",
                rawValue = "maxSubsteps=${if (recurringUnderruns || p95 > 0.75f) 6 else 12}",
                reason = "Bounds worst-case catch-up work during lag spikes.",
                currentDisplayValue = "Default"
            )
        )

        return BenchmarkProposal(
            metrics = metrics,
            recommendedProfile = profile,
            recommendedResampling = resampling,
            recommendedOcclusionGridSize = occlusionGrid,
            recommendedRecomputeIntervalTicks = recomputeTicks,
            recommendedPerformanceMode = perfMode,
            changes = changes,
            isConservativeDefault = false,
            scope = scope,
            context = context
        )
    }

    /**
     * Executes a deterministic synthetic workload using an isolated `:core` mixer pipeline
     * so live game audio is never disturbed. Emits stage progress and respects [isCancelled].
     */
    fun runWorkload(
        workload: BenchmarkWorkload = BenchmarkWorkload(),
        context: BenchmarkMeasurementContext = BenchmarkMeasurementContext(),
        isCancelled: () -> Boolean = { false },
        onStageProgress: ((stageIndex: Int, stageCount: Int, stageLabel: String) -> Unit)? = null
    ): BenchmarkProposal {
        val clip = WavSoundDecoder.generateSine(frequencyHz = 440.0, durationSeconds = 0.25, sampleRate = workload.sampleRateHz)
        val periodNs = workload.callbackPeriodNs.coerceAtLeast(1L)
        val stageCount = workload.voiceStages.size.coerceAtLeast(1)
        val blockTimings = ArrayList<Long>(workload.blocksPerStage * stageCount)

        var maxStableVoices = workload.voiceStages.firstOrNull() ?: 64
        var underruns = 0
        var totalElapsedNs = 0L

        for ((idx, stageVoices) in workload.voiceStages.withIndex()) {
            if (isCancelled()) {
                throw BenchmarkCancelledException("Benchmark cancelled before stage ${idx + 1}/$stageCount.")
            }
            onStageProgress?.invoke(idx + 1, stageCount, "Stage ${idx + 1}/$stageCount · $stageVoices voices")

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
                if (isCancelled()) {
                    throw BenchmarkCancelledException("Benchmark cancelled during stage ${idx + 1}/$stageCount.")
                }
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
        return buildDeterministicProposal(metrics = metrics, scope = workload.scope, context = context)
    }

    /**
     * Applies only the accepted [ProposedSettingChange] entries to [audioManager].
     */
    fun applyAcceptedChanges(audioManager: AudioManager, proposal: BenchmarkProposal) {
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
                BenchmarkSettingKey.CLOUD_TIER,
                BenchmarkSettingKey.CLOUD_DISTANCE_CHUNKS,
                BenchmarkSettingKey.RENDER_DISTANCE_CHUNKS,
                BenchmarkSettingKey.DISTANT_VIEW_ENABLED,
                BenchmarkSettingKey.SMOOTH_LIGHTING_PROFILE,
                BenchmarkSettingKey.FIXED_PHYSICS_SUBSTEPS -> {
                    // Applied by the engine/settings layer outside AudioManager
                }
            }
        }
    }

    private fun formatPct(ratio: Float): String = "${"%.1f".format(ratio * 100.0f)}%"
}

/**
 * Internal cancellation signal caught inside [AudioBenchmarkController.proceedWithConsent]
 * and mapped to terminal outcome [BenchmarkCode.CANCELLED] in UI state (TDD-035e §2.3).
 */
class BenchmarkCancelledException(message: String = "Benchmark cancelled.") : RuntimeException(message)

/**
 * Staleness descriptor returned by `benchmark.getStaleness()` (TDD-035.3 §6).
 */
data class BenchmarkStaleness(
    val isStale: Boolean,
    val hasResult: Boolean,
    val reason: String? = null
)

/**
 * Unified benchmark state machine enforcing consent, background execution, gameplay pause,
 * stage progress, cancellation, `try/catch/finally` failure recovery, and prohibition of
 * in-world recalibration (TDD-033.5 Part D2 + TDD-035e §2 & §3).
 */
class AudioBenchmarkController(
    private val audioManager: AudioManager,
    private val workloadRunner: (BenchmarkWorkload) -> BenchmarkProposal = DEFAULT_RUNNER,
    private val onPauseGameplayChanged: (Boolean) -> Unit = {},
    private val onFirstLaunchOfferPersisted: () -> Unit = {},
    initialFirstLaunchOffered: Boolean = false,
    private val contextProvider: () -> BenchmarkMeasurementContext = {
        BenchmarkMeasurementContext(capturedAtEpochMs = System.currentTimeMillis())
    }
) {
    sealed class UiState {
        data object Idle : UiState()
        data class AwaitingConsent(
            val isManualRecalibration: Boolean,
            val scope: BenchmarkScope = BenchmarkScope.EVERYTHING
        ) : UiState()
        data class Running(
            val scope: BenchmarkScope = BenchmarkScope.EVERYTHING,
            val stageIndex: Int = 0,
            val stageCount: Int = 1,
            val stageLabel: String = "Preparing benchmark..."
        ) : UiState()
        data class ReviewingResults(
            val proposal: BenchmarkProposal,
            val showRawNumbers: Boolean = false,
            val isStale: Boolean = false
        ) : UiState()
        data class Failed(
            val code: BenchmarkCode,
            val message: String,
            val scope: BenchmarkScope = BenchmarkScope.EVERYTHING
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
    var lastScope: BenchmarkScope = BenchmarkScope.EVERYTHING
        private set

    @Volatile
    var lastCompletedProposal: BenchmarkProposal? = null
        private set

    @Volatile
    var onStateChanged: ((UiState) -> Unit)? = null

    private val running = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)

    /**
     * Auto-offers the benchmark ONCE after the main menu loads.
     * Never prompts again automatically after declining or proceeding.
     */
    fun maybeOfferFirstLaunch(inWorld: Boolean): Boolean {
        if (inWorld || firstLaunchOfferShown || uiState != UiState.Idle) return false
        firstLaunchOfferShown = true
        onFirstLaunchOfferPersisted()
        lastScope = BenchmarkScope.EVERYTHING
        setState(UiState.AwaitingConsent(isManualRecalibration = false, scope = BenchmarkScope.EVERYTHING))
        return true
    }

    /**
     * Requests manual recalibration (from Miscellaneous for [BenchmarkScope.EVERYTHING]
     * or Audio tab for [BenchmarkScope.AUDIO_ONLY]).
     *
     * Rules:
     * - **Prohibited inside an active world** (throws [IllegalStateException] consistently).
     * - **Requires fresh consent every run** (always transitions to [UiState.AwaitingConsent]).
     */
    fun requestRecalibration(inWorld: Boolean, scope: BenchmarkScope = BenchmarkScope.EVERYTHING) {
        if (inWorld) {
            throw IllegalStateException(
                "Benchmark recalibration is prohibited while inside an active world."
            )
        }
        lastScope = scope
        setState(UiState.AwaitingConsent(isManualRecalibration = true, scope = scope))
    }

    /**
     * Handles `[ NO THANKS ]`: applies locked conservative defaults (Appendix A1) and closes prompt.
     */
    fun declineConsent(): BenchmarkProposal {
        val ctx = contextProvider()
        ConservativeAudioDefaults.applyTo(audioManager)
        onPauseGameplayChanged(false)
        setState(UiState.Idle)
        return ConservativeAudioDefaults.asProposal(
            advertisedMaxVoices = audioManager.getCapabilities().maxVoices,
            scope = lastScope,
            context = ctx
        )
    }

    /**
     * Signals cancellation for an in-flight benchmark run.
     * The background worker transitions cleanly to [UiState.Failed] with [BenchmarkCode.CANCELLED]
     * and never applies incomplete proposals.
     */
    fun cancelRunning() {
        if (running.get()) {
            cancelRequested.set(true)
        }
    }

    /**
     * Cold-path cancellation returning [ApiResult] (TDD-035.3 §6).
     */
    fun cancelRunningResult(): ApiResult {
        if (!running.get()) {
            return ApiResult.of(BenchmarkCode.UNAVAILABLE, "No benchmark run is currently active.")
        }
        cancelRequested.set(true)
        return ApiResult.OK
    }

    /**
     * Returns the most recent completed benchmark proposal (TDD-035.3 §6).
     */
    fun getLastResult(): QueryResult<BenchmarkProposal> {
        val proposal = lastCompletedProposal
            ?: return QueryResult.err(BenchmarkCode.UNAVAILABLE, "No benchmark result has been recorded yet.")
        return QueryResult.ok(proposal)
    }

    /**
     * Returns whether the last recorded benchmark result is stale relative to current device/app context.
     */
    fun getStaleness(): QueryResult<BenchmarkStaleness> {
        val proposal = lastCompletedProposal
            ?: return QueryResult.ok(
                BenchmarkStaleness(
                    isStale = true,
                    hasResult = false,
                    reason = "No benchmark result recorded yet."
                )
            )
        val nowContext = contextProvider()
        val stale = proposal.isStaleComparedTo(nowContext)
        val reason = if (!stale) {
            null
        } else when {
            proposal.context.deviceModel != nowContext.deviceModel -> "Device model changed."
            proposal.context.appVersion != nowContext.appVersion -> "App version changed."
            proposal.context.cpuFeatures != nowContext.cpuFeatures -> "CPU/SIMD features changed."
            else -> "Benchmark result is older than the staleness threshold."
        }
        return QueryResult.ok(BenchmarkStaleness(isStale = stale, hasResult = true, reason = reason))
    }

    /**
     * Transitions from [UiState.Failed] back to [UiState.AwaitingConsent] for a fresh retry.
     */
    fun retryAfterFailure() {
        val cur = uiState
        if (cur is UiState.Failed) {
            lastScope = cur.scope
            setState(UiState.AwaitingConsent(isManualRecalibration = true, scope = cur.scope))
        }
    }

    /**
     * Handles `[ PROCEED. ]`: pauses gameplay and executes the deterministic benchmark
     * strictly on a background thread (`Tessellate-Benchmark`).
     *
     * Returns start operation result ([ApiResult.OK], [BenchmarkCode.ALREADY_RUNNING],
     * [BenchmarkCode.CONSENT_REQUIRED], or [BenchmarkCode.NO_PATHS]). Terminal run outcomes
     * ([BenchmarkCode.FAILED], [BenchmarkCode.CANCELLED]) are reported via [uiState], never
     * returned here (TDD-035a §2.3 / TDD-035e §2.3).
     */
    fun proceedWithConsent(
        workload: BenchmarkWorkload = BenchmarkWorkload(
            advertisedMaxVoices = audioManager.getCapabilities().maxVoices.coerceAtLeast(64),
            scope = lastScope
        ),
        runOnBackgroundThread: Boolean = true,
        onComplete: ((BenchmarkProposal) -> Unit)? = null
    ): ApiResult {
        if (running.get()) {
            return ApiResult.of(BenchmarkCode.ALREADY_RUNNING, "A benchmark run is already in progress.")
        }
        val consentState = uiState as? UiState.AwaitingConsent
            ?: return ApiResult.of(
                BenchmarkCode.CONSENT_REQUIRED,
                "Consent prompt must be accepted before running benchmark."
            )
        if (workload.voiceStages.isEmpty()) {
            return ApiResult.of(BenchmarkCode.NO_PATHS, "Benchmark workload has no stages to run.")
        }
        if (!running.compareAndSet(false, true)) {
            return ApiResult.of(BenchmarkCode.ALREADY_RUNNING, "A benchmark run is already in progress.")
        }

        val activeScope = consentState.scope
        val effectiveWorkload = workload.copy(scope = activeScope)
        val stageCount = effectiveWorkload.voiceStages.size.coerceAtLeast(1)
        cancelRequested.set(false)
        onPauseGameplayChanged(true)
        setState(
            UiState.Running(
                scope = activeScope,
                stageIndex = 1,
                stageCount = stageCount,
                stageLabel = "Stage 1/$stageCount · ${effectiveWorkload.voiceStages.first()} voices"
            )
        )

        val task = Runnable {
            try {
                lastRunThreadName = Thread.currentThread().name
                val startContext = contextProvider()
                val rawProposal = if (workloadRunner === DEFAULT_RUNNER) {
                    AudioBenchmarkRunner.runWorkload(
                        workload = effectiveWorkload,
                        context = startContext,
                        isCancelled = { cancelRequested.get() },
                        onStageProgress = { idx, total, label ->
                            setState(UiState.Running(activeScope, idx, total, label))
                        }
                    )
                } else {
                    if (cancelRequested.get()) {
                        throw BenchmarkCancelledException()
                    }
                    workloadRunner(effectiveWorkload)
                }

                if (cancelRequested.get()) {
                    throw BenchmarkCancelledException()
                }

                val enrichedProposal = rawProposal.copy(
                    scope = activeScope,
                    context = if (rawProposal.context.deviceModel == null &&
                        rawProposal.context.appVersion == null &&
                        rawProposal.context.cpuFeatures == null
                    ) {
                        startContext
                    } else {
                        rawProposal.context
                    }
                )
                val nowContext = contextProvider()
                val stale = enrichedProposal.isStaleComparedTo(nowContext)
                lastCompletedProposal = enrichedProposal
                setState(
                    UiState.ReviewingResults(
                        proposal = enrichedProposal,
                        showRawNumbers = false,
                        isStale = stale
                    )
                )
                onComplete?.invoke(enrichedProposal)
            } catch (cancelled: BenchmarkCancelledException) {
                setState(
                    UiState.Failed(
                        code = BenchmarkCode.CANCELLED,
                        message = cancelled.message ?: "Benchmark cancelled. No settings were changed.",
                        scope = activeScope
                    )
                )
            } catch (t: Throwable) {
                if (cancelRequested.get()) {
                    setState(
                        UiState.Failed(
                            code = BenchmarkCode.CANCELLED,
                            message = "Benchmark cancelled. No settings were changed.",
                            scope = activeScope
                        )
                    )
                } else {
                    setState(
                        UiState.Failed(
                            code = BenchmarkCode.FAILED,
                            message = t.message ?: "Benchmark failed unexpectedly. No settings were changed.",
                            scope = activeScope
                        )
                    )
                }
            } finally {
                cancelRequested.set(false)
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
        return ApiResult.OK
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

    companion object {
        val DEFAULT_RUNNER: (BenchmarkWorkload) -> BenchmarkProposal = {
            AudioBenchmarkRunner.runWorkload(it)
        }
    }
}

