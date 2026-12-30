package com.nitrous.tessellate.audio

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.exp

/**
 * Per-voice resampling interpolation quality (TDD-033.5 Part C2).
 *
 * Owner: Tessellate [AudioMixer] owns ALL resampling. Oboe handles output/stream management only.
 */
enum class ResamplingQuality(val wireName: String) {
    /** Default high-quality 4-point Catmull-Rom / cubic interpolation. */
    CUBIC("cubic"),

    /** Lightweight 2-point linear interpolation fallback under CPU pressure. */
    LINEAR("linear");

    companion object {
        fun fromWireName(raw: String?): ResamplingQuality? {
            if (raw.isNullOrBlank()) return null
            val clean = raw.trim().lowercase()
            return entries.firstOrNull { it.wireName == clean }
        }
    }
}

/**
 * Lightweight anti-aliasing low-pass filter, kept strictly SEPARATE from interpolation quality.
 *
 * Applied before decimation whenever downsampling a voice to a lower adaptive sample-rate tier
 * (e.g., `48 kHz -> 36 kHz / 24 kHz / 12 kHz`) to attenuate frequencies above the target Nyquist.
 */
class AntiAliasLowPassFilter {
    private var z1: Float = 0.0f
    private var z2: Float = 0.0f
    private var cachedAlpha: Float = 1.0f
    private var cachedCutoffHz: Float = -1.0f
    private var cachedSampleRateHz: Int = -1

    fun reset() {
        z1 = 0.0f
        z2 = 0.0f
    }

    /**
     * Returns true when anti-aliasing should run before decimation for [sourceSampleRateHz]
     * being processed at [targetTierRateHz].
     */
    fun isNeeded(sourceSampleRateHz: Int, targetTierRateHz: Int): Boolean {
        return targetTierRateHz > 0 && sourceSampleRateHz > targetTierRateHz
    }

    /**
     * Configures a cascaded 2-pole one-pole low-pass with cutoff slightly below the target Nyquist
     * frequency (`cutoffFactor * targetTierRateHz`, default `0.42`).
     */
    fun configureForTargetRate(
        sourceSampleRateHz: Int,
        targetTierRateHz: Int,
        cutoffFactor: Float = DEFAULT_NYQUIST_SAFETY_FACTOR
    ) {
        if (!isNeeded(sourceSampleRateHz, targetTierRateHz)) {
            cachedAlpha = 1.0f
            cachedCutoffHz = sourceSampleRateHz.toFloat()
            cachedSampleRateHz = sourceSampleRateHz
            return
        }
        val cutoffHz = (targetTierRateHz.toFloat() * cutoffFactor).coerceIn(200.0f, sourceSampleRateHz * 0.49f)
        if (cutoffHz == cachedCutoffHz && sourceSampleRateHz == cachedSampleRateHz) {
            return
        }
        // alpha = 1 - exp(-2 * pi * fc / fs)
        val omega = (-2.0 * PI * cutoffHz.toDouble() / sourceSampleRateHz.toDouble())
        cachedAlpha = (1.0 - exp(omega)).toFloat().coerceIn(0.01f, 1.0f)
        cachedCutoffHz = cutoffHz
        cachedSampleRateHz = sourceSampleRateHz
    }

    fun processSample(input: Float): Float {
        if (cachedAlpha >= 0.9999f) return input
        z1 += cachedAlpha * (input - z1)
        z2 += cachedAlpha * (z1 - z2)
        return z2
    }

    fun getCurrentCutoffHz(): Float = cachedCutoffHz

    fun getCurrentAlpha(): Float = cachedAlpha

    companion object {
        const val DEFAULT_NYQUIST_SAFETY_FACTOR = 0.42f
    }
}

/**
 * Callback-period-relative benchmark metrics (Appendix A1) for choosing [ResamplingQuality.CUBIC]
 * vs [ResamplingQuality.LINEAR] fallback under identical workloads.
 */
