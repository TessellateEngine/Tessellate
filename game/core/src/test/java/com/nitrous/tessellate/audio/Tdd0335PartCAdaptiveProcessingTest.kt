// Total tests in this file: 11
package com.nitrous.tessellate.audio

import com.nitrous.tessellate.math.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure JVM verification suite for TDD-033.5 Part C — Adaptive Processing Layer:
 * - C1: Adaptive sample rates (boundaries 26/25/15/14/5/4/3, rounding, asymmetric hysteresis,
 *   safe mixer-boundary transitions, performance mode, V_effective immutability, Music 48 kHz)
 * - C2: Single-stage resampling (cubic default, linear fallback via callback-period-relative stats,
 *   separate anti-alias low-pass filter before decimation, perceptual exclusion hook)
 */
class Tdd0335PartCAdaptiveProcessingTest {

    private fun testClip(sampleRate: Int = 48000, freqHz: Double = 440.0): AudioClipData =
        WavSoundDecoder.generateSine(frequencyHz = freqHz, durationSeconds = 0.25, sampleRate = sampleRate)

    private fun makeVoice(
        id: Long,
        vEffective: Float = 1.0f,
        vOriginal: Float = 1.0f,
        isMusic: Boolean = false,
        genre: SoundGenre = if (isMusic) SoundGenre.MUSIC else SoundGenre.SFX_FALLBACK,
        category: SoundCategory = if (isMusic) SoundCategory.MUSIC else SoundCategory.SFX,
        clip: AudioClipData = testClip()
    ): ActiveVoice {
        return ActiveVoice(
            handle = SoundHandle(id, "test_mod"),
            soundId = if (isMusic) "music:theme" else "sfx:tone",
            file = "builtin://sine",
            category = category,
            clip = clip,
            maxDistance = 64.0f,
            isMusic = isMusic,
            initialPosition = if (isMusic) null else Vec3(1.0, 0.0, 0.0),
            initialVolume = vOriginal,
            initialPitch = 1.0f,
            initialLooping = true,
            genre = genre
        ).apply {
            this.vEffective = vEffective
        }
    }

    private fun rmsOf(samples: FloatArray, skipInitial: Int = 0): Float {
        var sumSq = 0.0
        var count = 0
        for (i in skipInitial until samples.size) {
            sumSq += (samples[i] * samples[i]).toDouble()
            count++
        }
        return if (count > 0) sqrt(sumSq / count).toFloat() else 0.0f
    }

    // =========================================================================
    // C1 — Adaptive Sample Rates, Rounding & Asymmetric Hysteresis
    // =========================================================================

    @Test
    fun `adaptive sample rate tiers match locked boundaries 26 25 15 14 5 4 and 3 percent`() {
        val sys = AdaptiveSampleRateSystem()
        assertEquals(SampleRateTier.TIER_48K, sys.selectContiguousTier(1.00f))
        assertEquals(SampleRateTier.TIER_48K, sys.selectContiguousTier(0.26f))
        assertEquals(SampleRateTier.TIER_36K, sys.selectContiguousTier(0.25f))
        assertEquals(SampleRateTier.TIER_36K, sys.selectContiguousTier(0.15f))
        assertEquals(SampleRateTier.TIER_24K, sys.selectContiguousTier(0.14f))
        assertEquals(SampleRateTier.TIER_24K, sys.selectContiguousTier(0.05f))
        assertEquals(SampleRateTier.TIER_12K, sys.selectContiguousTier(0.04f))
        assertEquals(SampleRateTier.TIER_12K, sys.selectContiguousTier(0.03f))
        assertEquals(SampleRateTier.CULLED, sys.selectContiguousTier(0.029f))
        assertEquals(SampleRateTier.CULLED, sys.selectContiguousTier(0.0f))
    }

    @Test
    fun `rounding rounds down at upper boundaries and up at lower boundaries`() {
        val sys = AdaptiveSampleRateSystem()
        // Upper boundary rounds down: 25.1% -> 25% -> 36 kHz
        assertEquals(SampleRateTier.TIER_36K, sys.selectContiguousTier(0.251f))
        assertEquals(SampleRateTier.TIER_36K, sys.selectContiguousTier(0.259f))
        assertEquals(SampleRateTier.TIER_24K, sys.selectContiguousTier(0.149f))
        assertEquals(SampleRateTier.TIER_12K, sys.selectContiguousTier(0.049f))

        // Lower boundary rounds up: 3.5% -> 4% -> 12 kHz
        assertEquals(SampleRateTier.TIER_12K, sys.selectContiguousTier(0.035f))
        assertEquals(SampleRateTier.TIER_12K, sys.selectContiguousTier(0.031f))
    }

