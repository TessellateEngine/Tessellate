package com.nitrous.tessellate.world

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import java.util.IdentityHashMap
import java.util.logging.Logger

/**
 * Watermark-driven Flood GC reclaim bands with asymmetric hysteresis (TDD-036.85 §3).
 */
enum class NativePoolReclaimBand(val label: String) {
    /** <= 40% (and exit < 35%): 1 buffer/tick */
    NORMAL("normal"),

    /** Enter >= 70%, exit < 35%: 2 buffers/tick */
    DOUBLE("double"),

    /** Enter >= 91%, exit < 65%: 3 buffers/tick */
    TRIPLE("triple"),

    /** Enter >= 92%, exit < 85%: incremental backlog drain (K = ceil(backlog / N)) */
    RAPID("rapid")
}

/**
 * Platform-independent Native DirectByteBuffer Pool + watermark-driven Flood GC
 * with asymmetric hysteresis and cached typed buffer wrappers living in `:core`.
 *
 * Safety contract:
 * - Only buffers with `uploadedFrameIndex < currentFrameIndex` (completed GPU uploads) are
 *   eligible for reclamation; active in-flight buffers are never touched.
 * - At 92–100% fill (`RAPID`), released backlog is drained incrementally over multiple ticks
 *   (`K = ceil(backlog / RAPID_DRAIN_TICKS)`) rather than freed in one spike.
 * - `FloatBuffer`/`ShortBuffer` wrappers are allocated once per backing [ByteBuffer] and cached
 *   for zero per-borrow wrapper churn.
 */
