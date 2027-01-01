package com.nitrous.tessellate.optimization

import com.nitrous.tessellate.audio.BenchmarkPathCatalog
import kotlin.math.abs

/**
 * Structure-of-Arrays (SoA) benchmark result storage (TDD-036 §3).
 * Eliminates AoS per-result object allocations inside bulk measurement loops and keeps
 * hot numeric columns contiguous in memory (SIMD-friendly for ART / native auto-vectorization).
 */
class SoaBenchmarkTable(
    val capacity: Int = DEFAULT_CAPACITY
) {
    val pathIds: Array<String?> = arrayOfNulls(capacity)
    val categories: Array<String?> = arrayOfNulls(capacity)
    val avgMicros: DoubleArray = DoubleArray(capacity)
    val p50Micros: DoubleArray = DoubleArray(capacity)
    val p95Micros: DoubleArray = DoubleArray(capacity)
    val p99Micros: DoubleArray = DoubleArray(capacity)
    val allocBytesPerOp: LongArray = LongArray(capacity)
    val gcCounts: IntArray = IntArray(capacity)
    val thermalStartC: FloatArray = FloatArray(capacity) { Float.NaN }
    val thermalEndC: FloatArray = FloatArray(capacity) { Float.NaN }
    val thermalDeltaC: FloatArray = FloatArray(capacity) { Float.NaN }
    val sampleCounts: IntArray = IntArray(capacity)
    val beforeAvgMicros: DoubleArray = DoubleArray(capacity) { Double.NaN }
    val afterAvgMicros: DoubleArray = DoubleArray(capacity) { Double.NaN }
    /** Bitmask: bit 0 = hasBefore, bit 1 = hasAfter, bit 2 = valid. */
    val flags: IntArray = IntArray(capacity)

    private val indexByPath = LinkedHashMap<String, Int>(capacity)

    var size: Int = 0
        private set

    fun indexOf(pathId: String): Int = indexByPath[pathId] ?: -1

    fun ensureRow(pathId: String, category: String): Int {
        indexByPath[pathId]?.let { return it }
        require(size < capacity) { "SoaBenchmarkTable capacity ($capacity) exceeded for $pathId" }
        val idx = size++
        pathIds[idx] = pathId
        categories[idx] = category
        indexByPath[pathId] = idx
        return idx
    }

    fun recordMeasurement(
        pathId: String,
        category: String,
        avgUs: Double,
        p50Us: Double,
        p95Us: Double,
        p99Us: Double,
        allocBytes: Long,
        gcCount: Int,
        samples: Int,
        startTempC: Float = Float.NaN,
        endTempC: Float = Float.NaN
    ): Int {
        val idx = ensureRow(pathId, category)
        avgMicros[idx] = avgUs
        p50Micros[idx] = p50Us
        p95Micros[idx] = p95Us
        p99Micros[idx] = p99Us
        allocBytesPerOp[idx] = allocBytes.coerceAtLeast(0L)
        gcCounts[idx] = if (gcCount < 0) -1 else gcCount
        sampleCounts[idx] = samples.coerceAtLeast(0)
        thermalStartC[idx] = startTempC
        thermalEndC[idx] = endTempC
        thermalDeltaC[idx] = if (startTempC.isFinite() && endTempC.isFinite()) endTempC - startTempC else Float.NaN
        flags[idx] = flags[idx] or FLAG_VALID
        return idx
    }

    fun recordBefore(pathId: String, avgUs: Double) {
        val idx = ensureRow(pathId, categoryOf(pathId))
        beforeAvgMicros[idx] = avgUs
        flags[idx] = flags[idx] or FLAG_HAS_BEFORE
    }

    fun recordAfter(pathId: String, avgUs: Double) {
        val idx = ensureRow(pathId, categoryOf(pathId))
        afterAvgMicros[idx] = avgUs
        flags[idx] = flags[idx] or FLAG_HAS_AFTER
    }

    /** Bulk SIMD-friendly speedup computation: `(before - after) / before * 100`. */
    fun computeBeforeAfterDeltaPct(outPct: DoubleArray): Int {
        val n = minOf(size, outPct.size)
        for (i in 0 until n) {
            val f = flags[i]
            val b = beforeAvgMicros[i]
            val a = afterAvgMicros[i]
            outPct[i] = if ((f and FLAG_HAS_BEFORE) != 0 && (f and FLAG_HAS_AFTER) != 0 && b > 0.0) {
                ((b - a) / b) * 100.0
            } else {
                Double.NaN
            }
        }
        return n
    }

    /** Bulk SIMD-friendly mean over valid rows. */
    fun computeMeanAvgMicros(): Double {
        var sum = 0.0
        var count = 0
        for (i in 0 until size) {
            if ((flags[i] and FLAG_VALID) != 0) {
                sum += avgMicros[i]
                count++
            }
        }
        return if (count > 0) sum / count else 0.0
    }

    /** Bulk sum of estimated allocation bytes across all measured rows. */
    fun computeTotalAllocBytesPerOp(): Long {
        var total = 0L
        for (i in 0 until size) {
            if ((flags[i] and FLAG_VALID) != 0) {
                total += allocBytesPerOp[i]
            }
        }
        return total
    }

    fun computeTotalGcEvents(): Int {
        var total = 0
        for (i in 0 until size) {
            if ((flags[i] and FLAG_VALID) != 0 && gcCounts[i] > 0) {
                total += gcCounts[i]
            }
        }
        return total
    }

    fun formatReport(): String = buildString {
        appendLine("=== Tessellate SoA Everything-Benchmark Report (rows=$size) ===")
        for (i in 0 until size) {
            val id = pathIds[i] ?: continue
            val cat = categories[i] ?: "General"
            val therm = if (thermalDeltaC[i].isFinite()) "${"%.2f".format(thermalDeltaC[i])}C" else "unavailable"
            val gcLabel = if (gcCounts[i] >= 0) gcCounts[i].toString() else GcCountProvider.UNAVAILABLE
            val ba = if ((flags[i] and FLAG_HAS_BEFORE) != 0 && (flags[i] and FLAG_HAS_AFTER) != 0 && beforeAvgMicros[i] > 0.0) {
                val pct = ((beforeAvgMicros[i] - afterAvgMicros[i]) / beforeAvgMicros[i]) * 100.0
                " before=${"%.1f".format(beforeAvgMicros[i])}us after=${"%.1f".format(afterAvgMicros[i])}us delta=${"%.1f".format(pct)}%"
            } else {
                ""
            }
            appendLine(
                "[$cat] $id avg=${"%.1f".format(avgMicros[i])}us p50=${"%.1f".format(p50Micros[i])}us " +
                    "p95=${"%.1f".format(p95Micros[i])}us p99=${"%.1f".format(p99Micros[i])}us " +
                    "alloc=${allocBytesPerOp[i]}B/op gc=$gcLabel thermDelta=$therm$ba"
            )
        }
    }

    private fun categoryOf(pathId: String): String =
        BenchmarkPathCatalog.ALL_PATHS.firstOrNull { it.id == pathId }?.category ?: "General"

    companion object {
        const val DEFAULT_CAPACITY: Int = 128
        const val FLAG_HAS_BEFORE: Int = 1
        const val FLAG_HAS_AFTER: Int = 2
        const val FLAG_VALID: Int = 4
    }
}

