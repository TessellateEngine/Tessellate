package com.nitrous.tessellate.audio

import com.nitrous.tessellate.math.Vec3
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Top-level lifecycle and scheduling coordinator for Tessellate audio (`:core`).
 * Owns [AudioDispatcher], [SoundRegistry], [VoiceManager], [AudioBufferPool], [AudioBufferQueue]s,
 * and [AudioMixer], while delegating hardware stream lifecycle and consumption to [backend].
 */
class AudioManager(
    val backend: AudioBackend,
    val soundRegistry: SoundRegistry = SoundRegistry(),
    val dispatcher: AudioDispatcher = AudioDispatcher()
) {
    val bufferPool: AudioBufferPool = AudioBufferPool()
    val freeQueue: AudioBufferQueue = AudioBufferQueue(bufferPool.slotCount)
    val readyQueue: AudioBufferQueue = AudioBufferQueue(bufferPool.slotCount)
    val voiceManager: VoiceManager = VoiceManager()
    val mixer: AudioMixer = AudioMixer(voiceManager, bufferPool, freeQueue, readyQueue)

    private val started = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private val pumpRunning = AtomicBoolean(false)

    init {
        bufferPool.seedFreeQueue(freeQueue)
        if (backend is MixableAudioBackend) {
            backend.attachPipeline(voiceManager, bufferPool, readyQueue, freeQueue, mixer)
        }
    }

    fun start() {
        if (released.get()) return
        if (!started.compareAndSet(false, true)) return
        dispatcher.submitBlocking {
            backend.initialize()
            val caps = backend.getAudioCapabilities()
            voiceManager.updateHardwareMaxVoices(caps.maxVoices)
            mixer.updateConfiguration(
                sampleRate = caps.sampleRate,
                framesPerBuffer = caps.framesPerBuffer
            )
            // Pre-warm ready queue with initial silent buffers to prevent initial callback underrun
            val prewarm = (bufferPool.slotCount / 2).coerceAtLeast(1)
            for (i in 0 until prewarm) {
                mixer.mixNextBlock(caps.sampleRate, caps.framesPerBuffer)
            }
        }
    }

    fun stop() {
        if (!started.get() || released.get()) return
        dispatcher.submitBlocking {
            voiceManager.stopAll()
            backend.stopAll()
        }
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        started.set(false)
        dispatcher.submitBlocking {
            voiceManager.stopAll()
            backend.release()
        }
        dispatcher.shutdown()
    }

    fun pumpMixer(blockCount: Int = 1): Int {
        if (released.get()) return 0
        val caps = backend.getAudioCapabilities()
        var pushed = 0
        for (i in 0 until blockCount) {
            if (mixer.mixNextBlock(caps.sampleRate, caps.framesPerBuffer) != AudioBufferQueue.EMPTY) {
                pushed++
            }
        }
        return pushed
    }

    fun playSound(
        soundId: String,
        ownerModId: String,
        position: Vec3? = null,
        volume: Float = 1.0f,
        pitch: Float = 1.0f,
        looping: Boolean = false,
        categoryOverride: SoundCategory? = null
    ): SoundHandle {
        val def = soundRegistry.getDefinition(soundId)
        val resolvedCategory = categoryOverride ?: def?.category ?: SoundCategory.SFX
        val resolvedFile = def?.file ?: soundId
        val resolvedMaxDist = def?.maxDistance ?: 16.0f
        val safeVol = volume.coerceIn(0.0f, 1.0f)
        val safePitch = pitch.coerceIn(0.5f, 2.0f)

        val event = SoundEvent(
            id = soundId,
            file = resolvedFile,
            position = position?.copyVector(),
            volume = safeVol,
            pitch = safePitch,
            looping = looping,
            category = resolvedCategory
        )

        return dispatcher.submitBlocking {
            val clip = soundRegistry.getOrDecodeClip(soundId, resolvedFile)
            val backendHandle = backend.playSound(event)
            val handle = voiceManager.spawnVoice(
                event = event,
                ownerModId = ownerModId,
                clip = clip,
                maxDistance = resolvedMaxDist,
                isMusic = (resolvedCategory == SoundCategory.MUSIC),
                explicitHandle = SoundHandle(backendHandle.id.takeIf { it > 0 } ?: 0L, ownerModId)
                    .takeIf { it.id > 0L }
            )
            // Mix immediately if buffer capacity permits so newly spawned sounds produce output cleanly
            val caps = backend.getAudioCapabilities()
            mixer.mixNextBlock(caps.sampleRate, caps.framesPerBuffer)
            ensureProducerLoopActive()
            handle
        }
    }

    fun playMusic(
        soundId: String,
        ownerModId: String,
        volume: Float = 1.0f,
        looping: Boolean = true,
        crossfadeSeconds: Float = 0.0f
    ): SoundHandle {
        val def = soundRegistry.getDefinition(soundId)
        val resolvedFile = def?.file ?: soundId
        val event = SoundEvent(
            id = soundId,
            file = resolvedFile,
            position = null,
            volume = volume.coerceIn(0.0f, 1.0f),
            pitch = 1.0f,
            looping = looping,
            category = SoundCategory.MUSIC
        )
        return dispatcher.submitBlocking {
            val clip = soundRegistry.getOrDecodeClip(soundId, resolvedFile)
            val backendHandle = backend.playSound(event)
            val handle = voiceManager.spawnVoice(
                event = event,
                ownerModId = ownerModId,
                clip = clip,
                maxDistance = 16.0f,
                isMusic = true,
                crossfadeSeconds = crossfadeSeconds,
                explicitHandle = SoundHandle(backendHandle.id.takeIf { it > 0 } ?: 0L, ownerModId)
                    .takeIf { it.id > 0L }
            )
            val caps = backend.getAudioCapabilities()
            mixer.mixNextBlock(caps.sampleRate, caps.framesPerBuffer)
            ensureProducerLoopActive()
            handle
        }
    }

    private fun ensureProducerLoopActive() {
        if (backend !is MixableAudioBackend) return
        if (!started.get() || released.get()) return
        if (!pumpRunning.compareAndSet(false, true)) return
        dispatcher.launch {
            try {
                while (started.get() && !released.get() && voiceManager.activeVoiceCount() > 0) {
                    if (!freeQueue.isEmpty()) {
                        pumpMixer(bufferPool.slotCount)
                    }
                    delay(2L)
                }
            } finally {
                pumpRunning.set(false)
                if (started.get() && !released.get() && voiceManager.activeVoiceCount() > 0) {
                    ensureProducerLoopActive()
                }
            }
        }
    }

    fun stopMusic(): Boolean {
        return dispatcher.submitBlocking {
            val musicState = voiceManager.getMusicState()
            val stopped = voiceManager.stopMusic()
            musicState.handle?.let { backend.stopSound(it) }
            stopped
        }
    }

    fun getMusicState(): MusicStateSnapshot = voiceManager.getMusicState()

    fun stopSound(
        handle: SoundHandle,
        callingModId: String,
        allowCrossMod: Boolean
    ): Boolean {
        return dispatcher.submitBlocking {
            val stopped = voiceManager.stopSound(
                handleId = handle.id,
                fallbackOwnerModId = handle.ownerModId,
                callingModId = callingModId,
                allowCrossMod = allowCrossMod
            )
            if (stopped) {
                backend.stopSound(handle)
            }
            stopped
        }
    }

    fun stopAllForMod(callingModId: String): Int {
        return dispatcher.submitBlocking {
            val active = voiceManager.getActiveVoicesForMod(callingModId)
            val count = voiceManager.stopAllForMod(callingModId)
            for (v in active) {
                backend.stopSound(v.handle)
            }
            count
        }
    }

    fun updateLoop(
        handle: SoundHandle,
        callingModId: String,
        allowCrossMod: Boolean,
        position: Vec3? = null,
        updatePosition: Boolean = false,
        volume: Float? = null,
        pitch: Float? = null
    ): Boolean {
        return dispatcher.submitBlocking {
            voiceManager.updateLoop(
                handleId = handle.id,
                fallbackOwnerModId = handle.ownerModId,
                callingModId = callingModId,
                allowCrossMod = allowCrossMod,
                position = position,
                updatePosition = updatePosition,
                volume = volume,
                pitch = pitch
            )
        }
    }

    fun isPlaying(
        handle: SoundHandle,
        callingModId: String,
        allowCrossMod: Boolean
    ): Boolean {
        return voiceManager.isPlaying(
            handleId = handle.id,
            fallbackOwnerModId = handle.ownerModId,
            callingModId = callingModId,
            allowCrossMod = allowCrossMod
        )
    }

    fun getActiveSoundsForMod(modId: String): List<VoiceSnapshot> =
        voiceManager.getActiveVoicesForMod(modId)

    fun getAllActiveSounds(): List<VoiceSnapshot> =
        voiceManager.getAllActiveVoices()

    fun setMasterVolume(volume: Float) {
        val clamped = volume.coerceIn(0.0f, 1.0f)
        mixer.masterVolume = clamped
        backend.setMasterVolume(clamped)
    }

    fun getMasterVolume(): Float = backend.getMasterVolume()

    fun setCategoryVolume(category: SoundCategory, volume: Float) {
        mixer.setCategoryVolume(category, volume)
    }

    fun getCategoryVolume(category: SoundCategory): Float =
        mixer.getCategoryVolume(category)

    fun getCapabilities(): AudioCapabilities = backend.getAudioCapabilities()

    fun getSampleRate(): Int = backend.getAudioCapabilities().sampleRate

    fun getSupportedFormats(): List<String> = backend.getAudioCapabilities().supportedFormats

    fun getVoiceBudget(): VoiceBudgetConfig = voiceManager.getVoiceBudget()

    fun setVoiceBudget(requestedMaxVoices: Int): VoiceBudgetConfig {
        val hwMax = backend.getAudioCapabilities().maxVoices
        voiceManager.updateHardwareMaxVoices(hwMax)
        return voiceManager.setVoiceBudget(requestedMaxVoices)
    }

    fun getVoiceAllocation(): VoiceAllocationSnapshot = voiceManager.getAllocationSnapshot()

    fun getMixerConfiguration(): MixerConfiguration = mixer.mixerConfig

    fun setMixerConfiguration(channels: Int? = null, softClip: Boolean? = null): MixerConfiguration {
        val cur = mixer.mixerConfig
        val caps = backend.getAudioCapabilities()
        return mixer.updateConfiguration(
            sampleRate = caps.sampleRate,
            framesPerBuffer = caps.framesPerBuffer,
            channels = channels ?: cur.channels,
            softClip = softClip ?: cur.softClip
        )
    }

    fun updateListenerPosition(pos: Vec3) {
        voiceManager.listenerPosition = pos.copyVector()
    }
}
