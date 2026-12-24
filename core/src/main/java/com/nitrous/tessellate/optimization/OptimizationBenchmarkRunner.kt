package com.nitrous.tessellate.optimization

import com.nitrous.tessellate.telemetry.BenchmarkTelemetrySnapshot

enum class OptimizationVerdict {
    PENDING_BENCHMARK,
    ACCEPTED,
    REJECTED
}

/**
 * Reproducible workload contract tied to TDD-034a telemetry snapshots (TDD-034b Section 3).
 */
data class BenchmarkWorkloadSpec(
    val seed: Long = 1337L,
    val startX: Double = 0.0,
    val startY: Double = 72.0,
    val startZ: Double = 0.0,
    val cameraPathSteps: Int = 120,
    val entityCount: Int = 24
)

data class OptimizationEvaluationRecord(
    val id: String,
    val title: String,
    val verdict: OptimizationVerdict,
    val metricSummary: String,
    val rationale: String
)

/**
 * Evaluates TDD-034b partial-gap investigations and records benchmark results cleanly.
 * Enforces up-front decision rule: no optimization enabled without measurable win.
 */
object OptimizationBenchmarkEvaluator {

    /**
     * TDD-034b Section 2.2 decision rule for **Global state sorting across passes**:
     * Rejects unless cross-pass sorting yields a measurable reduction with zero shader/ordering breaks.
     */
    fun evaluateGlobalStateSorting(
        baselineFrameTimeMs: Double,
        sortedFrameTimeMs: Double,
        shaderOrOrderBreaks: Int,
        minMeasurableImprovementPct: Double = 2.0
    ): OptimizationEvaluationRecord {
        if (shaderOrOrderBreaks > 0) {
            return OptimizationEvaluationRecord(
                id = "2.2_global_state_sorting",
                title = "Global state sorting across passes",
                verdict = OptimizationVerdict.REJECTED,
                metricSummary = "breaks=$shaderOrOrderBreaks, baseline=${baselineFrameTimeMs}ms, sorted=${sortedFrameTimeMs}ms",
                rationale = "Rejected: cross-pass sorting breaks shader/depth/alpha ordering contracts across chunk, entity, and UI passes."
            )
        }
        val improvementPct = if (baselineFrameTimeMs > 0.0) {
            ((baselineFrameTimeMs - sortedFrameTimeMs) / baselineFrameTimeMs) * 100.0
        } else {
            0.0
        }
        return if (improvementPct >= minMeasurableImprovementPct) {
            OptimizationEvaluationRecord(
                id = "2.2_global_state_sorting",
                title = "Global state sorting across passes",
                verdict = OptimizationVerdict.ACCEPTED,
                metricSummary = "improvement=${"%.2f".format(improvementPct)}% (${baselineFrameTimeMs}ms -> ${sortedFrameTimeMs}ms)",
                rationale = "Accepted: measurable reduction achieved with zero ordering breaks."
            )
        } else {
            OptimizationEvaluationRecord(
                id = "2.2_global_state_sorting",
                title = "Global state sorting across passes",
                verdict = OptimizationVerdict.REJECTED,
                metricSummary = "improvement=${"%.2f".format(improvementPct)}% (< ${minMeasurableImprovementPct}% threshold)",
                rationale = "Rejected: no measurable win over existing per-pass batching (chunks, entities, UI)."
            )
        }
    }

    /**
     * Formats a concise TDD-034b benchmark report tied directly to a TDD-034a [BenchmarkTelemetrySnapshot].
     */
    fun summarizeBaselineSnapshot(
        workload: BenchmarkWorkloadSpec,
        snapshot: BenchmarkTelemetrySnapshot
    ): String {
        return buildString {
            append("=== TDD-034b Benchmark Baseline ===\n")
            append("Workload: seed=").append(workload.seed)
                .append(" pos=(").append(workload.startX).append(',').append(workload.startY).append(',').append(workload.startZ).append(')')
                .append(" steps=").append(workload.cameraPathSteps)
                .append(" entities=").append(workload.entityCount).append('\n')
            append("Memory: ").append(snapshot.memory.formatSummaryLine()).append('\n')
            append("Refresh Chronos: p50=").append(snapshot.uiPresentation.p50FrameTimeMs)
                .append("ms p95=").append(snapshot.uiPresentation.p95FrameTimeMs)
                .append("ms (").append(snapshot.uiPresentation.statusLabel).append(")\n")
            append("Game FPS: ").append(snapshot.gameFps?.toString() ?: "N/A")
                .append(" | Chunks: ").append(snapshot.chunkCount?.toString() ?: "N/A")
                .append(" | Meshes: ").append(snapshot.meshCount?.toString() ?: "N/A").append('\n')
        }
    }

    /**
     * Everything-benchmark path inventory (TDD-035d §3.5 / TDD-035e §2.6).
     * Delegates to [com.nitrous.tessellate.audio.BenchmarkPathCatalog] so all benchmark flows share one catalog.
     */
    fun listEverythingBenchmarkPaths(): List<String> =
        com.nitrous.tessellate.audio.BenchmarkPathCatalog.ELIGIBLE_PATHS.map { it.id }

    fun evaluateSimdPath(
        path: com.nitrous.tessellate.simd.SimdPath,
        scalarMicros: Double,
        nativeMicros: Double,
        parityOk: Boolean,
        minImprovementPct: Double = 2.0
    ): OptimizationEvaluationRecord {
        if (!parityOk) {
            return OptimizationEvaluationRecord(
                id = "simd.${path.wireId}",
                title = path.displayName,
                verdict = OptimizationVerdict.REJECTED,
                metricSummary = "parity=FAIL",
                rationale = "Rejected: native SIMD output diverged from scalar Kotlin reference."
            )
        }
        val improvementPct = if (scalarMicros > 0.0) {
            ((scalarMicros - nativeMicros) / scalarMicros) * 100.0
        } else {
            0.0
        }
        return if (improvementPct >= minImprovementPct) {
            OptimizationEvaluationRecord(
                id = "simd.${path.wireId}",
                title = path.displayName,
                verdict = OptimizationVerdict.ACCEPTED,
                metricSummary = "improvement=${"%.2f".format(improvementPct)}% (${scalarMicros}us -> ${nativeMicros}us)",
                rationale = "Accepted: native NEON kernel matched scalar parity and beat threshold."
            )
        } else {
            OptimizationEvaluationRecord(
                id = "simd.${path.wireId}",
                title = path.displayName,
                verdict = OptimizationVerdict.REJECTED,
                metricSummary = "improvement=${"%.2f".format(improvementPct)}% (< ${minImprovementPct}% threshold)",
                rationale = "Rejected: scalar Kotlin reference is equal or faster on this hardware."
            )
        }
    }
}
