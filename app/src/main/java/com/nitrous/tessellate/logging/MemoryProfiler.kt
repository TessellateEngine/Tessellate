package com.nitrous.tessellate.logging

import android.content.Context
import android.os.Debug
import android.os.SystemClock
import java.io.File

/**
 * Snapshot entry exported from [MemoryProfiler] for testing or CSV inspection.
 * Not allocated during [sampleIfDue] or [sampleNow].
 */
data class MemoryProfileEntry(
    val timestampMs: Long,
    val heapUsedBytes: Long,
    val heapMaxBytes: Long,
    val nativeHeapBytes: Long
)

/**
 * Zero-allocation periodic memory profiler capturing JVM Heap Used, JVM Heap Max,
 * and Native Heap (`Debug.getNativeHeapAllocatedSize()`) into primitive ring-buffer arrays.
 *
 * Defaults to sampling every 1000ms and retaining 300 entries (5 minutes).
 */
class MemoryProfiler(
    val capacity: Int = DEFAULT_CAPACITY,
    val sampleIntervalMs: Long = DEFAULT_SAMPLE_INTERVAL_MS,
    private val metricsReader: ((LongArray) -> Unit)? = null
) {
    init {
        require(capacity > 0) { "MemoryProfiler capacity must be positive, got $capacity" }
        require(sampleIntervalMs >= 0L) { "MemoryProfiler sampleIntervalMs must be non-negative, got $sampleIntervalMs" }
    }

    private val lock = Any()
    private val timestampsMs = LongArray(capacity)
    private val heapUsedBytes = LongArray(capacity)
    private val heapMaxBytes = LongArray(capacity)
    private val nativeHeapBytes = LongArray(capacity)
    private val scratchMetrics = LongArray(3)

    private var head: Int = 0
    private var count: Int = 0
    private var lastSampleElapsedMs: Long = Long.MIN_VALUE

    @Volatile
    private var lastHeapUsedBytes: Long = 0L

    @Volatile
    private var lastHeapMaxBytes: Long = 1L

    @Volatile
    private var lastNativeHeapBytes: Long = 0L

    /**
     * Samples memory metrics if at least [sampleIntervalMs] has elapsed since the previous sample.
     * Completely allocation-free on the hot path.
     *
     * @return `true` if a new sample was recorded.
     */
    fun sampleIfDue(
        nowMs: Long = System.currentTimeMillis(),
        nowElapsedMs: Long = SystemClock.elapsedRealtime()
    ): Boolean {
        synchronized(lock) {
            if (lastSampleElapsedMs != Long.MIN_VALUE && (nowElapsedMs - lastSampleElapsedMs) < sampleIntervalMs) {
                return false
            }
            recordSampleLocked(nowMs, nowElapsedMs)
            return true
        }
    }

    /**
     * Forces an immediate memory sample into the ring buffer without allocating objects.
     */
    fun sampleNow(
        nowMs: Long = System.currentTimeMillis(),
        nowElapsedMs: Long = SystemClock.elapsedRealtime()
    ) {
        synchronized(lock) {
            recordSampleLocked(nowMs, nowElapsedMs)
        }
    }

    private fun recordSampleLocked(nowMs: Long, nowElapsedMs: Long) {
        val used: Long
        val max: Long
        val native: Long
        val customReader = metricsReader
        if (customReader != null) {
            customReader(scratchMetrics)
            used = scratchMetrics[0].coerceAtLeast(0L)
            max = scratchMetrics[1].coerceAtLeast(1L)
            native = scratchMetrics[2].coerceAtLeast(0L)
        } else {
            val rt = Runtime.getRuntime()
            used = (rt.totalMemory() - rt.freeMemory()).coerceAtLeast(0L)
            max = rt.maxMemory().coerceAtLeast(1L)
            native = Debug.getNativeHeapAllocatedSize().coerceAtLeast(0L)
        }

        val writeIdx = if (count < capacity) {
            val idx = (head + count) % capacity
            count++
            idx
        } else {
            val idx = head
            head = (head + 1) % capacity
            idx
        }

        timestampsMs[writeIdx] = nowMs
        heapUsedBytes[writeIdx] = used
        heapMaxBytes[writeIdx] = max
        nativeHeapBytes[writeIdx] = native

        lastSampleElapsedMs = nowElapsedMs
        lastHeapUsedBytes = used
        lastHeapMaxBytes = max
        lastNativeHeapBytes = native
    }

    fun size(): Int = synchronized(lock) { count }

    fun clear() {
        synchronized(lock) {
            head = 0
            count = 0
            lastSampleElapsedMs = Long.MIN_VALUE
            lastHeapUsedBytes = 0L
            lastHeapMaxBytes = 1L
            lastNativeHeapBytes = 0L
        }
    }

    fun latestHeapUsedBytes(): Long = lastHeapUsedBytes
    fun latestHeapMaxBytes(): Long = lastHeapMaxBytes
    fun latestNativeHeapBytes(): Long = lastNativeHeapBytes

    fun latestHeapUsedMb(): Long = (lastHeapUsedBytes / BYTES_PER_MIB).coerceAtLeast(0L)
    fun latestHeapMaxMb(): Long = (lastHeapMaxBytes / BYTES_PER_MIB).coerceAtLeast(1L)
    fun latestNativeHeapMb(): Long = (lastNativeHeapBytes / BYTES_PER_MIB).coerceAtLeast(0L)

    /**
     * Appends `RAM: X/Y MB | Native: Z MB` into [sb] without intermediate allocations.
     */
    fun appendHudRamText(sb: StringBuilder) {
        sb.append("RAM: ")
            .append(latestHeapUsedMb())
            .append('/')
            .append(latestHeapMaxMb())
            .append(" MB | Native: ")
            .append(latestNativeHeapMb())
            .append(" MB")
    }

    fun snapshotEntries(): List<MemoryProfileEntry> = synchronized(lock) {
        if (count == 0) return emptyList()
        val out = ArrayList<MemoryProfileEntry>(count)
        for (i in 0 until count) {
            val idx = (head + i) % capacity
            out.add(
                MemoryProfileEntry(
                    timestampMs = timestampsMs[idx],
                    heapUsedBytes = heapUsedBytes[idx],
                    heapMaxBytes = heapMaxBytes[idx],
                    nativeHeapBytes = nativeHeapBytes[idx]
                )
            )
        }
        out
    }

    fun exportToCsvString(): String {
        val entries = synchronized(lock) {
            if (count == 0) {
                recordSampleLocked(System.currentTimeMillis(), SystemClock.elapsedRealtime())
            }
            snapshotEntries()
        }
        val sb = StringBuilder(entries.size * 64 + 96)
        sb.append(CSV_HEADER).append('\n')
        for (i in 0 until entries.size) {
            val e = entries[i]
            val usedMb = (e.heapUsedBytes / BYTES_PER_MIB).coerceAtLeast(0L)
            val maxMb = (e.heapMaxBytes / BYTES_PER_MIB).coerceAtLeast(1L)
            val nativeMb = (e.nativeHeapBytes / BYTES_PER_MIB).coerceAtLeast(0L)
            sb.append(e.timestampMs).append(',')
                .append(usedMb).append(',')
                .append(maxMb).append(',')
                .append(nativeMb).append(',')
                .append(e.heapUsedBytes).append(',')
                .append(e.heapMaxBytes).append(',')
                .append(e.nativeHeapBytes).append('\n')
        }
        return sb.toString()
    }

    /**
     * Atomically writes the memory profile ring buffer as CSV to `files/logs/tessellate_memory_profile.csv`.
     */
    fun exportToFile(context: Context): File {
        val csvFile = resolveExportCsvFile(context)
        val csvContent = exportToCsvString()
        writeTextAtomically(csvFile, csvContent)
        return csvFile
    }

    private fun writeTextAtomically(targetFile: File, text: String) {
        val parent = targetFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmpFile = File(parent, "${targetFile.name}.tmp")
        tmpFile.writeText(text, Charsets.UTF_8)
        if (targetFile.exists()) {
            targetFile.delete()
        }
        if (!tmpFile.renameTo(targetFile)) {
            targetFile.writeText(text, Charsets.UTF_8)
            tmpFile.delete()
        }
    }

    companion object {
        const val DEFAULT_CAPACITY = 300
        const val DEFAULT_SAMPLE_INTERVAL_MS = 1000L
        const val BYTES_PER_MIB = 1024L * 1024L
        const val EXPORT_FILE_NAME = "tessellate_memory_profile.csv"
        const val CSV_HEADER =
            "timestamp_ms,heap_used_mb,heap_max_mb,native_heap_mb,heap_used_bytes,heap_max_bytes,native_heap_bytes"

        fun resolveExportCsvFile(context: Context): File {
            return File(TessellateLogcatReader.resolveLogsDir(context), EXPORT_FILE_NAME)
        }
    }
}