data class ResamplingBenchmarkStats(
    val quality: ResamplingQuality,
    val callbackPeriodNs: Long,
    val p95ElapsedNs: Long,
    val p99ElapsedNs: Long
) {
    val p95Ratio: Float
        get() = if (callbackPeriodNs > 0L) p95ElapsedNs.toFloat() / callbackPeriodNs.toFloat() else 0.0f

    val p99Ratio: Float
        get() = if (callbackPeriodNs > 0L) p99ElapsedNs.toFloat() / callbackPeriodNs.toFloat() else 0.0f

    fun exceedsFallbackThreshold(
        maxP95Ratio: Float = DEFAULT_LINEAR_FALLBACK_P95_RATIO,
        maxP99Ratio: Float = DEFAULT_LINEAR_FALLBACK_P99_RATIO
    ): Boolean = p95Ratio >= maxP95Ratio || p99Ratio >= maxP99Ratio

    companion object {
        const val DEFAULT_LINEAR_FALLBACK_P95_RATIO = 0.70f
        const val DEFAULT_LINEAR_FALLBACK_P99_RATIO = 0.85f

        fun fromSamples(
            quality: ResamplingQuality,
            callbackPeriodNs: Long,
            elapsedSamplesNs: LongArray
        ): ResamplingBenchmarkStats {
            if (elapsedSamplesNs.isEmpty()) {
                return ResamplingBenchmarkStats(quality, callbackPeriodNs, 0L, 0L)
            }
            val sorted = elapsedSamplesNs.sortedArray()
            val p95Idx = (ceil(sorted.size * 0.95).toInt() - 1).coerceIn(0, sorted.lastIndex)
            val p99Idx = (ceil(sorted.size * 0.99).toInt() - 1).coerceIn(0, sorted.lastIndex)
            return ResamplingBenchmarkStats(
                quality = quality,
                callbackPeriodNs = callbackPeriodNs,
                p95ElapsedNs = sorted[p95Idx],
                p99ElapsedNs = sorted[p99Idx]
            )
        }
    }
}

/**
 * Single-stage per-voice resampler owned by [AudioMixer] (TDD-033.5 Part C2).
 *
 * Resamples directly from `clip.sampleRate` to the device-negotiated stream sample rate
 * with zero double-resampling:
 * - Default: 4-point Catmull-Rom **cubic** interpolation.
 * - Fallback: 2-point **linear** interpolation.
 *
 * Anti-aliasing filtering is intentionally decoupled inside [AntiAliasLowPassFilter].
 */
class AudioResampler(
    @Volatile var defaultQuality: ResamplingQuality = ResamplingQuality.CUBIC
) {
    @Volatile
    var activeQuality: ResamplingQuality = defaultQuality
        private set

    fun selectQualityFromBenchmark(
        cubicStats: ResamplingBenchmarkStats,
        maxP95Ratio: Float = ResamplingBenchmarkStats.DEFAULT_LINEAR_FALLBACK_P95_RATIO,
        maxP99Ratio: Float = ResamplingBenchmarkStats.DEFAULT_LINEAR_FALLBACK_P99_RATIO
    ): ResamplingQuality {
        activeQuality = if (cubicStats.exceedsFallbackThreshold(maxP95Ratio, maxP99Ratio)) {
            ResamplingQuality.LINEAR
        } else {
            ResamplingQuality.CUBIC
        }
        return activeQuality
    }

    fun setQualityOverride(quality: ResamplingQuality) {
        activeQuality = quality
    }

    fun sampleChannel(
        src: FloatArray,
        clipFrames: Int,
        clipChannels: Int,
        channelOffset: Int,
        cursor: Double,
        looping: Boolean,
        quality: ResamplingQuality = activeQuality
    ): Float {
        if (clipFrames <= 0) return 0.0f
        val idx1 = cursor.toInt().coerceIn(0, clipFrames - 1)
        val frac = (cursor - idx1).toFloat().coerceIn(0.0f, 1.0f)

        return when (quality) {
            ResamplingQuality.LINEAR -> {
                val idx2 = nextIndex(idx1, clipFrames, looping)
                val y1 = src[idx1 * clipChannels + channelOffset]
                val y2 = src[idx2 * clipChannels + channelOffset]
                y1 + (y2 - y1) * frac
            }
            ResamplingQuality.CUBIC -> {
                val idx0 = prevIndex(idx1, clipFrames, looping)
                val idx2 = nextIndex(idx1, clipFrames, looping)
                val idx3 = nextIndex(idx2, clipFrames, looping)
                val y0 = src[idx0 * clipChannels + channelOffset]
                val y1 = src[idx1 * clipChannels + channelOffset]
                val y2 = src[idx2 * clipChannels + channelOffset]
                val y3 = src[idx3 * clipChannels + channelOffset]
                cubicInterpolate(y0, y1, y2, y3, frac)
            }
        }
    }

    /**
     * 4-point Catmull-Rom cubic interpolation between [y1] and [y2] at fraction [t] in `[0, 1]`.
     */
    fun cubicInterpolate(y0: Float, y1: Float, y2: Float, y3: Float, t: Float): Float {
        val a0 = -0.5f * y0 + 1.5f * y1 - 1.5f * y2 + 0.5f * y3
        val a1 = y0 - 2.5f * y1 + 2.0f * y2 - 0.5f * y3
        val a2 = -0.5f * y0 + 0.5f * y2
        val a3 = y1
        return ((a0 * t + a1) * t + a2) * t + a3
    }

    private fun prevIndex(idx: Int, clipFrames: Int, looping: Boolean): Int {
        return if (idx > 0) idx - 1 else if (looping) clipFrames - 1 else 0
    }

    private fun nextIndex(idx: Int, clipFrames: Int, looping: Boolean): Int {
        return if (idx + 1 < clipFrames) idx + 1 else if (looping) 0 else clipFrames - 1
    }
}
