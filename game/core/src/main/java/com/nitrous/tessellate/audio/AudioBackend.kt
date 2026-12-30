package com.nitrous.tessellate.audio

/**
 * Platform-independent audio backend contract for Tessellate (`:core`).
 */
interface AudioBackend {
    fun initialize()
    fun playSound(event: SoundEvent): SoundHandle
    fun stopSound(handle: SoundHandle)
    fun stopAll()
    fun setMasterVolume(volume: Float)
    fun getMasterVolume(): Float
    fun getAudioCapabilities(): AudioCapabilities
    fun release()
}

/**
 * Optional capability implemented by real-time mixed backends (such as [OboeAudioFramework])
 * so [AudioManager] can wire its shared [VoiceManager], [AudioBufferPool], and [AudioBufferQueue]s
 * directly into the backend's callback without duplicating mixer loops.
 */
interface MixableAudioBackend : AudioBackend {
    fun attachPipeline(
        voiceManager: VoiceManager,
        bufferPool: AudioBufferPool,
        readyQueue: AudioBufferQueue,
        freeQueue: AudioBufferQueue,
        mixer: AudioMixer
    )
}
