package com.nitrous.tessellate.telemetry

import android.os.Debug
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import java.io.FileInputStream

/**
 * Android-backed 3-way memory reader for [MemoryTelemetrySampler] (TDD-034a).
 *
 * Uses pre-allocated [Debug.MemoryInfo] and byte scratch buffer so sampling on the
 * half-second (`500 ms`) cadence avoids unnecessary allocations and never allocates per frame.
 *
 * Metrics are strictly separate and **never summed**:
 * - On-heap: JVM `Runtime.totalMemory() - Runtime.freeMemory()`
 * - Off-heap: tracked direct buffers (`NativeBufferPool.trackedDirectBytes`) + `Debug.getNativeHeapAllocatedSize()`
 * - Application RAM: both Android **PSS** (`Debug.MemoryInfo.totalPss`) and **RSS** (`/proc/self/statm`)
 */
class AndroidMemorySampler(
    private val trackedDirectBytesProvider: () -> Long,
    sampleIntervalMs: Long = MemoryTelemetrySampler.DEFAULT_SAMPLE_INTERVAL_MS,
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val statmPath: String = "/proc/self/statm",
    private val pssReaderOverride: (() -> Long)? = null,
    private val rssReaderOverride: (() -> Long)? = null,
    private val nativeHeapReaderOverride: (() -> Long)? = null
) {
    private val memInfo = Debug.MemoryInfo()
    private val statmScratch = ByteArray(128)
    private val pageSizeBytes: Long = resolvePageSizeBytes()

    val sampler: MemoryTelemetrySampler = MemoryTelemetrySampler(
        sampleIntervalMs = sampleIntervalMs,
        isAndroidPlatform = true,
        clockMs = clockMs,
        reader = MemorySampleReader { out ->
            val rt = Runtime.getRuntime()
            val heapUsed = (rt.totalMemory() - rt.freeMemory()).coerceAtLeast(0L)
            val directTracked = trackedDirectBytesProvider().coerceAtLeast(0L)
            val nativeHeap = (nativeHeapReaderOverride?.invoke() ?: readNativeHeapBytes()).coerceAtLeast(0L)
            val pssBytes = (pssReaderOverride?.invoke() ?: readPssBytes()).coerceAtLeast(0L)
            val rssBytes = (rssReaderOverride?.invoke() ?: readRssBytes()).coerceAtLeast(0L)

            out.onHeapBytes = heapUsed
            out.offHeapBytes = directTracked + nativeHeap
            out.appRamPssBytes = pssBytes
            out.appRamRssBytes = rssBytes
        }
    )

    fun sampleIfDue(): Boolean = sampler.sampleIfDue(clockMs())

    fun sampleNow() = sampler.sampleNow(clockMs())

    fun snapshot(): MemoryTelemetrySnapshot = sampler.snapshot()

    private fun readNativeHeapBytes(): Long {
        return try {
            Debug.getNativeHeapAllocatedSize()
        } catch (_: Throwable) {
            0L
        }
    }

    private fun readPssBytes(): Long {
        return try {
            Debug.getMemoryInfo(memInfo)
            memInfo.totalPss.toLong().coerceAtLeast(0L) * 1024L
        } catch (_: Throwable) {
            0L
        }
    }

    private fun readRssBytes(): Long {
        return try {
            var readLen = 0
            FileInputStream(statmPath).use { fis ->
                readLen = fis.read(statmScratch)
            }
            if (readLen <= 0) return 0L
            // Format: "<totalPages> <rssPages> ..." — parse second ASCII decimal field with zero allocations.
            var i = 0
            // Skip leading whitespace
            while (i < readLen && statmScratch[i] <= 32) i++
            // Skip first field (total virtual pages)
            while (i < readLen && statmScratch[i] > 32) i++
            // Skip whitespace
            while (i < readLen && statmScratch[i] <= 32) i++
            var pages = 0L
            var parsedDigit = false
            while (i < readLen) {
                val b = statmScratch[i].toInt()
                if (b in '0'.code..'9'.code) {
                    pages = pages * 10L + (b - '0'.code)
                    parsedDigit = true
                    i++
                } else {
                    break
                }
            }
            if (!parsedDigit) 0L else pages * pageSizeBytes
        } catch (_: Throwable) {
            0L
        }
    }

    private fun resolvePageSizeBytes(): Long {
        return try {
            Os.sysconf(OsConstants._SC_PAGESIZE).takeIf { it > 0L } ?: 4096L
        } catch (_: Throwable) {
            4096L
        }
    }
}