    @Test
    fun `asymmetric hysteresis enforces down 25 up 27 down 15 up 17 down 5 up 6 down 3 up 4`() {
        val sys = AdaptiveSampleRateSystem()

        // 48 / 36 boundary
        assertEquals(SampleRateTier.TIER_48K, sys.selectNextTier(SampleRateTier.TIER_48K, 0.25f))
        assertEquals(SampleRateTier.TIER_36K, sys.selectNextTier(SampleRateTier.TIER_48K, 0.249f))
        assertEquals(SampleRateTier.TIER_36K, sys.selectNextTier(SampleRateTier.TIER_36K, 0.26f))
        assertEquals(SampleRateTier.TIER_36K, sys.selectNextTier(SampleRateTier.TIER_36K, 0.27f))
        assertEquals(SampleRateTier.TIER_48K, sys.selectNextTier(SampleRateTier.TIER_36K, 0.271f))

        // 36 / 24 boundary
        assertEquals(SampleRateTier.TIER_36K, sys.selectNextTier(SampleRateTier.TIER_36K, 0.15f))
        assertEquals(SampleRateTier.TIER_24K, sys.selectNextTier(SampleRateTier.TIER_36K, 0.149f))
        assertEquals(SampleRateTier.TIER_24K, sys.selectNextTier(SampleRateTier.TIER_24K, 0.165f))
        assertEquals(SampleRateTier.TIER_36K, sys.selectNextTier(SampleRateTier.TIER_24K, 0.171f))

        // 24 / 12 boundary
        assertEquals(SampleRateTier.TIER_24K, sys.selectNextTier(SampleRateTier.TIER_24K, 0.05f))
        assertEquals(SampleRateTier.TIER_12K, sys.selectNextTier(SampleRateTier.TIER_24K, 0.049f))
        assertEquals(SampleRateTier.TIER_12K, sys.selectNextTier(SampleRateTier.TIER_12K, 0.055f))
        assertEquals(SampleRateTier.TIER_24K, sys.selectNextTier(SampleRateTier.TIER_12K, 0.061f))

        // 12 / cull boundary
        assertEquals(SampleRateTier.TIER_12K, sys.selectNextTier(SampleRateTier.TIER_12K, 0.03f))
        assertEquals(SampleRateTier.CULLED, sys.selectNextTier(SampleRateTier.TIER_12K, 0.029f))
        assertEquals(SampleRateTier.CULLED, sys.selectNextTier(SampleRateTier.CULLED, 0.035f))
        assertEquals(SampleRateTier.TIER_12K, sys.selectNextTier(SampleRateTier.CULLED, 0.041f))
    }

    @Test
    fun `performance mode holds previous tier until crossing strictly into known band`() {
        val sys = AdaptiveSampleRateSystem(performanceMode = true)
        assertEquals(SampleRateTier.TIER_36K, sys.selectNextTier(SampleRateTier.TIER_36K, 0.265f))
        assertEquals(SampleRateTier.TIER_48K, sys.selectNextTier(SampleRateTier.TIER_36K, 0.275f))
        assertEquals(SampleRateTier.TIER_48K, sys.selectNextTier(SampleRateTier.TIER_48K, 0.25f))
        assertEquals(SampleRateTier.TIER_36K, sys.selectNextTier(SampleRateTier.TIER_48K, 0.24f))
    }

