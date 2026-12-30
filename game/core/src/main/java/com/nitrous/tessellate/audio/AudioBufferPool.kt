package com.nitrous.tessellate.audio

/**
 * Single preallocated PCM slot inside [AudioBufferPool].
 * Only primitive metadata is updated per block; [data] is never reallocated during playback.
 */
class AudioBufferSlot(
    val index: Int,
    val capacityFrames: Int,
    val channels: Int
) {
    val data: FloatArray = FloatArray(capacityFrames * channels)

    @Volatile
    var frameCount: Int = 0

    @Volatile
    var activeChannels: Int = channels

    @Volatile
    var sampleRate: Int = 48000

    fun clearUsed(frames: Int, channelCount: Int) {
        val total = (frames * channelCount).coerceAtMost(data.size)
        data.fill(0f, 0, total)
        frameCount = frames
        activeChannels = channelCount
    }
}

/**
 * Preallocated pool of reusable PCM blocks so neither [AudioMixer] nor the real-time audio callback
 * performs heap allocations on hot audio paths.
 */
class AudioBufferPool(
    val slotCount: Int = DEFAULT_SLOT_COUNT,
    val maxFramesPerBuffer: Int = DEFAULT_MAX_FRAMES_PER_BUFFER,
    val channels: Int = DEFAULT_CHANNELS
) {
    init {
        require(slotCount >= 2) { "AudioBufferPool requires at least 2 slots" }
        require(maxFramesPerBuffer >= 16) { "maxFramesPerBuffer must be >= 16" }
        require(channels in 1..2) { "channels must be 1 or 2" }
    }

    private val slots: Array<AudioBufferSlot> = Array(slotCount) { idx ->
        AudioBufferSlot(
            index = idx,
            capacityFrames = maxFramesPerBuffer,
            channels = channels
        )
    }

    fun slot(index: Int): AudioBufferSlot = slots[index]

    fun seedFreeQueue(freeQueue: AudioBufferQueue) {
        freeQueue.clear()
        for (i in 0 until slotCount) {
            freeQueue.offer(i)
        }
    }

    companion object {
        const val DEFAULT_SLOT_COUNT = 8
        const val DEFAULT_MAX_FRAMES_PER_BUFFER = 4096
        const val DEFAULT_CHANNELS = 2
    }
}
