package com.nitrous.tessellate.audio

import java.util.EnumMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Sample mixer integrating TDD-033.5 Part A spatial perception & ATC culling.
 *
 * Runs strictly on the mixer processing stage (`Tessellate-Audio` dispatcher), never inside
 * `OboeCallback`. Reads active voices from [VoiceManager], applies [SpatialAudioSystem]
 * distance/occlusion attenuation & stereo panning, evaluates [AtcSystem] culling with hysteresis,
 * and writes prepared PCM into a preallocated slot from [AudioBufferPool].
 */
class AudioMixer(
    private val voiceManager: VoiceManager,
    private val bufferPool: AudioBufferPool,
    private val freeQueue: AudioBufferQueue,
    private val readyQueue: AudioBufferQueue,
    val spatialAudioSystem: SpatialAudioSystem = SpatialAudioSystem(),
    val atcSystem: AtcSystem = AtcSystem(),
    val voiceTieringSystem: VoiceTieringSystem = VoiceTieringSystem(),
    val sumMixingSystem: SumMixingSystem = SumMixingSystem(),
    val adaptiveSampleRateSystem: AdaptiveSampleRateSystem = AdaptiveSampleRateSystem(),
    val resampler: AudioResampler = AudioResampler(),
    val mixerExtensions: MixerExtensionRegistry = MixerExtensionRegistry()
) {
    @Volatile
    var masterVolume: Float = 1.0f

    private val categoryVolumes = EnumMap<SoundCategory, Float>(SoundCategory::class.java).apply {
        for (cat in SoundCategory.entries) {
            put(cat, 1.0f)
        }
    }

    @Volatile
    var mixerConfig: MixerConfiguration = MixerConfiguration(
        channels = bufferPool.channels,
        bufferCount = bufferPool.slotCount
    )
        private set

    // Preallocated scratch list reused across mix blocks on the AudioDispatcher thread
    private val scratchVoices = ArrayList<ActiveVoice>(64)

    private val blocksMixed = AtomicLong(0L)
    private val activeFramesMixed = AtomicLong(0L)
    private val queueDropCount = AtomicInteger(0)
    private val atcCulledSkipCount = AtomicLong(0L)
    private val lastLogicalVoiceCount = AtomicInteger(0)
    private val lastEffectiveCallbackVoiceCount = AtomicInteger(0)
    private val lastSumMixedGroupCount = AtomicInteger(0)
    private val antiAliasFilteredVoiceCount = AtomicLong(0L)
    private val cubicSampleCount = AtomicLong(0L)
    private val linearSampleCount = AtomicLong(0L)
    private val midBufferTierTransitionCount = AtomicLong(0L)

    fun setCategoryVolume(category: SoundCategory, volume: Float) {
        synchronized(categoryVolumes) {
            categoryVolumes[category] = volume.coerceIn(0.0f, 1.0f)
        }
    }

    fun getCategoryVolume(category: SoundCategory): Float {
        synchronized(categoryVolumes) {
            return categoryVolumes[category] ?: 1.0f
        }
    }

    fun updateConfiguration(
        sampleRate: Int = mixerConfig.sampleRate,
        framesPerBuffer: Int = mixerConfig.framesPerBuffer,
        channels: Int = mixerConfig.channels,
        softClip: Boolean = mixerConfig.softClip
    ): MixerConfiguration {
        val safeChannels = channels.coerceIn(1, bufferPool.channels)
        val safeFrames = framesPerBuffer.coerceIn(16, bufferPool.maxFramesPerBuffer)
        val safeRate = sampleRate.coerceAtLeast(8000)
        val updated = mixerConfig.copy(
            sampleRate = safeRate,
            framesPerBuffer = safeFrames,
            channels = safeChannels,
            bufferCount = bufferPool.slotCount,
            softClip = softClip
        )
        mixerConfig = updated
        return updated
    }

    /**
     * Mixes one PCM block into a free [AudioBufferPool] slot and pushes its index into [readyQueue].
     * Returns the buffer index pushed, or [AudioBufferQueue.EMPTY] if no free slots are available.
     */
    fun mixNextBlock(
        streamSampleRate: Int = mixerConfig.sampleRate,
        framesPerBuffer: Int = mixerConfig.framesPerBuffer
    ): Int {
        val slotIdx = freeQueue.poll()
        if (slotIdx == AudioBufferQueue.EMPTY) {
            queueDropCount.incrementAndGet()
            return AudioBufferQueue.EMPTY
        }

        val safeFrames = framesPerBuffer.coerceIn(16, bufferPool.maxFramesPerBuffer)
        val channels = mixerConfig.channels.coerceIn(1, bufferPool.channels)
        val slot = bufferPool.slot(slotIdx)
        slot.clearUsed(safeFrames, channels)
        slot.sampleRate = streamSampleRate

        voiceManager.copyActiveVoicesInto(scratchVoices)
        if (scratchVoices.isEmpty()) {
            if (mixerExtensions.hasEnabledExtensions()) {
                mixerExtensions.processBlock(slot.data, safeFrames, channels, streamSampleRate)
            }
            blocksMixed.incrementAndGet()
            if (!readyQueue.offer(slotIdx)) {
                freeQueue.offer(slotIdx)
                return AudioBufferQueue.EMPTY
            }
            return slotIdx
        }

        val out = slot.data
        val mVol = masterVolume.coerceIn(0.0f, 1.0f)

        // Step A: Refresh spatial perception for all active voices
        for (vIdx in 0 until scratchVoices.size) {
            val voice = scratchVoices[vIdx]
            if (!voice.isPlaying) continue
            if (voice.clip.frameCount <= 0 || voice.clip.channels <= 0) {
                if (!voice.looping) {
                    voiceManager.markVoiceCompleted(voice.handle.id)
                }
                continue
            }
            val eval = spatialAudioSystem.evaluateSource(
                sourcePos = voice.position,
                vOriginal = voice.volume,
                maxDistance = voice.maxDistance,
                sampleRateTier = voice.sampleRateTier
            )
            voice.distanceAttenuation = eval.distanceAttenuation
            voice.occlusionAttenuation = eval.occlusionAttenuation
            voice.vEffective = eval.vEffective
            voice.stereoPan = eval.pan
            voice.reverbZone = eval.reverbZone
        }

        // Step B: Locked allocation order (CULL -> STEAL -> DEGRADE -> PROTECT)
        voiceTieringSystem.runAllocationPass(
            voices = scratchVoices,
            voiceBudget = voiceManager.voiceBudget,
            atcSystem = atcSystem,
            onStealVoice = { victim -> voiceManager.markVoiceCompleted(victim.handle.id) }
        )

        // Step B.5: Safe mixer-boundary adaptive sample-rate tier transitions (NEVER mid-buffer)
        // Consumes V_effective; NEVER modifies V_original or V_effective. Music stays fixed at 48 kHz.
        val atcGloballyEnabled = atcSystem.isEnabled()
        for (vIdx in 0 until scratchVoices.size) {
            val voice = scratchVoices[vIdx]
            if (!voice.isPlaying) continue
            val tier = adaptiveSampleRateSystem.updateAtSafeMixerBoundary(voice)
            val protectedOverride = (voice.atcOverrideMode == AtcOverrideMode.PROTECTED)
            if (atcGloballyEnabled && !protectedOverride && !voice.isMusic && tier == SampleRateTier.CULLED) {
                voice.isCulledByAtc = true
            }
        }

        // Advance cursors for culled voices so they stay synchronized while remaining registered
        for (vIdx in 0 until scratchVoices.size) {
            val voice = scratchVoices[vIdx]
            if (!voice.isPlaying || !voice.isCulledByAtc) continue
            atcCulledSkipCount.incrementAndGet()
            advanceVoiceCursor(voice, streamSampleRate, safeFrames)
        }

        // Step C: Sum-mixing plan (three-part trigger + dynamic centroid approximation)
        val plan = sumMixingSystem.buildPlan(
            voices = scratchVoices,
            listenerPos = spatialAudioSystem.listenerState.position
        )
        lastLogicalVoiceCount.set(plan.totalLogicalVoices)
        lastEffectiveCallbackVoiceCount.set(plan.effectiveCallbackVoices)
        var collapsedGroups = 0

        val activeResamplingQuality = resampler.activeQuality

        // Mix individual voices
        for (vIdx in 0 until plan.individualVoices.size) {
            val voice = plan.individualVoices[vIdx]
            if (!voice.isPlaying) continue
            val catVol = synchronized(categoryVolumes) { categoryVolumes[voice.category] ?: 1.0f }
            val gain = mVol * catVol * voice.vEffective * voice.boost.coerceAtLeast(0.0f)
            // Capture tier snapshot once per voice per block -> guarantees zero mid-buffer transitions
            val lockedBlockTier = if (voice.isMusic || voice.genre == SoundGenre.MUSIC) {
                SampleRateTier.TIER_48K
            } else {
                voice.activeSampleRateTier
            }
            mixSingleVoice(
                voice = voice,
                out = out,
                safeFrames = safeFrames,
                channels = channels,
                streamSampleRate = streamSampleRate,
                gain = gain,
                pan = voice.stereoPan,
                lockedBlockTier = lockedBlockTier,
                quality = activeResamplingQuality
            )
        }

        // Mix centroid-collapsed sum-mixed groups as ONE effective voice per group
        for (gIdx in 0 until plan.sumMixedGroups.size) {
            val group = plan.sumMixedGroups[gIdx]
            if (!group.usesCentroidApproximation) continue
            collapsedGroups++
            val rep = group.representative
            val centroidEval = spatialAudioSystem.evaluateSource(
                sourcePos = group.centroid,
                vOriginal = group.combinedEffectiveVolume,
                maxDistance = rep.maxDistance,
                sampleRateTier = rep.sampleRateTier
            )
            val catVol = synchronized(categoryVolumes) { categoryVolumes[rep.category] ?: 1.0f }
            val gain = mVol * catVol * group.combinedEffectiveVolume * rep.boost.coerceAtLeast(0.0f)
            val lockedBlockTier = if (rep.isMusic || rep.genre == SoundGenre.MUSIC) {
                SampleRateTier.TIER_48K
            } else {
                rep.activeSampleRateTier
            }
            mixSingleVoice(
                voice = rep,
                out = out,
                safeFrames = safeFrames,
                channels = channels,
                streamSampleRate = streamSampleRate,
                gain = gain,
                pan = centroidEval.pan,
                lockedBlockTier = lockedBlockTier,
                quality = activeResamplingQuality
            )
            // Keep non-representative group members' cursors synchronized
            for (m in group.members) {
                if (m.handle.id != rep.handle.id && m.isPlaying) {
                    advanceVoiceCursor(m, streamSampleRate, safeFrames)
                }
            }
        }
        lastSumMixedGroupCount.set(collapsedGroups)

        // Step D (TDD-033.5 Part E2 Tier 3): Run mixer extensions on the prepared PCM block.
        // Strictly executes on the mixer processing thread (never inside OboeCallback).
        if (mixerExtensions.hasEnabledExtensions()) {
            mixerExtensions.processBlock(out, safeFrames, channels, streamSampleRate)
        }

        if (mixerConfig.softClip) {
            val totalSamples = safeFrames * channels
            for (i in 0 until totalSamples) {
                val s = out[i]
                if (s > 1.0f) out[i] = 1.0f else if (s < -1.0f) out[i] = -1.0f
            }
        }

        blocksMixed.incrementAndGet()
        activeFramesMixed.addAndGet(safeFrames.toLong())

        if (!readyQueue.offer(slotIdx)) {
            freeQueue.offer(slotIdx)
            return AudioBufferQueue.EMPTY
        }
        return slotIdx
    }

    private fun advanceVoiceCursor(voice: ActiveVoice, streamSampleRate: Int, safeFrames: Int) {
        val clipFrames = voice.clip.frameCount
        if (clipFrames <= 0) return
        val srcStep = voice.pitch.coerceIn(0.5f, 2.0f).toDouble() *
            (voice.clip.sampleRate.toDouble() / streamSampleRate.toDouble())
        var cursor = voice.playbackCursorFrames + srcStep * safeFrames
        if (cursor >= clipFrames) {
            if (voice.looping) {
                cursor %= clipFrames
                voice.playbackCursorFrames = cursor
            } else {
                voiceManager.markVoiceCompleted(voice.handle.id)
            }
        } else {
            voice.playbackCursorFrames = cursor
        }
    }

    private fun mixSingleVoice(
        voice: ActiveVoice,
        out: FloatArray,
        safeFrames: Int,
        channels: Int,
        streamSampleRate: Int,
        gain: Float,
        pan: Float,
        lockedBlockTier: SampleRateTier,
        quality: ResamplingQuality
    ) {
        val clip = voice.clip
        val clipFrames = clip.frameCount
        val clipChannels = clip.channels
        if (clipFrames <= 0 || clipChannels <= 0) return

        if (gain <= 0.0f) {
            advanceVoiceCursor(voice, streamSampleRate, safeFrames)
            return
        }

        // Single-stage direct resample from clip.sampleRate -> streamSampleRate (no double-resampling).
        val srcStep = voice.pitch.coerceIn(0.5f, 2.0f).toDouble() *
            (clip.sampleRate.toDouble() / streamSampleRate.toDouble())
        var cursor = voice.playbackCursorFrames
        val src = clip.samples

        // Separate anti-aliasing low-pass filter engaged BEFORE decimation whenever downsampling tier < clip rate
        val targetTierHz = if (lockedBlockTier.isPlayable) lockedBlockTier.sampleRateHz else streamSampleRate
        val applyAntiAlias = voice.antiAliasFilterL.isNeeded(clip.sampleRate, targetTierHz)
        if (applyAntiAlias) {
            voice.antiAliasFilterL.configureForTargetRate(clip.sampleRate, targetTierHz)
            voice.antiAliasFilterR.configureForTargetRate(clip.sampleRate, targetTierHz)
            antiAliasFilteredVoiceCount.incrementAndGet()
        }

        // Equal-power stereo panning from dot-product pan in [-1.0, +1.0]
        val (gainL, gainR) = if (channels >= 2) {
            val clampedPan = pan.coerceIn(-1.0f, 1.0f)
            val angle = ((clampedPan + 1.0f) * 0.25f * PI.toFloat()).toDouble()
            val panL = cos(angle).toFloat()
            val panR = sin(angle).toFloat()
            Pair(gain * panL, gain * panR)
        } else {
            Pair(gain, gain)
        }

        var samplesProcessed = 0L
        for (f in 0 until safeFrames) {
            val frameInt = cursor.toInt()
            if (frameInt >= clipFrames) {
                if (voice.looping) {
                    cursor %= clipFrames
                } else {
                    voiceManager.markVoiceCompleted(voice.handle.id)
                    break
                }
            }

            val interpL = resampler.sampleChannel(
                src = src,
                clipFrames = clipFrames,
                clipChannels = clipChannels,
                channelOffset = 0,
                cursor = cursor,
                looping = voice.looping,
                quality = quality
            )
            val rawL = if (applyAntiAlias) voice.antiAliasFilterL.processSample(interpL) else interpL

            val rawR = if (clipChannels >= 2) {
                val interpR = resampler.sampleChannel(
                    src = src,
                    clipFrames = clipFrames,
                    clipChannels = clipChannels,
                    channelOffset = 1,
                    cursor = cursor,
                    looping = voice.looping,
                    quality = quality
                )
                if (applyAntiAlias) voice.antiAliasFilterR.processSample(interpR) else interpR
            } else {
                rawL
            }

            val outOffset = f * channels
            if (channels >= 2) {
                out[outOffset] += rawL * gainL
                out[outOffset + 1] += rawR * gainR
            } else {
                out[outOffset] += (rawL + rawR) * 0.5f * gain
            }
            cursor += srcStep
            samplesProcessed++
        }

        if (quality == ResamplingQuality.CUBIC) {
            cubicSampleCount.addAndGet(samplesProcessed)
        } else {
            linearSampleCount.addAndGet(samplesProcessed)
        }

        if (voice.isPlaying) {
            if (cursor >= clipFrames) {
                if (voice.looping) {
                    cursor %= clipFrames
                    voice.playbackCursorFrames = cursor
                } else {
                    voiceManager.markVoiceCompleted(voice.handle.id)
                }
            } else {
                voice.playbackCursorFrames = cursor
            }
        }
    }

    fun getBlocksMixedCount(): Long = blocksMixed.get()
    fun getActiveFramesMixedCount(): Long = activeFramesMixed.get()
    fun getQueueDropCount(): Int = queueDropCount.get()
    fun getAtcCulledSkipCount(): Long = atcCulledSkipCount.get()
    fun getLastLogicalVoiceCount(): Int = lastLogicalVoiceCount.get()
    fun getLastEffectiveCallbackVoiceCount(): Int = lastEffectiveCallbackVoiceCount.get()
    fun getLastSumMixedGroupCount(): Int = lastSumMixedGroupCount.get()
    fun getAntiAliasFilteredVoiceCount(): Long = antiAliasFilteredVoiceCount.get()
    fun getCubicSampleCount(): Long = cubicSampleCount.get()
    fun getLinearSampleCount(): Long = linearSampleCount.get()
    fun getMidBufferTierTransitionCount(): Long = midBufferTierTransitionCount.get()
}