    @Test
    fun `tier transitions apply only at safe mixer block boundaries never mid-buffer`() {
        val sys = AdaptiveSampleRateSystem()
        val voice = makeVoice(1L, vEffective = 0.80f)
        assertEquals(SampleRateTier.TIER_48K, sys.updateAtSafeMixerBoundary(voice))

        // Drop vEffective and stage transition — previous tier MUST remain active until commit!
        voice.vEffective = 0.12f
        val staged = sys.stageVoiceTransition(voice)
        assertEquals(SampleRateTier.TIER_24K, staged)
        assertEquals(SampleRateTier.TIER_48K, voice.activeSampleRateTier) // held until boundary!
        assertEquals(SampleRateTier.TIER_24K, voice.pendingSampleRateTier)

        // Commit at safe mixer boundary applies new tier atomically
        assertTrue(sys.commitPendingTransition(voice))
        assertEquals(SampleRateTier.TIER_24K, voice.activeSampleRateTier)
        assertEquals(SampleRateTier.TIER_24K.tierIndex, voice.sampleRateTier)
        assertEquals(1L, sys.safeBoundaryTransitionCount)

        // Mixer never performs mid-buffer transitions
        val vm = VoiceManager()
        val pool = AudioBufferPool(slotCount = 4, maxFramesPerBuffer = 256, channels = 2)
        val freeQ = AudioBufferQueue(4)
        val readyQ = AudioBufferQueue(4)
        pool.seedFreeQueue(freeQ)
        val mixer = AudioMixer(vm, pool, freeQ, readyQ, adaptiveSampleRateSystem = sys)
        vm.spawnVoice(
            event = SoundEvent("t:safe", "sine.wav", Vec3(1.0, 0.0, 0.0), 0.8f, 1.0f, true, SoundCategory.SFX),
            ownerModId = "m1",
            clip = testClip()
        )
        assertTrue(mixer.mixNextBlock(48000, 128) >= 0)
        assertEquals(0L, mixer.getMidBufferTierTransitionCount())
    }

    @Test
    fun `selector consumes vEffective without modifying vOriginal or vEffective`() {
        val sys = AdaptiveSampleRateSystem()
        val voice = makeVoice(1L, vOriginal = 0.87f, vEffective = 0.12f)
        val tier = sys.updateAtSafeMixerBoundary(voice)
        assertEquals(SampleRateTier.TIER_24K, tier)
        assertEquals(0.87f, voice.volume, 1e-6f)
        assertEquals(0.12f, voice.vEffective, 1e-6f)
    }

    // =========================================================================
    // C2 — Resampling, Anti-Aliasing & Music Exemption
    // =========================================================================

    @Test
    fun `resampler defaults to cubic interpolation and falls back to linear via benchmark stats`() {
        val resampler = AudioResampler()
        assertEquals(ResamplingQuality.CUBIC, resampler.defaultQuality)
        assertEquals(ResamplingQuality.CUBIC, resampler.activeQuality)

        // Verify cubic differs cleanly from linear on curved waveform (4-point Catmull-Rom)
        val src = floatArrayOf(0.0f, 0.5f, 1.0f, 0.5f, 0.0f, -0.5f)
        val cubicSample = resampler.sampleChannel(src, src.size, 1, 0, 2.5, looping = true, quality = ResamplingQuality.CUBIC)
        val linearSample = resampler.sampleChannel(src, src.size, 1, 0, 2.5, looping = true, quality = ResamplingQuality.LINEAR)
        assertEquals(0.75f, linearSample, 1e-4f)
        assertTrue("Cubic interpolation ($cubicSample) should overshoot convex peak smoothly", cubicSample > linearSample)

        // Callback-period-relative benchmark stats (48 kHz / 480 frames = 10ms period = 10_000_000 ns)
        val periodNs = 10_000_000L
        val fastSamples = LongArray(100) { 2_000_000L } // 20% of period -> keep CUBIC
        val fastStats = ResamplingBenchmarkStats.fromSamples(ResamplingQuality.CUBIC, periodNs, fastSamples)
        assertEquals(ResamplingQuality.CUBIC, resampler.selectQualityFromBenchmark(fastStats))

        val slowSamples = LongArray(100) { 7_500_000L } // 75% of period (>= 65% p95) -> fallback LINEAR
        val slowStats = ResamplingBenchmarkStats.fromSamples(ResamplingQuality.CUBIC, periodNs, slowSamples)
        assertEquals(ResamplingQuality.LINEAR, resampler.selectQualityFromBenchmark(slowStats))
    }

    @Test
    fun `anti-alias low-pass filter runs separately and strongly attenuates frequencies above target Nyquist`() {
        val filterLow = AntiAliasLowPassFilter()
        val filterHigh = AntiAliasLowPassFilter()
        assertFalse(filterLow.isNeeded(sourceSampleRateHz = 48000, targetTierRateHz = 48000))
        assertTrue(filterLow.isNeeded(sourceSampleRateHz = 48000, targetTierRateHz = 12000))

        filterLow.configureForTargetRate(sourceSampleRateHz = 48000, targetTierRateHz = 12000)
        filterHigh.configureForTargetRate(sourceSampleRateHz = 48000, targetTierRateHz = 12000)

        val frames = 1024
        val lowOut = FloatArray(frames) // 1 kHz (well below 6 kHz Nyquist)
        val highOut = FloatArray(frames) // 14 kHz (well above 6 kHz Nyquist -> must be attenuated!)
        for (i in 0 until frames) {
            val sLow = sin(2.0 * PI * 1000.0 * i / 48000.0).toFloat()
            val sHigh = sin(2.0 * PI * 14000.0 * i / 48000.0).toFloat()
            lowOut[i] = filterLow.processSample(sLow)
            highOut[i] = filterHigh.processSample(sHigh)
        }
        val lowRms = rmsOf(lowOut, skipInitial = 128)
        val highRms = rmsOf(highOut, skipInitial = 128)
        assertTrue(
            "Anti-alias filter must strongly attenuate 14 kHz ($highRms) relative to 1 kHz ($lowRms) for 12 kHz tier",
            highRms < lowRms * 0.25f
        )
    }

