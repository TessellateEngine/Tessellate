package com.nitrous.tessellate.audio

import com.nitrous.tessellate.math.Vec3
import java.util.EnumMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class HandleOwnershipDeniedException(message: String) : SecurityException(message)

/**
 * Runtime voice state owned by [VoiceManager] and read by [AudioMixer].
 */
class ActiveVoice(
    val handle: SoundHandle,
    val soundId: String,
    val file: String,
    val category: SoundCategory,
    val clip: AudioClipData,
    val maxDistance: Float,
    val isMusic: Boolean = false,
    initialPosition: Vec3?,
    initialVolume: Float,
    initialPitch: Float,
    initialLooping: Boolean,
    val genre: SoundGenre = SoundGenre.inferFromCategory(category),
    val importance: Float = VoiceTieringSystem.DEFAULT_IMPORTANCE,
    val sumMixable: Boolean = true
) {
    @Volatile
    var position: Vec3? = initialPosition?.copyVector()

    @Volatile
    var volume: Float = initialVolume.coerceIn(0.0f, 1.0f)

    /** Separate boost multiplier so [volume] (`V_original`) is never stored above `1.0f`. */
    @Volatile
    var boost: Float = 1.0f

    /** Effective audible volume: `V_original * A_distance * A_occlusion`. Never conflated with [volume] or [sampleRateTier]. */
    @Volatile
    var vEffective: Float = initialVolume.coerceIn(0.0f, 1.0f)

    @Volatile
    var distanceAttenuation: Float = 1.0f

    @Volatile
    var occlusionAttenuation: Float = 1.0f

    @Volatile
    var stereoPan: Float = 0.0f

    @Volatile
    var reverbZone: ReverbZone = ReverbZone.OPEN_SKY

    /** Adaptive processing quality tier index (TDD-033.5 Part C); kept distinct from volume fields. */
    @Volatile
    var sampleRateTier: Int = 0

    @Volatile
    var activeSampleRateTier: SampleRateTier = SampleRateTier.TIER_48K

    @Volatile
    var pendingSampleRateTier: SampleRateTier? = null

    @Volatile
    var hasInitializedSampleRateTier: Boolean = false

    /** Separate anti-aliasing low-pass filter states per channel (never coupled to interpolation method). */
    val antiAliasFilterL: AntiAliasLowPassFilter = AntiAliasLowPassFilter()
    val antiAliasFilterR: AntiAliasLowPassFilter = AntiAliasLowPassFilter()

    @Volatile
    var isCulledByAtc: Boolean = false

    @Volatile
    var atcOverrideMode: AtcOverrideMode = AtcOverrideMode.NONE

    @Volatile
    var voiceTier: VoiceTier = VoiceTier.TIER_0

    @Volatile
    var priorityScore: Float = 0.0f

    @Volatile
    var weightW: Float = 1.0f

    @Volatile
    var isSumMixed: Boolean = false

    @Volatile
    var sumMixGroupId: Long = 0L

    @Volatile
    var isProtectedPriority: Boolean = isMusic || genre.isProtectedByDefault ||
        importance >= VoiceTieringSystem.PROTECTED_IMPORTANCE_THRESHOLD

    @Volatile
    var pitch: Float = initialPitch.coerceIn(0.5f, 2.0f)

    @Volatile
    var looping: Boolean = initialLooping

    @Volatile
    var playbackCursorFrames: Double = 0.0

    @Volatile
    var isPlaying: Boolean = true
}

/**
 * Coordinates active voices, enforces per-mod handle ownership, and manages voice budget caps.
 */
