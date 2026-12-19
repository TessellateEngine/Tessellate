package com.nitrous.tessellate.audio

import com.nitrous.tessellate.math.Vec3
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Events published from game ticks / world / entity / listener subsystems into [AudioEventPipeline].
 */
sealed class AudioStateEvent {
    data class ListenerMoved(
        val position: Vec3,
        val forward: Vec3,
        val right: Vec3? = null,
        val up: Vec3 = Vec3(0.0, 1.0, 0.0)
    ) : AudioStateEvent()

    data class EntityMoved(
        val handleId: Long,
        val position: Vec3
    ) : AudioStateEvent()

    data class BlockChanged(
        val wx: Int,
        val wy: Int,
        val wz: Int
    ) : AudioStateEvent()

    data class ChunkChanged(
        val chunkX: Int,
        val chunkZ: Int
    ) : AudioStateEvent()

    data object WorldGeometryChanged : AudioStateEvent()

    data class OneShotFieldUpdated(
        val handleId: Long,
        val position: Vec3? = null,
        val updatePosition: Boolean = false,
        val volume: Float? = null,
        val pitch: Float? = null
    ) : AudioStateEvent()

    data class LoopUpdated(
        val handleId: Long,
        val position: Vec3? = null,
        val updatePosition: Boolean = false,
        val volume: Float? = null,
        val pitch: Float? = null
    ) : AudioStateEvent()
}

/**
 * Tracks finite event-triggered one-shot voices separately from persistent looping voices.
 * Supports tick-updates for sufficiently long one-shots and explicit field overrides.
 */
data class OneShotEntry(
    val handleId: Long,
    val soundId: String,
    val durationSeconds: Double,
    @Volatile var position: Vec3?,
    @Volatile var volume: Float,
    @Volatile var pitch: Float,
    @Volatile var tickUpdateCount: Long = 0L,
    @Volatile var fieldOverrideApplied: Boolean = false
) {
    fun isEligibleForTickUpdate(minDurationSeconds: Double): Boolean =
        durationSeconds >= minDurationSeconds
}

/**
 * Tracks persistent looping/dynamic voices that follow entities or world positions while active.
 */
data class LoopingEntry(
    val handleId: Long,
    val soundId: String,
    @Volatile var position: Vec3?,
    @Volatile var volume: Float,
    @Volatile var pitch: Float,
    @Volatile var updateCount: Long = 0L
)

/**
 * Snapshot of [AudioEventPipeline] telemetry for verification and diagnostics.
 */
data class AudioPipelineSnapshot(
    val pendingEventCount: Int,
    val dispatchedBatchCount: Long,
    val dispatchedEventCount: Long,
    val emptyTickSkippedCount: Long,
    val tickwiseRecomputeCount: Long,
    val recomputeIntervalTicks: Int,
    val minIntervalTicks: Int,
    val maxIntervalTicks: Int,
    val trackedOneShotCount: Int,
    val trackedLoopCount: Int
)

/**
 * Event-driven audio state publication pipeline (TDD-033.5 Part D1).
 *
 * Flow:
 * `Game/Entity/Listener/Chunk/Block Events`
 *  -> `Per-tick invalidation / publication` (automatic batching on lag; zero work on empty ticks)
 *  -> `AudioDispatcher`
 *  -> `Cached Spatial State` (tickwise recompute, default 10 ticks, configurable 5–30)
 *  -> `AudioMixer`
 *  -> `Prepared PCM Blocks` -> `OboeCallback`
 */
