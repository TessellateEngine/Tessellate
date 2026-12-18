package com.nitrous.tessellate.audio

import java.util.EnumMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

/**
 * Basic sample mixer for TDD-033.
 *
 * Reads active voices from [VoiceManager], sums all active voices into a preallocated slot
 * from [AudioBufferPool], and pushes the slot index into [AudioBufferQueue].
 *
 * TDD-033 scope: basic linear summing only. No ATC, no sum-mixing, no tiering,
 * and no adaptive sample rates (those belong to TDD-033.5).
 */
class AudioMixer(
    private val voiceManager: VoiceManager,
    private val bufferPool: AudioBufferPool,
    private val freeQueue: AudioBufferQueue,
    private val readyQueue: AudioBufferQueue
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
            blocksMixed.incrementAndGet()
            if (!readyQueue.offer(slotIdx)) {
                freeQueue.offer(slotIdx)
                return AudioBufferQueue.EMPTY
            }
            return slotIdx
        }

        val out = slot.data
        val mVol = masterVolume.coerceIn(0.0f, 1.0f)
        val listener = voiceManager.listenerPosition
        val lx = listener.x
        val ly = listener.y
        val lz = listener.z

        for (vIdx in 0 until scratchVoices.size) {
            val voice = scratchVoices[vIdx]
            if (!voice.isPlaying) continue
            val clip = voice.clip
            if (clip.frameCount <= 0 || clip.channels <= 0) {
                if (!voice.looping) {
                    voiceManager.markVoiceCompleted(voice.handle.id)
                }
                continue
            }

            val catVol = synchronized(categoryVolumes) { categoryVolumes[voice.category] ?: 1.0f }
            var gain = mVol * catVol * voice.volume.coerceIn(0.0f, 1.0f)

            val pos = voice.position
            if (pos != null) {
                val dx = pos.x - lx
                val dy = pos.y - ly
                val dz = pos.z - lz
                val dist = sqrt(dx * dx + dy * dy + dz * dz).toFloat()
                val maxDist = voice.maxDistance.coerceAtLeast(1.0f)
                val atten = (1.0f - (dist / maxDist)).coerceIn(0.0f, 1.0f)
                gain *= atten
            }

            val srcStep = voice.pitch.coerceIn(0.5f, 2.0f).toDouble() *
                (clip.sampleRate.toDouble() / streamSampleRate.toDouble())
            var cursor = voice.playbackCursorFrames
            val clipFrames = clip.frameCount
            val clipChannels = clip.channels
            val src = clip.samples

            if (gain <= 0.0f) {
                cursor += srcStep * safeFrames
                if (cursor >= clipFrames) {
                    if (voice.looping) {
                        cursor %= clipFrames
                    } else {
                        voiceManager.markVoiceCompleted(voice.handle.id)
                        continue
                    }
                }
                voice.playbackCursorFrames = cursor
                continue
            }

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
                val idx0 = cursor.toInt().coerceIn(0, clipFrames - 1)
                val idx1 = if (idx0 + 1 < clipFrames) idx0 + 1 else if (voice.looping) 0 else idx0
                val frac = (cursor - idx0).toFloat().coerceIn(0.0f, 1.0f)

                val sampleL0 = src[idx0 * clipChannels]
                val sampleL1 = src[idx1 * clipChannels]
                val sampleL = (sampleL0 + (sampleL1 - sampleL0) * frac) * gain

                val sampleR = if (clipChannels >= 2) {
                    val r0 = src[idx0 * clipChannels + 1]
                    val r1 = src[idx1 * clipChannels + 1]
                    (r0 + (r1 - r0) * frac) * gain
                } else {
                    sampleL
                }

                val outOffset = f * channels
                out[outOffset] += sampleL
                if (channels >= 2) {
                    out[outOffset + 1] += sampleR
                }
                cursor += srcStep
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

    fun getBlocksMixedCount(): Long = blocksMixed.get()
    fun getActiveFramesMixedCount(): Long = activeFramesMixed.get()
    fun getQueueDropCount(): Int = queueDropCount.get()
}