class VoiceManager(
    initialHardwareMaxVoices: Int = VoiceBudgetConfig.DEFAULT_MAX_VOICES
) {
    private val nextHandleId = AtomicLong(1L)
    private val voices = ConcurrentHashMap<Long, ActiveVoice>()
    private val handleOwners = ConcurrentHashMap<Long, String>()

    @Volatile
    var hardwareMaxVoices: Int = initialHardwareMaxVoices.coerceAtLeast(1)
        private set

    @Volatile
    var voiceBudget: Int = initialHardwareMaxVoices.coerceAtLeast(1)
        private set

    @Volatile
    var currentMusicHandleId: Long? = null
        private set

    @Volatile
    var currentMusicCrossfadeSeconds: Float = 0.0f
        private set

    @Volatile
    var listenerPosition: Vec3 = Vec3(0.0, 0.0, 0.0)

    private val hasActiveMusicFlag = AtomicBoolean(false)
    private val activeVoiceCounter = java.util.concurrent.atomic.AtomicInteger(0)

    fun updateHardwareMaxVoices(maxVoices: Int) {
        val clamped = maxVoices.coerceAtLeast(1)
        hardwareMaxVoices = clamped
        val cap = minOf(clamped, MAX_ENGINE_VOICE_BUDGET_CAP)
        if (voiceBudget > cap) {
            voiceBudget = cap
        }
    }

    fun setVoiceBudget(requestedMaxVoices: Int): VoiceBudgetConfig {
        val effectiveCap = minOf(hardwareMaxVoices, MAX_ENGINE_VOICE_BUDGET_CAP).coerceAtLeast(1)
        val clamped = requestedMaxVoices.coerceIn(1, effectiveCap)
        voiceBudget = clamped
        return VoiceBudgetConfig(maxVoices = clamped, hardwareMaxVoices = hardwareMaxVoices)
    }

    fun getVoiceBudget(): VoiceBudgetConfig {
        return VoiceBudgetConfig(maxVoices = voiceBudget, hardwareMaxVoices = hardwareMaxVoices)
    }

    companion object {
        const val MAX_ENGINE_VOICE_BUDGET_CAP = 512
    }

    fun allocateHandle(ownerModId: String): SoundHandle {
        val id = nextHandleId.getAndIncrement()
        handleOwners[id] = ownerModId
        return SoundHandle(id = id, ownerModId = ownerModId)
    }

    @Volatile
    var priorityReserveCount: Int = VoiceTieringSystem.DEFAULT_PRIORITY_RESERVE

    fun spawnVoice(
        event: SoundEvent,
        ownerModId: String,
        clip: AudioClipData,
        maxDistance: Float = 16.0f,
        isMusic: Boolean = false,
        crossfadeSeconds: Float = 0.0f,
        explicitHandle: SoundHandle? = null
    ): SoundHandle {
        val handle = explicitHandle?.also {
            handleOwners[it.id] = ownerModId
        } ?: allocateHandle(ownerModId)

        if (isMusic) {
            currentMusicHandleId?.let { prevId ->
                if (voices.remove(prevId)?.also { it.isPlaying = false } != null) {
                    activeVoiceCounter.updateAndGet { (it - 1).coerceAtLeast(0) }
                }
            }
            currentMusicHandleId = handle.id
            currentMusicCrossfadeSeconds = crossfadeSeconds.coerceAtLeast(0.0f)
            hasActiveMusicFlag.set(true)
        }

        val safeImportance = event.importance.coerceIn(
            VoiceTieringSystem.MIN_IMPORTANCE,
            VoiceTieringSystem.MAX_IMPORTANCE
        )
        val incomingProtected = isMusic ||
            event.genre.isProtectedByDefault ||
            safeImportance >= VoiceTieringSystem.PROTECTED_IMPORTANCE_THRESHOLD

        val effectiveReserve = if (voiceBudget <= 1 || priorityReserveCount <= 0) {
            0
        } else {
            minOf(priorityReserveCount, (voiceBudget - 1).coerceAtLeast(0))
        }
        val ordinaryCap = (voiceBudget - effectiveReserve).coerceAtLeast(1)

        // Enforce TDD-033.5 Part B2 priority reserve:
        // Ordinary low-priority voices may ONLY consume up to (voiceBudget - reserve).
        // Protected UI/gameplay voices can consume the full voiceBudget (stealing lowest-priority ordinary first).
        if (!incomingProtected) {
            while (countOrdinaryVoices() >= ordinaryCap || voices.size >= voiceBudget) {
                val victimKey = voices.entries
                    .filter { !it.value.isProtectedPriority && !it.value.isMusic }
                    .minWithOrNull(compareBy<Map.Entry<Long, ActiveVoice>> { it.value.priorityScore }.thenBy { it.key })
                    ?.key ?: break
                if (voices.remove(victimKey)?.also { it.isPlaying = false } != null) {
                    activeVoiceCounter.updateAndGet { (it - 1).coerceAtLeast(0) }
                }
            }
        } else {
            while (activeVoiceCounter.get() >= voiceBudget) {
                val victimKey = voices.entries
                    .filter { !it.value.isProtectedPriority && !it.value.isMusic }
                    .minWithOrNull(compareBy<Map.Entry<Long, ActiveVoice>> { it.value.priorityScore }.thenBy { it.key })
                    ?.key
                    ?: voices.entries
                        .filter { !it.value.isMusic }
                        .minWithOrNull(compareBy<Map.Entry<Long, ActiveVoice>> { it.value.priorityScore }.thenBy { it.key })
                        ?.key
                    ?: voices.keys.minOrNull()
                if (victimKey != null) {
                    if (voices.remove(victimKey)?.also { it.isPlaying = false } != null) {
                        activeVoiceCounter.updateAndGet { (it - 1).coerceAtLeast(0) }
                    }
                } else {
                    break
                }
            }
        }

        val voice = ActiveVoice(
            handle = handle,
            soundId = event.id,
            file = event.file,
            category = event.category,
            clip = clip,
            maxDistance = maxDistance.coerceAtLeast(1.0f),
            isMusic = isMusic,
            initialPosition = event.position,
            initialVolume = event.volume,
            initialPitch = event.pitch,
            initialLooping = event.looping,
            genre = event.genre,
            importance = safeImportance,
            sumMixable = event.sumMixable
        )
        voice.isProtectedPriority = incomingProtected
        voice.priorityScore = voice.vEffective * (voice.genre.basePriority * voice.importance)
        if (voices.put(handle.id, voice) == null) {
            activeVoiceCounter.incrementAndGet()
        }
        return handle
    }

    private fun countOrdinaryVoices(): Int {
        var count = 0
        for (v in voices.values) {
            if (v.isPlaying && !v.isProtectedPriority && !v.isMusic) {
                count++
            }
        }
        return count
    }

    fun verifyHandleOwnership(
        handleId: Long,
        fallbackOwnerModId: String?,
        callingModId: String,
        allowCrossMod: Boolean
    ) {
        if (allowCrossMod) return
        val authoritativeOwner = handleOwners[handleId] ?: fallbackOwnerModId?.takeIf { it.isNotBlank() }
        if (authoritativeOwner != null && authoritativeOwner != callingModId) {
            throw HandleOwnershipDeniedException("Permission Denied: handle does not belong to this mod.")
        }
    }

    fun stopSound(
        handleId: Long,
        fallbackOwnerModId: String? = null,
        callingModId: String? = null,
        allowCrossMod: Boolean = true
    ): Boolean {
        if (callingModId != null) {
            verifyHandleOwnership(handleId, fallbackOwnerModId, callingModId, allowCrossMod)
        }
        val removed = voices.remove(handleId)
        if (removed != null) {
            activeVoiceCounter.updateAndGet { (it - 1).coerceAtLeast(0) }
            removed.isPlaying = false
            if (currentMusicHandleId == handleId) {
                currentMusicHandleId = null
                hasActiveMusicFlag.set(false)
            }
            return true
        }
        return false
    }

    fun updateLoop(
        handleId: Long,
        fallbackOwnerModId: String?,
        callingModId: String,
        allowCrossMod: Boolean,
        position: Vec3? = null,
        updatePosition: Boolean = false,
        volume: Float? = null,
        pitch: Float? = null
    ): Boolean {
        verifyHandleOwnership(handleId, fallbackOwnerModId, callingModId, allowCrossMod)
        val voice = voices[handleId] ?: return false
        if (updatePosition) {
            voice.position = position?.copyVector()
        }
        if (volume != null) {
            voice.volume = volume.coerceIn(0.0f, 1.0f)
        }
        if (pitch != null) {
            voice.pitch = pitch.coerceIn(0.5f, 2.0f)
        }
        return true
    }

    fun isPlaying(
        handleId: Long,
        fallbackOwnerModId: String? = null,
        callingModId: String? = null,
        allowCrossMod: Boolean = true
    ): Boolean {
        if (callingModId != null) {
            verifyHandleOwnership(handleId, fallbackOwnerModId, callingModId, allowCrossMod)
        }
        return voices[handleId]?.isPlaying == true
    }

    fun stopAllForMod(modId: String): Int {
        var count = 0
        val iter = voices.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.value.handle.ownerModId == modId) {
                entry.value.isPlaying = false
                if (currentMusicHandleId == entry.key) {
                    currentMusicHandleId = null
                    hasActiveMusicFlag.set(false)
                }
                iter.remove()
                activeVoiceCounter.updateAndGet { (it - 1).coerceAtLeast(0) }
                count++
            }
        }
        return count
    }

    fun stopAll() {
        for (voice in voices.values) {
            voice.isPlaying = false
        }
        voices.clear()
        activeVoiceCounter.set(0)
        currentMusicHandleId = null
        hasActiveMusicFlag.set(false)
    }

    fun stopMusic(): Boolean {
        val id = currentMusicHandleId ?: return false
        return stopSound(id)
    }

    fun getMusicState(): MusicStateSnapshot {
        val id = currentMusicHandleId
        val voice = if (id != null) voices[id] else null
        return if (voice != null && voice.isPlaying) {
            MusicStateSnapshot(
                isPlaying = true,
                soundId = voice.soundId,
                handle = voice.handle,
                volume = voice.volume,
                looping = voice.looping,
                crossfadeSeconds = currentMusicCrossfadeSeconds,
                ownerModId = voice.handle.ownerModId
            )
        } else {
            MusicStateSnapshot(
                isPlaying = false,
                soundId = null,
                handle = null,
                volume = 0.0f,
                looping = false,
                crossfadeSeconds = 0.0f,
                ownerModId = null
            )
        }
    }

    fun getActiveVoicesForMod(modId: String): List<VoiceSnapshot> {
        return voices.values
            .filter { it.isPlaying && it.handle.ownerModId == modId }
            .sortedBy { it.handle.id }
            .map { v -> toSnapshot(v) }
    }

    fun getAllActiveVoices(): List<VoiceSnapshot> {
        return voices.values
            .filter { it.isPlaying }
            .sortedBy { it.handle.id }
            .map { v -> toSnapshot(v) }
    }

    fun getVoice(handleId: Long): ActiveVoice? = voices[handleId]

    fun getActiveVoicesRaw(): List<ActiveVoice> = voices.values.filter { it.isPlaying }

    private fun toSnapshot(v: ActiveVoice): VoiceSnapshot {
        return VoiceSnapshot(
            handle = v.handle,
            soundId = v.soundId,
            position = v.position?.copyVector(),
            volume = v.volume,
            pitch = v.pitch,
            looping = v.looping,
            category = v.category,
            vEffective = v.vEffective,
            distanceAttenuation = v.distanceAttenuation,
            occlusionAttenuation = v.occlusionAttenuation,
            stereoPan = v.stereoPan,
            reverbZone = v.reverbZone,
            sampleRateTier = v.sampleRateTier,
            sampleRateTierHz = v.activeSampleRateTier.sampleRateHz,
            isCulledByAtc = v.isCulledByAtc,
            atcOverrideMode = v.atcOverrideMode,
            boost = v.boost,
            genre = v.genre,
            importance = v.importance,
            sumMixable = v.sumMixable,
            voiceTier = v.voiceTier,
            priorityScore = v.priorityScore,
            weightW = v.weightW,
            isSumMixed = v.isSumMixed,
            sumMixGroupId = v.sumMixGroupId,
            isProtectedPriority = v.isProtectedPriority
        )
    }

    fun getAllocationSnapshot(): VoiceAllocationSnapshot {
        val byCat = EnumMap<SoundCategory, Int>(SoundCategory::class.java)
        for (cat in SoundCategory.entries) {
            byCat[cat] = 0
        }
        val byMod = LinkedHashMap<String, Int>()
        var count = 0
        for (voice in voices.values) {
            if (!voice.isPlaying) continue
            count++
            byCat[voice.category] = (byCat[voice.category] ?: 0) + 1
            val mod = voice.handle.ownerModId
            byMod[mod] = (byMod[mod] ?: 0) + 1
        }
        return VoiceAllocationSnapshot(
            activeCount = count,
            maxVoices = voiceBudget,
            byCategory = byCat,
            byMod = byMod
        )
    }

    fun copyActiveVoicesInto(target: MutableList<ActiveVoice>) {
        target.clear()
        for (voice in voices.values) {
            if (voice.isPlaying) {
                target.add(voice)
            }
        }
    }

    fun markVoiceCompleted(handleId: Long) {
        val voice = voices.remove(handleId)
        if (voice != null) {
            activeVoiceCounter.updateAndGet { (it - 1).coerceAtLeast(0) }
            voice.isPlaying = false
            if (currentMusicHandleId == handleId) {
                currentMusicHandleId = null
                hasActiveMusicFlag.set(false)
            }
        }
    }

    fun activeVoiceCount(): Int = activeVoiceCounter.get()
}