/**
 * Optional thermal probe returning temperature in Celsius (or `Float.NaN` if unavailable).
 */
fun interface ThermalSensorProbe {
    fun readTemperatureCelsius(): Float
}

/**
 * Platform-split GC-count provider for [SoaBenchmarkRunner].
 * Keeps `:core` free of desktop JVM `java.lang.management.*` classes unavailable on Android ART/R8.
 */
interface GcCountProvider {
    /** Cumulative GC collection count (`>= 0L`), or `-1L` if unavailable on this platform. */
    fun readGcCount(): Long

    fun readGcStatus(): String {
        val count = readGcCount()
        return if (count >= 0L) count.toString() else UNAVAILABLE
    }

    companion object {
        const val UNAVAILABLE: String = "unavailable"
        val UNAVAILABLE_PROVIDER: GcCountProvider = object : GcCountProvider {
            override fun readGcCount(): Long = -1L
        }
    }
}

/**
 * Zero-allocation-friendly benchmark measurement harness storing all results in a
 * [SoaBenchmarkTable] with per-path allocation delta, GC count delta, thermal delta,
 * and before/after recording (TDD-036 §3).
 */
object SoaBenchmarkRunner {

    @Volatile
    var defaultGcCountProvider: GcCountProvider = GcCountProvider.UNAVAILABLE_PROVIDER

