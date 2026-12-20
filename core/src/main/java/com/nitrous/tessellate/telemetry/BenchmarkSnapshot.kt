package com.nitrous.tessellate.telemetry

enum class RenderLoopState(val displayLabel: String) {
    NOT_STARTED("NOT STARTED"),
    ACTIVE("ACTIVE"),
    STALLED("STALLED")
}

/**
 * Read-only UI presentation snapshot produced by Refresh Chronos.
 * Never claims draw calls equal presented frames. When the platform cannot verify true
 * display presentation, [presentationConfirmed] is `false` and [statusLabel] is
 * explicitly `"presentation inferred"`.
 */
data class UiPresentationSnapshot(
    val p50FrameTimeMs: Double,
    val p95FrameTimeMs: Double,
    val refreshRateHz: Float,
    val lastPresentedMsAgo: Long,
    val presentationConfirmed: Boolean,
    val statusLabel: String,
    val renderLoopState: RenderLoopState,
    val sampleCount: Int
) {
    companion object {
        const val STATUS_CONFIRMED = "presentation confirmed"
        const val STATUS_INFERRED = "presentation inferred"
    }
}

/**
 * Read-only snapshot interface exposed by 034a for 034b benchmarks.
 * Contains no benchmark execution logic.
 */
data class BenchmarkTelemetrySnapshot(
    val startupStages: List<StageRecord>,
    val cborCacheOutcome: CborCacheOutcome,
    val memory: MemoryTelemetrySnapshot,
    val uiPresentation: UiPresentationSnapshot,
    val gameFps: Int?,
    val drawCallCount: Int?,
    val chunkCount: Int?,
    val meshCount: Int?
)

fun interface BenchmarkTelemetryProvider {
    fun captureBenchmarkSnapshot(): BenchmarkTelemetrySnapshot
}
