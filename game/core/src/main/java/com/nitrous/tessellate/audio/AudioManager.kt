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
    val occlusionSystem: OcclusionSystem = OcclusionSystem()
    val spatialAudioSystem: SpatialAudioSystem = SpatialAudioSystem(occlusionSystem = occlusionSystem)
    val atcSystem: AtcSystem = AtcSystem()
    val voiceTieringSystem: VoiceTieringSystem = VoiceTieringSystem()
    val sumMixingSystem: SumMixingSystem = SumMixingSystem()
    val adaptiveSampleRateSystem: AdaptiveSampleRateSystem = AdaptiveSampleRateSystem()
    val resampler: AudioResampler = AudioResampler()
    val mixerExtensions: MixerExtensionRegistry = MixerExtensionRegistry()
    val eventPipeline: AudioEventPipeline = AudioEventPipeline(
        spatialAudioSystem = spatialAudioSystem,
        atcSystem = atcSystem,
        voiceManager = voiceManager,
        dispatchExecutor = { task -> dispatcher.submitBlocking { task() } }
    )
    val mixer: AudioMixer = AudioMixer(
        voiceManager = voiceManager,
        bufferPool = bufferPool,
        freeQueue = freeQueue,
        readyQueue = readyQueue,
        spatialAudioSystem = spatialAudioSystem,
        atcSystem = atcSystem,
        voiceTieringSystem = voiceTieringSystem,
        sumMixingSystem = sumMixingSystem,
        adaptiveSampleRateSystem = adaptiveSampleRateSystem,
        resampler = resampler,
        mixerExtensions = mixerExtensions
    )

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
            voiceTieringSystem.updateHardwareMaxVoices(caps.maxVoices)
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
            eventPipeline.clearAllTracked()
            atcSystem.resetToDefaults()
            backend.stopAll()
        }
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        started.set(false)
        dispatcher.submitBlocking {
            voiceManager.stopAll()
            eventPipeline.clearAllTracked()
            mixerExtensions.clear()
            atcSystem.resetToDefaults()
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
            category = resolvedCategory,
            genre = def?.genre ?: SoundGenre.inferFromCategory(resolvedCategory),
            importance = def?.importance ?: VoiceTieringSystem.DEFAULT_IMPORTANCE,
            sumMixable = def?.sumMixable ?: true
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
            if (event.looping) {
                eventPipeline.registerLoop(handle.id, soundId, event.position, safeVol, safePitch)
            } else {
                eventPipeline.registerOneShot(
                    handleId = handle.id,
                    soundId = soundId,
                    durationSeconds = clip.durationSeconds,
                    position = event.position,
                    volume = safeVol,
                    pitch = safePitch
                )
            }
            // Incrementally refresh occlusion around positional source start
            event.position?.let { occlusionSystem.onSourceMoved(it) }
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
            category = SoundCategory.MUSIC,
            genre = SoundGenre.MUSIC,
            importance = def?.importance ?: VoiceTieringSystem.DEFAULT_IMPORTANCE,
            sumMixable = false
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
            if (event.looping) {
                eventPipeline.registerLoop(handle.id, soundId, null, event.volume, event.pitch)
            } else {
                eventPipeline.registerOneShot(handle.id, soundId, clip.durationSeconds, null, event.volume, event.pitch)
            }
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
            musicState.handle?.let {
                eventPipeline.unregisterVoice(it.id)
                backend.stopSound(it)
            }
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
                eventPipeline.unregisterVoice(handle.id)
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
                eventPipeline.unregisterVoice(v.handle.id)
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
            val updated = voiceManager.updateLoop(
                handleId = handle.id,
                fallbackOwnerModId = handle.ownerModId,
                callingModId = callingModId,
                allowCrossMod = allowCrossMod,
                position = position,
                updatePosition = updatePosition,
                volume = volume,
                pitch = pitch
            )
            if (updated) {
                eventPipeline.publish(
                    AudioStateEvent.LoopUpdated(
                        handleId = handle.id,
                        position = position,
                        updatePosition = updatePosition,
                        volume = volume,
                        pitch = pitch
                    )
                )
                if (updatePosition && position != null) {
                    occlusionSystem.onSourceMoved(position)
                }
            }
            updated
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
        voiceTieringSystem.updateHardwareMaxVoices(hwMax)
        return voiceManager.setVoiceBudget(requestedMaxVoices)
    }

    // =========================================================================
    // TDD-033.5 Part B — Voice Tiering, Profiles, Priority Reserve & Sum-Mixing
    // =========================================================================

    fun applyBenchmarkVoiceProfile(
        advertisedMaxVoices: Int,
        stableTestedVoices: Int,
        hasSevereUnderruns: Boolean = false
    ): VoicePoolProfile {
        val profile = voiceTieringSystem.applyBenchmarkSelection(
            advertisedMaxVoices = advertisedMaxVoices,
            stableTestedVoices = stableTestedVoices,
            hasSevereUnderruns = hasSevereUnderruns
        )
        voiceManager.updateHardwareMaxVoices(advertisedMaxVoices)
        voiceManager.setVoiceBudget(voiceTieringSystem.resolveTargetVoiceBudget())
        return profile
    }

    fun setVoicePoolProfile(
        profile: VoicePoolProfile?,
        customLubriciousVoices: Int? = null
    ): VoiceBudgetConfig {
        val hwMax = backend.getAudioCapabilities().maxVoices
        voiceManager.updateHardwareMaxVoices(hwMax)
        voiceTieringSystem.updateHardwareMaxVoices(hwMax)
        val target = voiceTieringSystem.setPlayerProfileOverride(profile, customLubriciousVoices)
        return voiceManager.setVoiceBudget(target)
    }

    fun getVoicePoolProfile(): VoicePoolProfile = voiceTieringSystem.activeProfile()

    fun setTierSelectionSignal(signal: TierSelectionSignal) {
        voiceTieringSystem.tierSelectionSignal = signal
    }

    fun onFrameTimeSample(frameTimeMs: Float): VoiceTier {
        voiceTieringSystem.recordFrameTimeMs(frameTimeMs)
        return voiceTieringSystem.selectTier(voiceManager.activeVoiceCount(), frameTimeMs)
    }

    fun setPriorityReserveCount(count: Int) {
        voiceTieringSystem.setPriorityReserve(count)
        voiceManager.priorityReserveCount = count.coerceAtLeast(0)
    }

    fun setSumMixCentroidRange(minBlocks: Float, maxBlocks: Float): SumMixConfig {
        return sumMixingSystem.setCentroidRange(minBlocks, maxBlocks)
    }

    fun setSumMixDistanceThreshold(blocks: Float): SumMixConfig {
        return sumMixingSystem.setDistanceThreshold(blocks)
    }

    // =========================================================================
    // TDD-033.5 Part C — Adaptive Sample Rates & Resampling
    // =========================================================================

    fun setAdaptiveRatePerformanceMode(enabled: Boolean) {
        adaptiveSampleRateSystem.performanceMode = enabled
    }

    fun setResamplingQuality(quality: ResamplingQuality) {
        resampler.setQualityOverride(quality)
    }

    fun getResamplingQuality(): ResamplingQuality = resampler.activeQuality

    fun setGenreExcludedFromLowestTier(genre: SoundGenre, excluded: Boolean) {
        adaptiveSampleRateSystem.setGenreExcludedFromLowestTier(genre, excluded)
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
        val copy = pos.copyVector()
        voiceManager.listenerPosition = copy
        val cur = spatialAudioSystem.listenerState
        spatialAudioSystem.updateListener(cur.copy(position = copy))
        eventPipeline.publish(
            AudioStateEvent.ListenerMoved(
                position = copy,
                forward = cur.forward,
                right = cur.right,
                up = cur.up
            )
        )
    }

    fun updateListenerTransform(position: Vec3, forward: Vec3, right: Vec3? = null, up: Vec3 = Vec3(0.0, 1.0, 0.0)) {
        val copy = position.copyVector()
        voiceManager.listenerPosition = copy
        val state = if (right != null) {
            SpatialListenerState(position = copy, forward = forward, right = right, up = up)
        } else {
            SpatialListenerState.fromPositionAndForward(position = copy, forward = forward, worldUp = up)
        }
        spatialAudioSystem.updateListener(state)
        eventPipeline.publish(
            AudioStateEvent.ListenerMoved(
                position = copy,
                forward = state.forward,
                right = state.right,
                up = state.up
            )
        )
    }

    fun onAudioTick() {
        spatialAudioSystem.recomputeTickwise(voiceManager.getActiveVoicesRaw(), atcSystem)
    }

    fun onGameTick(): Boolean {
        return eventPipeline.onGameTick()
    }

    fun setSpatialRecomputeIntervalTicks(ticks: Int): Int {
        return eventPipeline.setRecomputeIntervalTicks(ticks)
    }

    fun onBlockChanged(wx: Int, wy: Int, wz: Int) {
        spatialAudioSystem.onBlockChanged(wx, wy, wz)
        eventPipeline.publish(AudioStateEvent.BlockChanged(wx, wy, wz))
    }

    fun onChunkChanged(chunkX: Int, chunkZ: Int) {
        spatialAudioSystem.onChunkChanged(chunkX, chunkZ)
        eventPipeline.publish(AudioStateEvent.ChunkChanged(chunkX, chunkZ))
    }

    fun onWorldGeometryChanged() {
        spatialAudioSystem.onWorldGeometryChanged()
        eventPipeline.publish(AudioStateEvent.WorldGeometryChanged)
    }

    // =========================================================================
    // TDD-033.5 Part A3 — ATC API Boundary (never checked inside OboeCallback)
    // =========================================================================

    fun getATCState(): AtcStateSnapshot = atcSystem.snapshot(voiceManager.getActiveVoicesRaw())

    fun getATCThresholds(): AtcThresholds = atcSystem.thresholds

    fun setATCThresholds(
        cullRatio: Float = atcSystem.thresholds.cullRatio,
        restoreRatio: Float = atcSystem.thresholds.restoreRatio,
        engineFloorEnabled: Boolean = atcSystem.thresholds.engineFloorEnabled,
        engineFloorRatio: Float = atcSystem.thresholds.engineFloorRatio,
        hasGlobalDisablePermission: Boolean = true
    ): AtcThresholds {
        val attemptsNullify = !engineFloorEnabled || cullRatio <= 0.0f || engineFloorRatio <= 0.0f
        if (attemptsNullify && !hasGlobalDisablePermission) {
            throw SecurityException(
                "Permission Denied: audio.pleaseNitrousINeedToNullifyATCIBeg required to nullify ATC thresholds."
            )
        }
        return dispatcher.submitBlocking {
            atcSystem.configureThresholds(
                cullRatio = cullRatio,
                restoreRatio = restoreRatio,
                engineFloorEnabled = engineFloorEnabled,
                engineFloorRatio = engineFloorRatio
            )
        }
    }

    // =========================================================================
    // TDD-033.5 Part E2 — Tier 3 Mixer Extensions
    // =========================================================================

    fun registerMixerExtension(
        id: String,
        ownerModId: String,
        mode: MixerExtensionMode = MixerExtensionMode.PER_BLOCK,
        moreAudioBudgetGrants: Int = 0,
        processor: MixerExtensionProcessor
    ): RegisteredMixerExtension {
        return mixerExtensions.register(
            id = id,
            ownerModId = ownerModId,
            mode = mode,
            moreAudioBudgetGrants = moreAudioBudgetGrants,
            processor = processor
        )
    }

    fun unregisterMixerExtension(id: String, ownerModId: String): Boolean =
        mixerExtensions.unregister(id, ownerModId)

    fun getMixerExtensions(): List<MixerExtensionSnapshot> =
        mixerExtensions.getSnapshots()

    /**
     * Global ATC toggle (non-refcounted, runtime-scoped).
     * Enabling ATC (`true`) is ALWAYS allowed. Disabling ATC (`false`) requires the Upper Humiliation
     * permission (`audio.pleaseNitrousINeedToNullifyATCIBeg`) checked strictly at this API boundary.
     */
    fun setATCEnabled(enabled: Boolean, hasGlobalDisablePermission: Boolean): Boolean {
        if (!enabled && !hasGlobalDisablePermission) {
            throw SecurityException(
                "Permission Denied: audio.pleaseNitrousINeedToNullifyATCIBeg required to disable ATC globally."
            )
        }
        return dispatcher.submitBlocking {
            atcSystem.setEnabled(enabled)
            if (!enabled) {
                for (v in voiceManager.getActiveVoicesRaw()) {
                    v.isCulledByAtc = false
                }
            }
            true
        }
    }

    /**
     * Sets a per-voice ATC override mode on a mod-scoped handle.
     * Enforces handle ownership so `audio.nullifyATC` only affects the calling mod's voices.
     */
    fun setATCOverride(
        handle: SoundHandle,
        mode: AtcOverrideMode,
        callingModId: String,
        allowCrossMod: Boolean
    ): Boolean {
        return dispatcher.submitBlocking {
            voiceManager.verifyHandleOwnership(
                handleId = handle.id,
                fallbackOwnerModId = handle.ownerModId,
                callingModId = callingModId,
                allowCrossMod = allowCrossMod
            )
            atcSystem.setHandleOverride(handle.id, mode)
            voiceManager.getVoice(handle.id)?.let { voice ->
                voice.atcOverrideMode = mode
                if (mode == AtcOverrideMode.PROTECTED) {
                    voice.isCulledByAtc = false
                }
            }
            true
        }
    }

    fun clearATCOverride(
        handle: SoundHandle,
        callingModId: String,
        allowCrossMod: Boolean
    ): Boolean {
        return dispatcher.submitBlocking {
            voiceManager.verifyHandleOwnership(
                handleId = handle.id,
                fallbackOwnerModId = handle.ownerModId,
                callingModId = callingModId,
                allowCrossMod = allowCrossMod
            )
            val cleared = atcSystem.clearHandleOverride(handle.id)
            voiceManager.getVoice(handle.id)?.atcOverrideMode = AtcOverrideMode.NONE
            cleared
        }
    }

    fun resetAtcToDefaults() {
        dispatcher.submitBlocking {
            atcSystem.resetToDefaults()
            for (v in voiceManager.getActiveVoicesRaw()) {
                v.atcOverrideMode = AtcOverrideMode.NONE
                v.isCulledByAtc = false
            }
        }
    }
}
