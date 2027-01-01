package com.nitrous.tessellate.world

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.logging.Logger

/**
 * Platform-independent Native DirectByteBuffer Pool + continuous 1-buffer-per-tick Flood GC
 * living in `:core`.
 *
 * Lifecycle ownership (TDD-022.1):
 * - `:core` manages pre-allocation of [capacity] (50) [DirectByteBuffer] staging buffers, borrowing,
 *   raw array staging, in-flight frame tracking, and 1-per-tick reclamation when
 *   `uploadedFrameIndex < currentFrameIndex`.
 * - `:app` only binds the returned buffer to OpenGL ES (`glBufferData`) and reports completion via
 *   [markUploaded].
 * - When disabled or exhausted, returns `null` (invoking [onWarning] / JUL logger) so callers
 *   cleanly fall back to standard JVM heap staging buffers.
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

    private val lock = Any()
    private val available = ArrayDeque<ByteBuffer>(capacity)
    private val inFlight = ArrayDeque<InFlightEntry>(capacity)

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
        allocatedCount = 0
        trackedDirectBytes = 0L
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
     * Borrows a pooled [DirectByteBuffer] and copies [floatLength] raw elements from [data] into it.
     * Returns `null` when disabled or exhausted.
     */
    fun borrowAndStageFloats(data: FloatArray, floatLength: Int): ByteBuffer? {
        val bytes = floatLength * 4
        val buf = borrowBuffer(bytes) ?: return null
        val view = buf.asFloatBuffer()
        view.clear()
        view.put(data, 0, floatLength)
        view.flip()
        return buf
    }

    /**
     * Borrows a pooled [DirectByteBuffer] and copies [shortLength] raw elements from [data] into it.
     * Returns `null` when disabled or exhausted.
     */
    fun borrowAndStageShorts(data: ShortArray, shortLength: Int): ByteBuffer? {
        val bytes = shortLength * 2
        val buf = borrowBuffer(bytes) ?: return null
        val view = buf.asShortBuffer()
        view.clear()
        view.put(data, 0, shortLength)
        view.flip()
        return buf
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
                allocatedCount = (allocatedCount - 1).coerceAtLeast(0)
                trackedDirectBytes = (trackedDirectBytes - buffer.capacity().toLong()).coerceAtLeast(0L)
            }
        }
    }

    /**
     * Continuous 1-buffer-per-tick Flood GC.
     * Inspects only the oldest in-flight buffer; if `uploadedFrameIndex < currentFrameIndex`,
     * reclaims **exactly 1** buffer back into the available pool up to [configuredCapacity].
     * Never drops buffers below [configuredCapacity] or prematurely caps the pool at 50.
     */
    fun floodGcTick(currentFrameIndex: Long): Boolean {
        synchronized(lock) {
            val head = inFlight.firstOrNull() ?: return false
            if (head.uploadedFrameIndex >= currentFrameIndex) {
                return false
            }
            inFlight.removeFirst()
            head.buffer.clear()
            if (available.size < configuredCapacity && (!memoryPressure || available.isEmpty())) {
                available.addLast(head.buffer)
            } else {
                allocatedCount = (allocatedCount - 1).coerceAtLeast(0)
                trackedDirectBytes = (trackedDirectBytes - head.buffer.capacity().toLong()).coerceAtLeast(0L)
            }
            reclaimedCount++
            return true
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
            allocatedCount = 0
            trackedDirectBytes = 0L
            isInitialized = false
        }
    }

    private fun allocateDirect(sizeBytes: Int): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(sizeBytes).order(ByteOrder.nativeOrder())
        trackedDirectBytes += sizeBytes.toLong()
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
    }
}