    @Test
    fun `AudioMixer resamples in a single stage with zero double-resampling and keeps Oboe output-only`() {
        val vm = VoiceManager()
        val pool = AudioBufferPool(slotCount = 4, maxFramesPerBuffer = 256, channels = 2)
        val freeQ = AudioBufferQueue(4)
        val readyQ = AudioBufferQueue(4)
        pool.seedFreeQueue(freeQ)
        val mixer = AudioMixer(vm, pool, freeQ, readyQ)
        mixer.atcSystem.setEnabled(false)

        // Play a 48 kHz clip at vEffective ~ 0.12 (24 kHz adaptive tier) on a 44.1 kHz negotiated stream
        val h = vm.spawnVoice(
            event = SoundEvent("t:aa", "sine.wav", Vec3(1.0, 0.0, 0.0), 0.12f, 1.0f, true, SoundCategory.SFX),
            ownerModId = "m1",
            clip = testClip(sampleRate = 48000)
        )
        val slotIdx = mixer.mixNextBlock(streamSampleRate = 44100, framesPerBuffer = 128)
        assertTrue(slotIdx >= 0)
        val voice = vm.getVoice(h.id)!!
        assertEquals(SampleRateTier.TIER_24K, voice.activeSampleRateTier)
        assertEquals(128L, mixer.getCubicSampleCount())
        assertEquals(0L, mixer.getLinearSampleCount())
        assertTrue("Anti-alias filter must engage for 48k -> 24k tier", mixer.getAntiAliasFilteredVoiceCount() >= 1L)
        assertEquals(44100, pool.slot(slotIdx).sampleRate) // Single-stage output matches hardware rate

        // Switch to linear fallback and verify linear counter advances
        mixer.resampler.setQualityOverride(ResamplingQuality.LINEAR)
        val slot2 = mixer.mixNextBlock(streamSampleRate = 44100, framesPerBuffer = 128)
        assertTrue(slot2 >= 0)
        assertEquals(128L, mixer.getLinearSampleCount())
    }

    @Test
    fun `music stays fixed at 48 kHz regardless of low effective volume`() {
        val sys = AdaptiveSampleRateSystem()
        val musicVoice = makeVoice(
            id = 1L,
            vOriginal = 0.02f,
            vEffective = 0.01f, // below 3% cull threshold for ordinary SFX
            isMusic = true,
            genre = SoundGenre.MUSIC,
            category = SoundCategory.MUSIC
        )
        assertEquals(SampleRateTier.TIER_48K, sys.updateAtSafeMixerBoundary(musicVoice))
        assertEquals(SampleRateTier.TIER_48K, sys.selectNextTier(SampleRateTier.TIER_12K, 0.01f, isMusic = true, genre = SoundGenre.MUSIC))
    }

    @Test
    fun `genre exclusion from lowest 12 kHz tier floors perceptual categories at 24 kHz`() {
        val sys = AdaptiveSampleRateSystem()
        val speechVoice = makeVoice(id = 1L, vEffective = 0.04f, genre = SoundGenre.VOICE, category = SoundCategory.VOICE)
        // Before exclusion: 4% selects 12 kHz tier
        assertEquals(SampleRateTier.TIER_12K, sys.updateAtSafeMixerBoundary(speechVoice))

        // After perceptual test flags VOICE as losing unacceptable detail -> floored at 24 kHz
        sys.setGenreExcludedFromLowestTier(SoundGenre.VOICE, true)
        speechVoice.vEffective = 0.04f
        assertEquals(SampleRateTier.TIER_24K, sys.updateAtSafeMixerBoundary(speechVoice))
    }

    companion object {
        private val SoundGenre.Companion.SFX_FALLBACK: SoundGenre get() = SoundGenre.OTHER
    }
}