class NativeBufferPool(
    val capacity: Int = DEFAULT_POOL_CAPACITY,
    val defaultBufferBytes: Int = DEFAULT_BUFFER_BYTES,
    private val onWarning: ((String) -> Unit)? = null
) {
    private data class InFlightEntry(
        val buffer: ByteBuffer,
        val uploadedFrameIndex: Long
    )

    private class BufferViews(
        val floatView: FloatBuffer,
        val shortView: ShortBuffer
    )

    private val lock = Any()
    private val available = ArrayDeque<ByteBuffer>(capacity)
    private val inFlight = ArrayDeque<InFlightEntry>(capacity)
    private val wrapperCache = IdentityHashMap<ByteBuffer, BufferViews>(capacity.coerceAtLeast(8))

    @Volatile
    var isEnabled: Boolean = false
        private set

    @Volatile
    var isInitialized: Boolean = false
        private set

    @Volatile
    var reclaimedCount: Long = 0L
        private set

    @Volatile
    var fallbackCount: Long = 0L
        private set

    @Volatile
    var borrowCount: Long = 0L
        private set

    @Volatile
    var exhaustedWarningCount: Long = 0L
        private set

    @Volatile
    var trackedDirectBytes: Long = 0L
        private set

    @Volatile
    var activeReclaimBand: NativePoolReclaimBand = NativePoolReclaimBand.NORMAL
        private set

    @Volatile
    var lastFillPercent: Int = 0
        private set

    @Volatile
    var lastTickReclaimBudget: Int = 1
        private set

    @Volatile
    var lastTickReclaimedCount: Int = 0
        private set

    @Volatile
    var bandTransitionCount: Long = 0L
        private set

    @Volatile
    var wrapperAllocations: Long = 0L
        private set

    @Volatile
    var wrapperCacheHits: Long = 0L
        private set

    val availableCount: Int
        get() = synchronized(lock) { available.size }

    val inFlightCount: Int
        get() = synchronized(lock) { inFlight.size }

    private var allocatedCount: Int = 0

    val totalAllocatedCount: Int
        get() = synchronized(lock) { allocatedCount }

    @Volatile
    var peakInFlightCount: Int = 0
        private set

    @Volatile
    var peakAllocatedCount: Int = 0
        private set

    @Volatile
    var uploadCount: Long = 0L
        private set

    @Volatile
    var lastUploadLatencyNs: Long = 0L
        private set

    @Volatile
    var totalUploadLatencyNs: Long = 0L
        private set

    @Volatile
    var memoryPressure: Boolean = false

    fun setEnabled(enabled: Boolean) {
        synchronized(lock) {
            isEnabled = enabled
            if (enabled && !isInitialized) {
                initializePoolLocked()
            }
        }
    }

    fun initializePool() {
        synchronized(lock) {
            initializePoolLocked()
        }
    }

    private fun initializePoolLocked() {
        if (isInitialized) return
        available.clear()
        inFlight.clear()
        wrapperCache.clear()
        allocatedCount = 0
        trackedDirectBytes = 0L
        activeReclaimBand = NativePoolReclaimBand.NORMAL
        lastFillPercent = 0
        lastTickReclaimBudget = 1
        lastTickReclaimedCount = 0
        val targetCap = configuredCapacity
        val targetBytes = configuredBufferBytes
        repeat(targetCap) {
            available.addLast(allocateDirect(targetBytes))
            allocatedCount++
        }
        if (allocatedCount > peakAllocatedCount) {
            peakAllocatedCount = allocatedCount
        }
        isInitialized = true
    }

    /**
     * Borrows a [DirectByteBuffer] of at least [requiredBytes] when pooling is enabled.
     * Returns `null` if disabled or exhausted (logging a warning on exhaustion).
     */
    fun borrowBuffer(requiredBytes: Int): ByteBuffer? {
        synchronized(lock) {
            if (!isEnabled) return null
            if (!isInitialized) {
                initializePoolLocked()
            }
            if (available.isEmpty()) {
                if (allocatedCount < configuredCapacity) {
                    val growSize = maxOf(requiredBytes, configuredBufferBytes)
                    val grown = allocateDirect(growSize)
                    allocatedCount++
                    if (allocatedCount > peakAllocatedCount) {
                        peakAllocatedCount = allocatedCount
                    }
                    grown.clear()
                    grown.limit(requiredBytes)
                    borrowCount++
                    return grown
                }
                exhaustedWarningCount++
                fallbackCount++
                val msg =
                    "NativeBufferPool exhausted (0/$configuredCapacity available, ${inFlight.size} in flight); " +
                        "falling back to standard JVM heap buffer."
                LOGGER.warning(msg)
                onWarning?.invoke(msg)
                return null
            }

            var buf = available.removeFirst()
            if (buf.capacity() < requiredBytes) {
                val oldBytes = buf.capacity().toLong()
                wrapperCache.remove(buf)
                val nextSize = maxOf(requiredBytes, buf.capacity() * 2)
                buf = allocateDirect(nextSize)
                trackedDirectBytes = (trackedDirectBytes - oldBytes).coerceAtLeast(0L)
            }
            buf.clear()
            buf.limit(requiredBytes)
            borrowCount++
            return buf
        }
    }

    /**
     * Borrows a pooled [DirectByteBuffer] and copies [floatLength] raw elements from [data]
     * using the buffer's cached [FloatBuffer] view (zero per-borrow wrapper allocation).
     */
    fun borrowAndStageFloats(data: FloatArray, floatLength: Int): ByteBuffer? {
        val bytes = floatLength * 4
        val buf = borrowBuffer(bytes) ?: return null
        val view = getOrCreateViews(buf).floatView
        view.clear()
        view.put(data, 0, floatLength)
        view.flip()
        return buf
    }

    /**
     * Borrows a pooled [DirectByteBuffer] and copies [shortLength] raw elements from [data]
     * using the buffer's cached [ShortBuffer] view (zero per-borrow wrapper allocation).
     */
    fun borrowAndStageShorts(data: ShortArray, shortLength: Int): ByteBuffer? {
        val bytes = shortLength * 2
        val buf = borrowBuffer(bytes) ?: return null
        val view = getOrCreateViews(buf).shortView
        view.clear()
        view.put(data, 0, shortLength)
        view.flip()
        return buf
    }

    private fun getOrCreateViews(buf: ByteBuffer): BufferViews {
        synchronized(lock) {
            val cached = wrapperCache[buf]
            if (cached != null) {
                wrapperCacheHits++
                return cached
            }
            val created = createViewsLocked(buf)
            wrapperCache[buf] = created
            return created
        }
    }

    private fun createViewsLocked(buf: ByteBuffer): BufferViews {
        val prevPos = buf.position()
        val prevLimit = buf.limit()
        buf.clear()
        val views = BufferViews(buf.asFloatBuffer(), buf.asShortBuffer())
        buf.limit(prevLimit)
        buf.position(prevPos)
        wrapperAllocations++
        return views
    }

    /**
     * Marks a borrowed buffer as uploaded to the GPU on [uploadedFrameIndex] so it enters
     * the Flood GC queue for safe future reclamation.
     */
    fun markUploaded(buffer: ByteBuffer, uploadedFrameIndex: Long) {
        synchronized(lock) {
            if (!isEnabled || !isInitialized) {
                return
            }
            inFlight.addLast(InFlightEntry(buffer, uploadedFrameIndex))
            if (inFlight.size > peakInFlightCount) {
                peakInFlightCount = inFlight.size
            }
        }
    }

    /**
     * Immediately returns a borrowed direct buffer back into the available pool (TDD-035d §3.4).
     * Used by synchronous native dispatch blocks inside `try / finally` so buffers never leak.
     */
    fun releaseBuffer(buffer: ByteBuffer) {
        synchronized(lock) {
            if (!isInitialized) return
            buffer.clear()
            if (available.size < configuredCapacity) {
                available.addLast(buffer)
            } else {
                wrapperCache.remove(buffer)
                allocatedCount = (allocatedCount - 1).coerceAtLeast(0)
                trackedDirectBytes = (trackedDirectBytes - buffer.capacity().toLong()).coerceAtLeast(0L)
            }
        }
    }

    /**
     * Watermark-driven Flood GC tick (backwards-compatible boolean return).
     * Returns `true` if at least one completed in-flight buffer was reclaimed.
     */
    fun floodGcTick(currentFrameIndex: Long): Boolean = floodGcTickReclaimCount(currentFrameIndex) > 0

    /**
     * Evaluates the pool fill percentage against asymmetric hysteresis bands and reclaims up to
     * that band's per-tick budget from completed in-flight buffers (`uploadedFrameIndex < currentFrameIndex`).
     */
    fun floodGcTickReclaimCount(currentFrameIndex: Long): Int {
        synchronized(lock) {
            val cap = configuredCapacity.coerceAtLeast(1)
            val fillPct = (inFlight.size * 100) / cap
            lastFillPercent = fillPct

            val nextBand = nextReclaimBand(activeReclaimBand, fillPct)
            if (nextBand != activeReclaimBand) {
                activeReclaimBand = nextBand
                bandTransitionCount++
            }

            if (inFlight.isEmpty()) {
                lastTickReclaimBudget = budgetForBand(activeReclaimBand, 0)
                lastTickReclaimedCount = 0
                return 0
            }

            // Count completed backlog strictly without allocating
            var releasedBacklog = 0
            for (i in 0 until inFlight.size) {
                if (inFlight[i].uploadedFrameIndex < currentFrameIndex) {
                    releasedBacklog++
                } else {
                    break
                }
            }

            val budget = budgetForBand(activeReclaimBand, releasedBacklog)
            lastTickReclaimBudget = budget
            if (releasedBacklog == 0 || budget <= 0) {
                lastTickReclaimedCount = 0
                return 0
            }

            var reclaimedThisTick = 0
            while (reclaimedThisTick < budget && inFlight.isNotEmpty()) {
                val head = inFlight.first()
                if (head.uploadedFrameIndex >= currentFrameIndex) {
                    break
                }
                inFlight.removeFirst()
                head.buffer.clear()
                if (available.size < configuredCapacity && (!memoryPressure || available.isEmpty())) {
                    available.addLast(head.buffer)
                } else {
                    wrapperCache.remove(head.buffer)
                    allocatedCount = (allocatedCount - 1).coerceAtLeast(0)
                    trackedDirectBytes = (trackedDirectBytes - head.buffer.capacity().toLong()).coerceAtLeast(0L)
                }
                reclaimedCount++
                reclaimedThisTick++
            }
            lastTickReclaimedCount = reclaimedThisTick
            return reclaimedThisTick
        }
    }

    fun recordStandardFallback() {
        fallbackCount++
    }

    /** Records measured GPU buffer staging + upload duration in nanoseconds for pool profiling. */
    fun recordUploadLatency(durationNs: Long) {
        val safeNs = durationNs.coerceAtLeast(0L)
        synchronized(lock) {
            uploadCount++
            lastUploadLatencyNs = safeNs
            totalUploadLatencyNs += safeNs
        }
    }

    fun release() {
        synchronized(lock) {
            available.clear()
            inFlight.clear()
            wrapperCache.clear()
            allocatedCount = 0
            trackedDirectBytes = 0L
            activeReclaimBand = NativePoolReclaimBand.NORMAL
            lastFillPercent = 0
            lastTickReclaimBudget = 1
            lastTickReclaimedCount = 0
            isInitialized = false
        }
    }

    private fun allocateDirect(sizeBytes: Int): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(sizeBytes).order(ByteOrder.nativeOrder())
        trackedDirectBytes += sizeBytes.toLong()
        wrapperCache[buf] = createViewsLocked(buf)
        return buf
    }

    fun reconfigureLimits(newCapacity: Int, newBufferBytes: Int) {
        synchronized(lock) {
            val safeCap = newCapacity.coerceIn(4, MAX_POOL_CAPACITY)
            val safeBytes = if (newBufferBytes in VALID_BUFFER_SIZES_BYTES) newBufferBytes else defaultBufferBytes
            if (configuredCapacity == safeCap && configuredBufferBytes == safeBytes) return
            configuredCapacity = safeCap
            configuredBufferBytes = safeBytes
            if (isInitialized) {
                release()
                if (isEnabled) {
                    initializePoolLocked()
                }
            }
        }
    }

    @Volatile
    var configuredCapacity: Int = capacity.coerceIn(4, MAX_POOL_CAPACITY)
        private set

    @Volatile
    var configuredBufferBytes: Int = defaultBufferBytes
        private set

    fun diagnosticsSnapshot(): com.nitrous.tessellate.telemetry.NativePoolDiagnosticsSnapshot =
        synchronized(lock) {
            com.nitrous.tessellate.telemetry.NativePoolDiagnosticsSnapshot(
                isEnabled = isEnabled,
                isInitialized = isInitialized,
                capacity = configuredCapacity,
                bufferBytes = configuredBufferBytes,
                availableCount = available.size,
                inFlightCount = inFlight.size,
                borrowCount = borrowCount,
                reclaimedCount = reclaimedCount,
                fallbackCount = fallbackCount,
                exhaustedWarnings = exhaustedWarningCount,
                trackedDirectBytes = trackedDirectBytes,
                peakAllocatedCount = peakAllocatedCount,
                uploadCount = uploadCount,
                lastUploadLatencyNs = lastUploadLatencyNs,
                totalUploadLatencyNs = totalUploadLatencyNs
            )
        }

    companion object {
        private val LOGGER = Logger.getLogger("Tessellate.NativePool")
        const val DEFAULT_POOL_CAPACITY = 50
        const val MAX_POOL_CAPACITY = 200
        const val DEFAULT_BUFFER_BYTES = 131_072 // 128 KB per pre-allocated direct staging buffer
        val VALID_BUFFER_SIZES_BYTES = setOf(16_384, 32_768, 65_536, 131_072, 262_144, 524_288)

        // Asymmetric hysteresis thresholds (TDD-036.85 §3)
        const val DOUBLE_ENTER_PCT = 70
        const val DOUBLE_EXIT_PCT = 35
        const val TRIPLE_ENTER_PCT = 91
        const val TRIPLE_EXIT_PCT = 65
        const val RAPID_ENTER_PCT = 92
        const val RAPID_EXIT_PCT = 85
        const val RAPID_DRAIN_TICKS = 4

        fun nextReclaimBand(current: NativePoolReclaimBand, fillPercent: Int): NativePoolReclaimBand {
            val fill = fillPercent.coerceIn(0, 100)
            return when (current) {
                NativePoolReclaimBand.NORMAL -> when {
                    fill >= RAPID_ENTER_PCT -> NativePoolReclaimBand.RAPID
                    fill >= TRIPLE_ENTER_PCT -> NativePoolReclaimBand.TRIPLE
                    fill >= DOUBLE_ENTER_PCT -> NativePoolReclaimBand.DOUBLE
                    else -> NativePoolReclaimBand.NORMAL
                }
                NativePoolReclaimBand.DOUBLE -> when {
                    fill >= RAPID_ENTER_PCT -> NativePoolReclaimBand.RAPID
                    fill >= TRIPLE_ENTER_PCT -> NativePoolReclaimBand.TRIPLE
                    fill < DOUBLE_EXIT_PCT -> NativePoolReclaimBand.NORMAL
                    else -> NativePoolReclaimBand.DOUBLE
                }
                NativePoolReclaimBand.TRIPLE -> when {
                    fill >= RAPID_ENTER_PCT -> NativePoolReclaimBand.RAPID
                    fill < DOUBLE_EXIT_PCT -> NativePoolReclaimBand.NORMAL
                    fill < TRIPLE_EXIT_PCT -> NativePoolReclaimBand.DOUBLE
                    else -> NativePoolReclaimBand.TRIPLE
                }
                NativePoolReclaimBand.RAPID -> when {
                    fill < DOUBLE_EXIT_PCT -> NativePoolReclaimBand.NORMAL
                    fill < TRIPLE_EXIT_PCT -> NativePoolReclaimBand.DOUBLE
                    fill < RAPID_EXIT_PCT -> NativePoolReclaimBand.TRIPLE
                    else -> NativePoolReclaimBand.RAPID
                }
            }
        }

        fun budgetForBand(band: NativePoolReclaimBand, releasedBacklog: Int): Int = when (band) {
            NativePoolReclaimBand.NORMAL -> 1
            NativePoolReclaimBand.DOUBLE -> 2
            NativePoolReclaimBand.TRIPLE -> 3
            NativePoolReclaimBand.RAPID -> {
                if (releasedBacklog <= 0) 4
                else ((releasedBacklog + RAPID_DRAIN_TICKS - 1) / RAPID_DRAIN_TICKS)
                    .coerceAtLeast(4)
                    .coerceAtMost(releasedBacklog)
            }
        }
    }
}