class AudioEventPipeline(
    private val spatialAudioSystem: SpatialAudioSystem,
    private val atcSystem: AtcSystem,
    private val voiceManager: VoiceManager,
    private val dispatchExecutor: ((() -> Unit) -> Unit)? = null,
    initialRecomputeIntervalTicks: Int = DEFAULT_RECOMPUTE_INTERVAL_TICKS,
    initialMinIntervalTicks: Int = MIN_RECOMPUTE_INTERVAL_TICKS,
    initialMaxIntervalTicks: Int = MAX_RECOMPUTE_INTERVAL_TICKS,
    @Volatile var longOneShotMinDurationSeconds: Double = DEFAULT_LONG_ONESHOT_MIN_DURATION_SEC
) {
    private val inboxLock = Any()
    private val pendingEvents = ArrayList<AudioStateEvent>(32)

    // Separate tracking for one-shot vs looping sounds (D1 locked contract)
    private val oneShots = ConcurrentHashMap<Long, OneShotEntry>()
    private val loops = ConcurrentHashMap<Long, LoopingEntry>()

    @Volatile
    var minIntervalTicks: Int = initialMinIntervalTicks.coerceIn(MIN_RECOMPUTE_INTERVAL_TICKS, MAX_RECOMPUTE_INTERVAL_TICKS)
        private set

    @Volatile
    var maxIntervalTicks: Int = initialMaxIntervalTicks.coerceIn(minIntervalTicks, MAX_RECOMPUTE_INTERVAL_TICKS)
        private set

    @Volatile
    var recomputeIntervalTicks: Int = initialRecomputeIntervalTicks.coerceIn(minIntervalTicks, maxIntervalTicks)
        private set

    @Volatile
    private var ticksSinceSpatialRecompute: Int = 0

    @Volatile
    var listenerMoveInvalidationPending: Boolean = false
        private set

    private val dispatchedBatchCount = AtomicLong(0L)
    private val dispatchedEventCount = AtomicLong(0L)
    private val emptyTickSkippedCount = AtomicLong(0L)
    private val tickwiseRecomputeCount = AtomicLong(0L)

    init {
        syncOcclusionInterval()
    }

    /**
     * Dynamically adjusts allowed `[minTicks, maxTicks]` timer bounds and clamps the active interval.
     */
    fun setIntervalBounds(minTicks: Int, maxTicks: Int) {
        val safeMin = minTicks.coerceIn(MIN_RECOMPUTE_INTERVAL_TICKS, MAX_RECOMPUTE_INTERVAL_TICKS)
        val safeMax = maxTicks.coerceIn(safeMin, MAX_RECOMPUTE_INTERVAL_TICKS)
        minIntervalTicks = safeMin
        maxIntervalTicks = safeMax
        recomputeIntervalTicks = recomputeIntervalTicks.coerceIn(safeMin, safeMax)
        syncOcclusionInterval()
    }

    /**
     * Sets the listener-move tickwise recompute interval (default 10, configurable within `[minIntervalTicks, maxIntervalTicks]`).
     */
    fun setRecomputeIntervalTicks(ticks: Int): Int {
        val clamped = ticks.coerceIn(minIntervalTicks, maxIntervalTicks)
        recomputeIntervalTicks = clamped
        syncOcclusionInterval()
        return clamped
    }

    private fun syncOcclusionInterval() {
        val cur = spatialAudioSystem.occlusionSystem.config
        if (cur.recomputeIntervalTicks != recomputeIntervalTicks) {
            spatialAudioSystem.occlusionSystem.updateConfig(
                cur.copy(recomputeIntervalTicks = recomputeIntervalTicks)
            )
        }
    }

    // =========================================================================
    // Separate One-Shot vs Looping Management
    // =========================================================================

    fun registerOneShot(
        handleId: Long,
        soundId: String,
        durationSeconds: Double,
        position: Vec3?,
        volume: Float,
        pitch: Float
    ) {
        oneShots[handleId] = OneShotEntry(
            handleId = handleId,
            soundId = soundId,
            durationSeconds = durationSeconds.coerceAtLeast(0.0),
            position = position?.copyVector(),
            volume = volume.coerceIn(0.0f, 1.0f),
            pitch = pitch.coerceIn(0.5f, 2.0f)
        )
    }

    fun registerLoop(
        handleId: Long,
        soundId: String,
        position: Vec3?,
        volume: Float,
        pitch: Float
    ) {
        loops[handleId] = LoopingEntry(
            handleId = handleId,
            soundId = soundId,
            position = position?.copyVector(),
            volume = volume.coerceIn(0.0f, 1.0f),
            pitch = pitch.coerceIn(0.5f, 2.0f)
        )
    }

    fun unregisterVoice(handleId: Long) {
        oneShots.remove(handleId)
        loops.remove(handleId)
    }

    fun getOneShot(handleId: Long): OneShotEntry? = oneShots[handleId]

    fun getLoop(handleId: Long): LoopingEntry? = loops[handleId]

    fun getTrackedOneShotCount(): Int = oneShots.size

    fun getTrackedLoopCount(): Int = loops.size

    fun clearAllTracked() {
        oneShots.clear()
        loops.clear()
        synchronized(inboxLock) {
            pendingEvents.clear()
        }
        listenerMoveInvalidationPending = false
        ticksSinceSpatialRecompute = 0
    }

    // =========================================================================
    // Event Publication (Per-Tick, Automatic Batching on Lag, No Artificial Delay)
    // =========================================================================

    fun publish(event: AudioStateEvent) {
        synchronized(inboxLock) {
            pendingEvents.add(event)
        }
    }

    /**
     * Executes one game tick:
     * - If NO events arrived since last tick, **nothing is dispatched** (no empty batches).
     * - If multiple events queued (e.g., during lag), they are automatically coalesced and
     *   dispatched together in **one** batch on [dispatchExecutor].
     * - Advances the tickwise spatial recompute cadence (`5..30` ticks, default `10`).
     *
     * Returns `true` if either an event batch was dispatched or a tickwise spatial recompute ran.
     */
    fun onGameTick(): Boolean {
        val batch: List<AudioStateEvent>
        synchronized(inboxLock) {
            if (pendingEvents.isEmpty()) {
                batch = emptyList()
            } else {
                batch = ArrayList(pendingEvents)
                pendingEvents.clear()
            }
        }

        var dispatched = false
        if (batch.isNotEmpty()) {
            dispatched = true
            dispatchedBatchCount.incrementAndGet()
            dispatchedEventCount.addAndGet(batch.size.toLong())
            val work = { applyBatch(batch) }
            val exec = dispatchExecutor
            if (exec != null) {
                exec(work)
            } else {
                work()
            }
        } else {
            emptyTickSkippedCount.incrementAndGet()
        }

        // Tick-update active long one-shots (and prune finished voices)
        tickUpdateTrackedVoices()

        // Tickwise listener-move / spatial cache recompute (default 10 ticks, configurable 5-30)
        ticksSinceSpatialRecompute++
        var recomputed = false
        if (ticksSinceSpatialRecompute >= recomputeIntervalTicks) {
            ticksSinceSpatialRecompute = 0
            if (listenerMoveInvalidationPending || spatialAudioSystem.spatialCacheDirty) {
                val recomputeWork = {
                    spatialAudioSystem.recomputeTickwise(voiceManager.getActiveVoicesRaw(), atcSystem)
                    listenerMoveInvalidationPending = false
                    tickwiseRecomputeCount.incrementAndGet()
                    Unit
                }
                val exec = dispatchExecutor
                if (exec != null) {
                    exec(recomputeWork)
                } else {
                    recomputeWork()
                }
                recomputed = true
            }
        }

        return dispatched || recomputed
    }

    private fun applyBatch(batch: List<AudioStateEvent>) {
        // Automatic lag coalescing: keep latest listener transform if multiple arrived between ticks
        var latestListener: AudioStateEvent.ListenerMoved? = null
        var sawWorldReset = false

        for (i in 0 until batch.size) {
            when (val ev = batch[i]) {
                is AudioStateEvent.ListenerMoved -> latestListener = ev
                is AudioStateEvent.WorldGeometryChanged -> sawWorldReset = true
                is AudioStateEvent.BlockChanged -> if (!sawWorldReset) {
                    spatialAudioSystem.onBlockChanged(ev.wx, ev.wy, ev.wz)
                }
                is AudioStateEvent.ChunkChanged -> if (!sawWorldReset) {
                    spatialAudioSystem.onChunkChanged(ev.chunkX, ev.chunkZ)
                }
                is AudioStateEvent.EntityMoved -> {
                    voiceManager.getVoice(ev.handleId)?.let { v ->
                        v.position = ev.position.copyVector()
                    }
                    loops[ev.handleId]?.let { entry ->
                        entry.position = ev.position.copyVector()
                        entry.updateCount++
                    }
                    oneShots[ev.handleId]?.let { entry ->
                        if (entry.isEligibleForTickUpdate(longOneShotMinDurationSeconds)) {
                            entry.position = ev.position.copyVector()
                            entry.fieldOverrideApplied = true
                        }
                    }
                    spatialAudioSystem.occlusionSystem.onSourceMoved(ev.position)
                }
                is AudioStateEvent.OneShotFieldUpdated -> {
                    oneShots[ev.handleId]?.let { entry ->
                        if (ev.updatePosition) entry.position = ev.position?.copyVector()
                        if (ev.volume != null) entry.volume = ev.volume.coerceIn(0.0f, 1.0f)
                        if (ev.pitch != null) entry.pitch = ev.pitch.coerceIn(0.5f, 2.0f)
                        entry.fieldOverrideApplied = true
                    }
                    voiceManager.getVoice(ev.handleId)?.let { v ->
                        if (ev.updatePosition) v.position = ev.position?.copyVector()
                        if (ev.volume != null) v.volume = ev.volume.coerceIn(0.0f, 1.0f)
                        if (ev.pitch != null) v.pitch = ev.pitch.coerceIn(0.5f, 2.0f)
                    }
                    if (ev.updatePosition && ev.position != null) {
                        spatialAudioSystem.occlusionSystem.onSourceMoved(ev.position)
                    }
                }
                is AudioStateEvent.LoopUpdated -> {
                    loops[ev.handleId]?.let { entry ->
                        if (ev.updatePosition) entry.position = ev.position?.copyVector()
                        if (ev.volume != null) entry.volume = ev.volume.coerceIn(0.0f, 1.0f)
                        if (ev.pitch != null) entry.pitch = ev.pitch.coerceIn(0.5f, 2.0f)
                        entry.updateCount++
                    }
                    if (ev.updatePosition && ev.position != null) {
                        spatialAudioSystem.occlusionSystem.onSourceMoved(ev.position)
                    }
                }
            }
        }

        if (sawWorldReset) {
            spatialAudioSystem.onWorldGeometryChanged()
            listenerMoveInvalidationPending = true
        }

        if (latestListener != null) {
            val copyPos = latestListener.position.copyVector()
            voiceManager.listenerPosition = copyPos
            val state = if (latestListener.right != null) {
                SpatialListenerState(
                    position = copyPos,
                    forward = latestListener.forward,
                    right = latestListener.right,
                    up = latestListener.up
                )
            } else {
                SpatialListenerState.fromPositionAndForward(
                    position = copyPos,
                    forward = latestListener.forward,
                    worldUp = latestListener.up
                )
            }
            spatialAudioSystem.updateListener(state)
            listenerMoveInvalidationPending = true
        }
    }

    private fun tickUpdateTrackedVoices() {
        val oneShotIter = oneShots.entries.iterator()
        while (oneShotIter.hasNext()) {
            val e = oneShotIter.next()
            val v = voiceManager.getVoice(e.key)
            if (v == null || !v.isPlaying) {
                oneShotIter.remove()
                continue
            }
            if (e.value.isEligibleForTickUpdate(longOneShotMinDurationSeconds)) {
                e.value.tickUpdateCount++
                e.value.position = v.position?.copyVector()
                e.value.volume = v.volume
                e.value.pitch = v.pitch
            }
        }

        val loopIter = loops.entries.iterator()
        while (loopIter.hasNext()) {
            val e = loopIter.next()
            val v = voiceManager.getVoice(e.key)
            if (v == null || !v.isPlaying) {
                loopIter.remove()
                continue
            }
            e.value.position = v.position?.copyVector()
            e.value.volume = v.volume
            e.value.pitch = v.pitch
        }
    }

    fun getPendingEventCount(): Int = synchronized(inboxLock) { pendingEvents.size }
    fun getDispatchedBatchCount(): Long = dispatchedBatchCount.get()
    fun getDispatchedEventCount(): Long = dispatchedEventCount.get()
    fun getEmptyTickSkippedCount(): Long = emptyTickSkippedCount.get()
    fun getTickwiseRecomputeCount(): Long = tickwiseRecomputeCount.get()

    fun snapshot(): AudioPipelineSnapshot = AudioPipelineSnapshot(
        pendingEventCount = getPendingEventCount(),
        dispatchedBatchCount = dispatchedBatchCount.get(),
        dispatchedEventCount = dispatchedEventCount.get(),
        emptyTickSkippedCount = emptyTickSkippedCount.get(),
        tickwiseRecomputeCount = tickwiseRecomputeCount.get(),
        recomputeIntervalTicks = recomputeIntervalTicks,
        minIntervalTicks = minIntervalTicks,
        maxIntervalTicks = maxIntervalTicks,
        trackedOneShotCount = oneShots.size,
        trackedLoopCount = loops.size
    )

    companion object {
        const val MIN_RECOMPUTE_INTERVAL_TICKS = OcclusionConfig.MIN_RECOMPUTE_INTERVAL_TICKS // 5
        const val MAX_RECOMPUTE_INTERVAL_TICKS = OcclusionConfig.MAX_RECOMPUTE_INTERVAL_TICKS // 30
        const val DEFAULT_RECOMPUTE_INTERVAL_TICKS = OcclusionConfig.DEFAULT_RECOMPUTE_INTERVAL_TICKS // 10
        const val DEFAULT_LONG_ONESHOT_MIN_DURATION_SEC = 1.0
    }
}
