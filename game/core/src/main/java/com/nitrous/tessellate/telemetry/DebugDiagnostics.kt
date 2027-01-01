package com.nitrous.tessellate.telemetry

import com.nitrous.tessellate.audio.AttenuationModel
import com.nitrous.tessellate.world.ActiveLightPath
import com.nitrous.tessellate.world.LightingMode

/**
 * Immutable owned-state snapshot diagnostics for the Debug tab & mod queries (TDD-035.5b §4).
 *
 * Every counter is maintained by its owning subsystem at mutation points — callers never
 * traverse live collections to build these snapshots.
 */
data class LightingDiagnosticsSnapshot(
    /** Pending Lazyprop voxel light propagation nodes in queue (F3: `L`). Healthy: near 0 when idle. */
    val queueSize: Int,
    val processedNodes: Long,
    val lastTickMicros: Long,
    val maxBudgetMicros: Long,
    /** Active light propagation path (F3: `EAGER` or `LAZYPROP`). Switches after 3 consecutive ticks > 1.5 ms. */
    val activePath: ActiveLightPath,
    val mode: LightingMode,
    val fallbackThresholdMicros: Long,
    val fallbackTransitions: Long
)

data class MesherDiagnosticsSnapshot(
    val workerThreads: Int,
    /** Dirty chunk mesh jobs waiting to start (first value in F3 `M:queued/inFlight`). */
    val queuedCount: Int,
    /** Total in-flight mesh jobs across workers + completed queue (second value in F3 `M:queued/inFlight`). */
    val inFlightCount: Int,
    val inFlightBudget: Int,
    val completedPendingCount: Int,
    val isBackpressured: Boolean,
    val jobsSubmitted: Long,
    val jobsStarted: Long,
    val jobsCompleted: Long,
    val jobsCancelled: Long
)

data class NativePoolDiagnosticsSnapshot(
    val isEnabled: Boolean,
    val isInitialized: Boolean,
    val capacity: Int,
    val bufferBytes: Int,
    val availableCount: Int,
    val inFlightCount: Int,
    val borrowCount: Long,
    val reclaimedCount: Long,
    val fallbackCount: Long,
    val exhaustedWarnings: Long,
    val trackedDirectBytes: Long,
    val peakAllocatedCount: Int = 0,
    val uploadCount: Long = 0L,
    val lastUploadLatencyNs: Long = 0L,
    val totalUploadLatencyNs: Long = 0L
) {
    /** Mean GPU upload staging/submission duration in nanoseconds (0 when no uploads recorded). */
    val averageUploadLatencyNs: Long
        get() = if (uploadCount > 0L) totalUploadLatencyNs / uploadCount else 0L
}

data class WorldChunkAndEntitySnapshot(
    /** Total loaded 16x16x16 chunk cubes in memory across all vertical layers (F3: `Ch`), including empty air chunks. */
    val loadedChunkCount: Int,
    val lastChunkGenMicros: Long,
    val totalChunksGenerated: Long,
    /** Active non-removed entities in loaded chunks (F3: `E`). */
    val activeEntityCount: Int,
    val lastEntityTickMicros: Long,
    val lastTickedEntities: Int
)

data class SimulationDiagnosticsSnapshot(
    val currentTps: Int,
    val targetTps: Int,
    val minTps: Int,
    val isThrottled: Boolean,
    val totalSimulationTicks: Long,
    val catchUpLimit: Int,
    val overBudgetThresholdMicros: Long
)

data class AudioDiagnosticsSnapshot(
    val activeVoiceCount: Int,
    val voiceBudget: Int,
    val hardwareMaxVoices: Int,
    val atcEnabled: Boolean,
    val atcCulledCount: Int,
    val atcProtectedCount: Int,
    val spatialCacheEntries: Int,
    val spatialTickRecomputes: Long,
    val spatialCacheDirty: Boolean,
    val attenuationModel: AttenuationModel,
    val referenceDistance: Float,
    val rolloffFactor: Float
)

data class UiFrequencyDiagnosticsSnapshot(
    val uiTargetHz: Int,
    val guiTargetHz: Int,
    val uiDraws: Long,
    val guiDraws: Long,
    val uiSkips: Long,
    val guiSkips: Long,
    val totalRebuilds: Long,
    val totalCacheHits: Long,
    val guiRebuildPending: Boolean
)

data class GraphicsDeviceSnapshot(
    val rendererName: String,
    val vendorName: String,
    val glVersion: String,
    val maxTextureSize: Int
)

data class WatchdogDiagnosticsSnapshot(
    val status: String,
    val lastHeartbeatMs: Long,
    val stallWarnings: Long
)

data class FastBootDiagnosticsSnapshot(
    val enabled: Boolean,
    val prefetchedClasses: Int,
    val cacheHits: Long,
    val totalElapsedMs: Long
)

data class DebugDiagnosticsSnapshot(
    val lighting: LightingDiagnosticsSnapshot,
    val mesher: MesherDiagnosticsSnapshot,
    val nativePool: NativePoolDiagnosticsSnapshot,
    val world: WorldChunkAndEntitySnapshot,
    val simulation: SimulationDiagnosticsSnapshot,
    val audio: AudioDiagnosticsSnapshot,
    val uiFrequency: UiFrequencyDiagnosticsSnapshot,
    val graphicsDevice: GraphicsDeviceSnapshot,
    val watchdog: WatchdogDiagnosticsSnapshot,
    val fastBoot: FastBootDiagnosticsSnapshot
)