    fun measurePath(
        table: SoaBenchmarkTable,
        pathId: String,
        category: String,
        iterations: Int = 32,
        warmupIterations: Int = 4,
        thermalProbe: ThermalSensorProbe? = null,
        gcCountProvider: GcCountProvider = defaultGcCountProvider,
        recordAsBefore: Boolean = false,
        recordAsAfter: Boolean = false,
        block: () -> Unit
    ): Int {
        val safeWarmup = warmupIterations.coerceIn(0, 64)
        val safeIters = iterations.coerceIn(1, MAX_ITERATIONS)
        val samplesUs = DoubleArray(safeIters)

        repeat(safeWarmup) { block() }

        val tempStart = thermalProbe?.readTemperatureCelsius() ?: Float.NaN
        val runtime = Runtime.getRuntime()
        val gcBefore = safeReadGcCount(gcCountProvider)
        val memBefore = (runtime.totalMemory() - runtime.freeMemory()).coerceAtLeast(0L)

        var sumUs = 0.0
        for (i in 0 until safeIters) {
            val t0 = System.nanoTime()
            block()
            val dtUs = (System.nanoTime() - t0) / 1000.0
            samplesUs[i] = dtUs
            sumUs += dtUs
        }

        val memAfter = (runtime.totalMemory() - runtime.freeMemory()).coerceAtLeast(0L)
        val gcAfter = safeReadGcCount(gcCountProvider)
        val tempEnd = thermalProbe?.readTemperatureCelsius() ?: Float.NaN

        samplesUs.sort()
        val avgUs = sumUs / safeIters
        val p50Us = percentileSorted(samplesUs, 0.50)
        val p95Us = percentileSorted(samplesUs, 0.95)
        val p99Us = percentileSorted(samplesUs, 0.99)
        val allocPerOp = ((memAfter - memBefore).coerceAtLeast(0L)) / safeIters.toLong()
        val gcDelta = if (gcBefore >= 0L && gcAfter >= gcBefore) (gcAfter - gcBefore).toInt() else -1

        val row = table.recordMeasurement(
            pathId = pathId,
            category = category,
            avgUs = avgUs,
            p50Us = p50Us,
            p95Us = p95Us,
            p99Us = p99Us,
            allocBytes = allocPerOp,
            gcCount = gcDelta,
            samples = safeIters,
            startTempC = tempStart,
            endTempC = tempEnd
        )
        if (recordAsBefore) table.recordBefore(pathId, avgUs)
        if (recordAsAfter) table.recordAfter(pathId, avgUs)
        return row
    }

    fun readGcCount(gcCountProvider: GcCountProvider = defaultGcCountProvider): Long =
        safeReadGcCount(gcCountProvider)

    fun readGcStatus(gcCountProvider: GcCountProvider = defaultGcCountProvider): String {
        val count = safeReadGcCount(gcCountProvider)
        return if (count >= 0L) count.toString() else GcCountProvider.UNAVAILABLE
    }

    private fun percentileSorted(sorted: DoubleArray, p: Double): Double {
        if (sorted.isEmpty()) return 0.0
        val idx = ((sorted.size - 1) * p).toInt().coerceIn(0, sorted.lastIndex)
        return sorted[idx]
    }

    private fun safeReadGcCount(gcCountProvider: GcCountProvider): Long = try {
        gcCountProvider.readGcCount()
    } catch (_: Throwable) {
        -1L
    }

    /** Computes recommended settings from a full [SoaBenchmarkTable] run (expanded set for TDD-036 §3). */
    fun buildExtendedRecommendations(
        table: SoaBenchmarkTable,
        availableRamMb: Int = 4096
    ): Map<String, String> {
        val meanUs = table.computeMeanAvgMicros()
        val totalGc = table.computeTotalGcEvents()
        val maxThermalDelta = computeMaxThermalDelta(table)
        val highLoad = meanUs > 2500.0 || totalGc >= 4 || (maxThermalDelta.isFinite() && maxThermalDelta >= 2.5f)
        val medLoad = !highLoad && (meanUs > 900.0 || availableRamMb < 3072)

        return linkedMapOf(
            "cloudTier" to when {
                highLoad -> "off"
                medLoad -> "flat"
                else -> "fancy"
            },
            "cloudDistanceChunks" to when {
                highLoad -> "12"
                medLoad -> "16"
                else -> "24"
            },
            "renderDistanceChunks" to when {
                highLoad -> "4"
                medLoad -> "6"
                else -> "8"
            },
            "distantViewEnabled" to if (highLoad) "false" else "true",
            "smoothLightingProfile" to when {
                highLoad -> "Basic"
                medLoad -> "Medium"
                else -> "Agony"
            },
            "fixedPhysicsSubstepsMax" to when {
                highLoad -> "6"
                medLoad -> "8"
                else -> "12"
            },
            "useNativeMemoryPooling" to if (totalGc > 0 || availableRamMb >= 2048) "true" else "false",
            "enableMipmapAnisotropy" to if (highLoad) "1" else "4"
        )
    }

    private fun computeMaxThermalDelta(table: SoaBenchmarkTable): Float {
        var maxDelta = Float.NaN
        for (i in 0 until table.size) {
            val d = table.thermalDeltaC[i]
            if (d.isFinite() && (!maxDelta.isFinite() || abs(d) > abs(maxDelta))) {
                maxDelta = d
            }
        }
        return maxDelta
    }

    const val MAX_ITERATIONS: Int = 1024
}
