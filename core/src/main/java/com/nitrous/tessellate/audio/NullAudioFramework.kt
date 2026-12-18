package com.nitrous.tessellate.audio

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Headless test-only [AudioBackend] stub (`:test`).
 * Performs no audio output and records every invocation for verification in unit tests.
 */
class NullAudioFramework(
    private val sampleRate: Int = 48000,
    private val framesPerBuffer: Int = 256,
    private val maxVoices: Int = 64,
    private val backendName: String = "NullAudio"
) : AudioBackend {

    private val nextHandleId = AtomicLong(1L)

    @Volatile
    private var masterVolume: Float = 1.0f

    val initializeCount = AtomicInteger(0)
    val stopAllCount = AtomicInteger(0)
    val releaseCount = AtomicInteger(0)
    val playedEvents = CopyOnWriteArrayList<Pair<SoundHandle, SoundEvent>>()
    val stoppedHandles = CopyOnWriteArrayList<SoundHandle>()
    val masterVolumeHistory = CopyOnWriteArrayList<Float>()
    val callLog = CopyOnWriteArrayList<String>()

    @Volatile
    var isInitialized: Boolean = false
        private set

    override fun initialize() {
        isInitialized = true
        initializeCount.incrementAndGet()
        callLog.add("initialize")
    }

    override fun playSound(event: SoundEvent): SoundHandle {
        val handle = SoundHandle(nextHandleId.getAndIncrement(), "tessellate")
        playedEvents.add(handle to event)
        callLog.add("playSound:${event.id}")
        return handle
    }

    override fun stopSound(handle: SoundHandle) {
        stoppedHandles.add(handle)
        callLog.add("stopSound:${handle.id}")
    }

    override fun stopAll() {
        stopAllCount.incrementAndGet()
        callLog.add("stopAll")
    }

    override fun setMasterVolume(volume: Float) {
        val clamped = volume.coerceIn(0.0f, 1.0f)
        masterVolume = clamped
        masterVolumeHistory.add(clamped)
        callLog.add("setMasterVolume:$clamped")
    }

    override fun getMasterVolume(): Float {
        callLog.add("getMasterVolume")
        return masterVolume
    }

    override fun getAudioCapabilities(): AudioCapabilities {
        callLog.add("getAudioCapabilities")
        return AudioCapabilities(
            backendName = backendName,
            apiLevel = 0,
            sampleRate = sampleRate,
            framesPerBuffer = framesPerBuffer,
            latencyMode = LatencyMode.LOW_LATENCY,
            maxVoices = maxVoices,
            supportedFormats = SoundRegistry.SUPPORTED_FORMATS
        )
    }

    override fun release() {
        isInitialized = false
        releaseCount.incrementAndGet()
        callLog.add("release")
    }
}
