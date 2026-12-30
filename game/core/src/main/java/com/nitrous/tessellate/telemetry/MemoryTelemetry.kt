package com.nitrous.tessellate.telemetry

/**
 * Raw 3-way memory reading populated into a pre-allocated [MutableMemorySample]
 * to avoid per-sample and per-frame allocations (TDD-034a).
 *
 * The three metrics are **distinct and never summed**:
 * 1. `onHeapBytes` — JVM managed heap (`Runtime.totalMemory() - Runtime.freeMemory()`)
 * 2. `offHeapBytes` — tracked native/direct allocations (`NativeBufferPool` tracked bytes + native heap counters)
 * 3. `appRamPssBytes` / `appRamRssBytes` — total process RAM (Android reports both PSS and RSS; desktop reports RSS)
 */
class MutableMemorySample {
    var onHeapBytes: Long = 0L
    var offHeapBytes: Long = 0L
    var appRamPssBytes: Long = 0L
    var appRamRssBytes: Long = 0L
}

fun interface MemorySampleReader {
    fun readInto(out: MutableMemorySample)
}

/**
 * Read-only 3-way memory snapshot. Never exposes a summed "total" field.
 */
data class MemoryTelemetrySnapshot(
    val onHeapBytes: Long,
    val offHeapBytes: Long,
    val appRamPssBytes: Long,
    val appRamRssBytes: Long,
    val deltaOnHeapBytes: Long,
    val deltaOffHeapBytes: Long,
    val deltaAppRamPssBytes: Long,
    val deltaAppRamRssBytes: Long,
    val sampleTimestampMs: Long,
    val sampleCount: Long,
    val isAndroidPlatform: Boolean
) {
    val onHeapMb: Double get() = onHeapBytes / BYTES_PER_MB
    val offHeapMb: Double get() = offHeapBytes / BYTES_PER_MB
    val appRamPssMb: Double get() = appRamPssBytes / BYTES_PER_MB
    val appRamRssMb: Double get() = appRamRssBytes / BYTES_PER_MB

    fun formatSummaryLine(): String {
        val heapStr = formatMb(onHeapMb)
        val offHeapStr = formatMb(offHeapMb)
        return if (isAndroidPlatform) {
            val pssStr = formatMb(appRamPssMb)
            val rssStr = formatMb(appRamRssMb)
            "on-heap $heapStr MB | off-heap $offHeapStr MB | app RAM PSS $pssStr MB / RSS $rssStr MB"
        } else {
            val rssStr = formatMb(appRamRssMb)
            "on-heap $heapStr MB | off-heap $offHeapStr MB | application RAM $rssStr MB"
        }
    }

    companion object {
        const val BYTES_PER_MB = 1_048_576.0

        private fun formatMb(mb: Double): String {
            val tenths = ((mb * 10.0) + 0.5).toLong().coerceAtLeast(0L)
            return "${tenths / 10L}.${tenths % 10L}"
        }
    }
}

/**
 * Half-second (`500 ms`) deltaed 3-way memory telemetry sampler with zero per-frame allocation.
 */
class MemoryTelemetrySampler(
    val sampleIntervalMs: Long = DEFAULT_SAMPLE_INTERVAL_MS,
    private val isAndroidPlatform: Boolean = true,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val reader: MemorySampleReader
) {
    private val lock = Any()
    private val scratch = MutableMemorySample()

    private var hasSample: Boolean = false
    private var lastSampleMs: Long = 0L
    private var sampleCount: Long = 0L

    private var onHeapBytes: Long = 0L
    private var offHeapBytes: Long = 0L
    private var appRamPssBytes: Long = 0L
    private var appRamRssBytes: Long = 0L

    private var prevOnHeapBytes: Long = 0L
    private var prevOffHeapBytes: Long = 0L
    private var prevAppRamPssBytes: Long = 0L
    private var prevAppRamRssBytes: Long = 0L

    private var deltaOnHeapBytes: Long = 0L
    private var deltaOffHeapBytes: Long = 0L
    private var deltaAppRamPssBytes: Long = 0L
    private var deltaAppRamRssBytes: Long = 0L

    /**
     * Checks cadence and samples only if at least [sampleIntervalMs] (default 500ms) has elapsed.
     * Returns `false` immediately without allocation when called within the interval window.
     */
    fun sampleIfDue(nowMs: Long = clockMs()): Boolean {
        synchronized(lock) {
            if (hasSample && (nowMs - lastSampleMs) < sampleIntervalMs) {
                return false
            }
            sampleLocked(nowMs)
            return true
        }
    }

    /**
     * Forces an immediate measurement (e.g., initial startup reading or tests).
     */
    fun sampleNow(nowMs: Long = clockMs()) {
        synchronized(lock) {
            sampleLocked(nowMs)
        }
    }

    private fun sampleLocked(nowMs: Long) {
        reader.readInto(scratch)

        val nextHeap = scratch.onHeapBytes.coerceAtLeast(0L)
        val nextOffHeap = scratch.offHeapBytes.coerceAtLeast(0L)
        val nextPss = scratch.appRamPssBytes.coerceAtLeast(0L)
        val nextRss = scratch.appRamRssBytes.coerceAtLeast(0L)

        if (!hasSample) {
            prevOnHeapBytes = nextHeap
            prevOffHeapBytes = nextOffHeap
            prevAppRamPssBytes = nextPss
            prevAppRamRssBytes = nextRss
            deltaOnHeapBytes = 0L
            deltaOffHeapBytes = 0L
            deltaAppRamPssBytes = 0L
            deltaAppRamRssBytes = 0L
            hasSample = true
        } else {
            deltaOnHeapBytes = nextHeap - prevOnHeapBytes
            deltaOffHeapBytes = nextOffHeap - prevOffHeapBytes
            deltaAppRamPssBytes = nextPss - prevAppRamPssBytes
            deltaAppRamRssBytes = nextRss - prevAppRamRssBytes
            prevOnHeapBytes = onHeapBytes
            prevOffHeapBytes = offHeapBytes
            prevAppRamPssBytes = appRamPssBytes
            prevAppRamRssBytes = appRamRssBytes
        }

        onHeapBytes = nextHeap
        offHeapBytes = nextOffHeap
        appRamPssBytes = nextPss
        appRamRssBytes = nextRss
        lastSampleMs = nowMs
        sampleCount++
    }

    fun currentOnHeapBytes(): Long = synchronized(lock) { onHeapBytes }
    fun currentOffHeapBytes(): Long = synchronized(lock) { offHeapBytes }
    fun currentAppRamPssBytes(): Long = synchronized(lock) { appRamPssBytes }
    fun currentAppRamRssBytes(): Long = synchronized(lock) { appRamRssBytes }
    fun getSampleCount(): Long = synchronized(lock) { sampleCount }

    fun snapshot(): MemoryTelemetrySnapshot = synchronized(lock) {
        MemoryTelemetrySnapshot(
            onHeapBytes = onHeapBytes,
            offHeapBytes = offHeapBytes,
            appRamPssBytes = appRamPssBytes,
            appRamRssBytes = appRamRssBytes,
            deltaOnHeapBytes = deltaOnHeapBytes,
            deltaOffHeapBytes = deltaOffHeapBytes,
            deltaAppRamPssBytes = deltaAppRamPssBytes,
            deltaAppRamRssBytes = deltaAppRamRssBytes,
            sampleTimestampMs = lastSampleMs,
            sampleCount = sampleCount,
            isAndroidPlatform = isAndroidPlatform
        )
    }

    companion object {
        const val DEFAULT_SAMPLE_INTERVAL_MS = 500L
    }
}
