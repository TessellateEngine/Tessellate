package com.nitrous.tessellate.audio

import kotlin.math.max
import kotlin.math.min

/**
 * Locked 10-genre priority hierarchy for TDD-033.5 Part B2.
 *
 * Order (highest to lowest):
 * 1 UI · 2 Music · 3 Player · 4 Voice · 5 Monster · 6 Animal · 7 Machine ·
 * 8 Environment · 9 Ambient · 10 Other.
 *
 * Player vs Voice distinction:
 * - [PLAYER]: coughing, taking damage, footsteps, player-produced sounds.
 * - [VOICE]: spoken dialogue / vocal communication.
 */
enum class SoundGenre(
    val wireName: String,
    val rank: Int,
    val basePriority: Float
) {
    UI("ui", 1, 1.00f),
    MUSIC("music", 2, 0.90f),
    PLAYER("player", 3, 0.80f),
    VOICE("voice", 4, 0.70f),
    MONSTER("monster", 5, 0.50f),
    ANIMAL("animal", 6, 0.45f),
    MACHINE("machine", 7, 0.40f),
    ENVIRONMENT("environment", 8, 0.30f),
    AMBIENT("ambient", 9, 0.25f),
    OTHER("other", 10, 0.20f);

    val isProtectedByDefault: Boolean
        get() = this == UI || this == MUSIC || this == PLAYER

    companion object {
        fun fromWireName(raw: String?): SoundGenre? {
            if (raw.isNullOrBlank()) return null
            val clean = raw.trim().lowercase()
            return entries.firstOrNull { it.wireName == clean }
        }

        fun inferFromCategory(category: SoundCategory): SoundGenre {
            return when (category) {
                SoundCategory.MUSIC -> MUSIC
                SoundCategory.VOICE -> VOICE
                SoundCategory.AMBIENT -> AMBIENT
                SoundCategory.SFX -> OTHER
            }
        }
    }
}

/**
 * Processing fidelity tiers for voices (TDD-033.5 Part B1).
 */
enum class VoiceTier(val level: Int, val description: String) {
    TIER_0(0, "Full spatial (occlusion, reverb, pan, distance)"),
    TIER_1(1, "Simplified spatial (cached occlusion, simplified pan, distance)"),
    TIER_2(2, "Reduced spatial update frequency"),
    TIER_3(3, "Aggressive culling");

    fun degraded(): VoiceTier {
        return when (this) {
            TIER_0 -> TIER_1
            TIER_1 -> TIER_2
            TIER_2 -> TIER_3
            TIER_3 -> TIER_3
        }
    }

    companion object {
        fun fromLevel(level: Int): VoiceTier =
            entries.firstOrNull { it.level == level } ?: TIER_3
    }
}

/**
 * Signal controlling dynamic [VoiceTier] selection.
 * Default is [SOUND_COUNT] (locked). Players can override to [FRAME_TIME].
 */
enum class TierSelectionSignal(val wireName: String) {
    SOUND_COUNT("sound_count"),
    FRAME_TIME("frame_time");

    companion object {
        fun fromWireName(raw: String?): TierSelectionSignal? {
            if (raw.isNullOrBlank()) return null
            val clean = raw.trim().lowercase()
            return entries.firstOrNull { it.wireName == clean }
        }
    }
}

/**
 * Voice pool sizing profiles (TDD-033.5 Part B1).
 */
enum class VoicePoolProfile(val wireName: String, val targetVoices: Int) {
    LOW("low", 64),
    MEDIUM("medium", 128),
    HIGH("high", 256),
    ULTRA("ultra", 512),
    LUBRICIOUS("lubricious", -1);

    companion object {
        fun fromWireName(raw: String?): VoicePoolProfile? {
            if (raw.isNullOrBlank()) return null
            val clean = raw.trim().lowercase()
            return entries.firstOrNull { it.wireName == clean }
        }

        /**
         * Selects the default profile using BOTH advertised hardware capability and measured
         * benchmark stability (Appendix A1 rule: advertised capability alone is insufficient).
         */
        fun selectFromBenchmark(
            advertisedMaxVoices: Int,
            stableTestedVoices: Int,
            hasSevereUnderruns: Boolean = false
        ): VoicePoolProfile {
            val effectiveCap = min(advertisedMaxVoices.coerceAtLeast(1), stableTestedVoices.coerceAtLeast(1))
            val rawProfile = when {
                effectiveCap >= ULTRA.targetVoices -> ULTRA
                effectiveCap >= HIGH.targetVoices -> HIGH
                effectiveCap >= MEDIUM.targetVoices -> MEDIUM
                else -> LOW
            }
            if (!hasSevereUnderruns) return rawProfile
            return when (rawProfile) {
                ULTRA -> HIGH
                HIGH -> MEDIUM
                MEDIUM -> LOW
                LOW -> LOW
                LUBRICIOUS -> LOW
            }
        }
    }
}

/**
 * Configurable thresholds for [VoiceTieringSystem].
 */
data class VoiceTierThresholds(
    // Sound-count thresholds (active voice counts)
    val tier1SoundCount: Int = 32,
    val tier2SoundCount: Int = 64,
    val tier3SoundCount: Int = 128,
    // Frame-time thresholds in milliseconds (60fps = 16.67ms)
    val tier1FrameTimeMs: Float = 16.7f,
    val tier2FrameTimeMs: Float = 24.0f,
    val tier3FrameTimeMs: Float = 33.3f
)

/**
 * Steps recorded during one resource-allocation pass in locked order:
 * 1. Cull inaudible voices (ATC)
 * 2. Steal lowest-priority individual voices
 * 3. Degrade low-priority group members
 * 4. Protect important UI/gameplay sounds (priority reserve)
 */
enum class AllocationStep {
    CULL,
    STEAL,
    DEGRADE,
    PROTECT
}

data class AllocationPassReport(
    val stepsExecuted: List<AllocationStep>,
    val culledCount: Int,
    val stolenCount: Int,
    val degradedCount: Int,
    val protectedCount: Int,
    val activeTier: VoiceTier,
    val pressure: Float
)

data class VoicePriorityResult(
    val priority: Float,
    val weightW: Float,
    val processingCost: Float
)

/**
 * Manages TDD-033.5 Part B1/B2 voice tiering, pool profiles, locked priority formula,
 * performance-aware weighting `W`, priority reserve accounting, and allocation order.
 *
 * Priority formula (locked):
 * `P = V_effective * (GenreBase * Importance) * W`
 */
class VoiceTieringSystem(
    initialThresholds: VoiceTierThresholds = VoiceTierThresholds(),
    initialHardwareMaxVoices: Int = VoiceBudgetConfig.DEFAULT_MAX_VOICES
) {
    @Volatile var thresholds: VoiceTierThresholds = initialThresholds
    @Volatile var tierSelectionSignal: TierSelectionSignal = TierSelectionSignal.SOUND_COUNT
    @Volatile var lastFrameTimeMs: Float = 8.0f
        private set

    @Volatile var hardwareMaxVoices: Int = initialHardwareMaxVoices.coerceAtLeast(1)
        private set

    @Volatile var autoSelectedProfile: VoicePoolProfile = VoicePoolProfile.LOW
        private set

    @Volatile var playerProfileOverride: VoicePoolProfile? = null
        private set

    @Volatile var lubriciousCustomTarget: Int = initialHardwareMaxVoices.coerceAtLeast(1)
        private set

    /**
     * Reserved capacity protecting UI and critical gameplay sounds from ordinary low-priority voices.
     */
    @Volatile var priorityReserveCount: Int = DEFAULT_PRIORITY_RESERVE
        private set

    @Volatile var activeTier: VoiceTier = VoiceTier.TIER_0
        private set

    private val tierChangeListeners = java.util.concurrent.CopyOnWriteArrayList<(oldTier: VoiceTier, newTier: VoiceTier) -> Unit>()
    private val tierChangeListenerCount = java.util.concurrent.atomic.AtomicInteger(0)

    fun addTierChangeListener(listener: (oldTier: VoiceTier, newTier: VoiceTier) -> Unit): Boolean {
        if (tierChangeListenerCount.get() >= 64) return false
        tierChangeListeners.add(listener)
        tierChangeListenerCount.incrementAndGet()
        return true
    }

    @Volatile var lastAllocationReport: AllocationPassReport = AllocationPassReport(
        stepsExecuted = emptyList(),
        culledCount = 0,
        stolenCount = 0,
        degradedCount = 0,
        protectedCount = 0,
        activeTier = VoiceTier.TIER_0,
        pressure = 0.0f
    )
        private set

    fun updateHardwareMaxVoices(maxVoices: Int) {
        hardwareMaxVoices = maxVoices.coerceAtLeast(1)
        lubriciousCustomTarget = lubriciousCustomTarget.coerceIn(1, hardwareMaxVoices)
    }

    fun applyBenchmarkSelection(
        advertisedMaxVoices: Int,
        stableTestedVoices: Int,
        hasSevereUnderruns: Boolean = false
    ): VoicePoolProfile {
        updateHardwareMaxVoices(advertisedMaxVoices)
        val selected = VoicePoolProfile.selectFromBenchmark(
            advertisedMaxVoices = advertisedMaxVoices,
            stableTestedVoices = stableTestedVoices,
            hasSevereUnderruns = hasSevereUnderruns
        )
        autoSelectedProfile = selected
        return activeProfile()
    }

    fun setPlayerProfileOverride(profile: VoicePoolProfile?, customLubriciousVoices: Int? = null): Int {
        playerProfileOverride = profile
        if (customLubriciousVoices != null) {
            lubriciousCustomTarget = customLubriciousVoices.coerceIn(1, hardwareMaxVoices)
        }
        return resolveTargetVoiceBudget()
    }

    fun activeProfile(): VoicePoolProfile = playerProfileOverride ?: autoSelectedProfile

    fun resolveTargetVoiceBudget(): Int {
        val profile = activeProfile()
        val raw = when (profile) {
            VoicePoolProfile.LUBRICIOUS -> lubriciousCustomTarget
            else -> profile.targetVoices
        }
        return raw.coerceIn(1, hardwareMaxVoices)
    }

    fun setPriorityReserve(count: Int) {
        priorityReserveCount = count.coerceAtLeast(0)
    }

    fun effectiveReserveForBudget(voiceBudget: Int): Int {
        if (voiceBudget <= 1 || priorityReserveCount <= 0) return 0
        // Always leave at least 1 ordinary slot when budget >= 2 so normal sounds can still play
        return min(priorityReserveCount, (voiceBudget - 1).coerceAtLeast(0))
    }

    fun recordFrameTimeMs(frameTimeMs: Float) {
        if (frameTimeMs.isFinite() && frameTimeMs >= 0.0f) {
            lastFrameTimeMs = frameTimeMs
        }
    }

    /**
     * Evaluates the active [VoiceTier] from either [TierSelectionSignal.SOUND_COUNT] (locked default)
     * or [TierSelectionSignal.FRAME_TIME] (player override).
     * When [TierSelectionSignal.FRAME_TIME] is active, slow frames drop tier regardless of sound count.
     */
    fun selectTier(activeSoundCount: Int, frameTimeMs: Float = lastFrameTimeMs): VoiceTier {
        val t = thresholds
        val resolved = when (tierSelectionSignal) {
            TierSelectionSignal.SOUND_COUNT -> when {
                activeSoundCount >= t.tier3SoundCount -> VoiceTier.TIER_3
                activeSoundCount >= t.tier2SoundCount -> VoiceTier.TIER_2
                activeSoundCount >= t.tier1SoundCount -> VoiceTier.TIER_1
                else -> VoiceTier.TIER_0
            }
            TierSelectionSignal.FRAME_TIME -> when {
                frameTimeMs >= t.tier3FrameTimeMs -> VoiceTier.TIER_3
                frameTimeMs >= t.tier2FrameTimeMs -> VoiceTier.TIER_2
                frameTimeMs >= t.tier1FrameTimeMs -> VoiceTier.TIER_1
                else -> VoiceTier.TIER_0
            }
        }
        val previous = activeTier
        activeTier = resolved
        if (previous != resolved && tierChangeListenerCount.get() > 0) {
            for (l in tierChangeListeners) {
                try { l(previous, resolved) } catch (_: Throwable) {}
            }
        }
        return resolved
    }

    /**
     * Computes normalized system pressure in `[0.0, 1.0]` combining voice pool load and frame time.
     */
    fun computePressure(activeSoundCount: Int, voiceBudget: Int, frameTimeMs: Float = lastFrameTimeMs): Float {
        val budgetSafe = voiceBudget.coerceAtLeast(1).toFloat()
        val voicePressure = (activeSoundCount.toFloat() / budgetSafe).coerceIn(0.0f, 1.0f)
        val framePressure = if (frameTimeMs <= thresholds.tier1FrameTimeMs) {
            0.0f
        } else {
            val span = (thresholds.tier3FrameTimeMs - thresholds.tier1FrameTimeMs).coerceAtLeast(1.0f)
            ((frameTimeMs - thresholds.tier1FrameTimeMs) / span).coerceIn(0.0f, 1.0f)
        }
        return when (tierSelectionSignal) {
            TierSelectionSignal.SOUND_COUNT -> max(voicePressure, framePressure * 0.5f).coerceIn(0.0f, 1.0f)
            TierSelectionSignal.FRAME_TIME -> max(framePressure, voicePressure * 0.5f).coerceIn(0.0f, 1.0f)
        }
    }

    /**
     * Normalized audio pressure activation `Q` in `[0.0, 1.0]` (Appendix A3):
     * - Below 70% pressure: `Q = 0`
     * - 70–100% pressure: linear `0 -> 1`
     * - Above 100% pressure: `Q = 1`
     */
    fun computePressureActivationQ(pressure: Float): Float {
        return when {
            pressure < PRESSURE_ACTIVATION_LOW -> 0.0f
            pressure > PRESSURE_ACTIVATION_HIGH -> 1.0f
            else -> ((pressure - PRESSURE_ACTIVATION_LOW) / (PRESSURE_ACTIVATION_HIGH - PRESSURE_ACTIVATION_LOW))
                .coerceIn(0.0f, 1.0f)
        }
    }

    /**
     * Locked performance-aware weighting multiplier `W` (Appendix A3):
     * `W = 1.0 - 0.2 * (C * Q)`, bounded to `[0.8, 1.0]`.
     *
     * At max pressure (`Q = 1.0`): cheap voice (`C = 0.1`) -> `W = 0.98`,
     * expensive voice (`C = 1.0`) -> `W = 0.80`.
     */
    fun computeWeightW(pressure: Float, processingCost: Float): Float {
        val q = computePressureActivationQ(pressure)
        val c = processingCost.coerceIn(0.0f, 1.0f)
        return (1.0f - 0.2f * (c * q)).coerceIn(MIN_WEIGHT_W, MAX_WEIGHT_W)
    }

    /**
     * Estimates normalized processing cost `[0.0, 1.0]` for a voice.
     */
    fun estimateProcessingCost(voice: ActiveVoice): Float {
        var cost = when (voice.voiceTier) {
            VoiceTier.TIER_0 -> 1.0f
            VoiceTier.TIER_1 -> 0.65f
            VoiceTier.TIER_2 -> 0.40f
            VoiceTier.TIER_3 -> 0.20f
        }
        if (voice.position == null) {
            cost *= 0.4f
        }
        if (voice.isSumMixed) {
            cost *= 0.35f
        }
        if (voice.looping) {
            cost *= 0.9f
        }
        return cost.coerceIn(0.05f, 1.0f)
    }

    /**
     * Evaluates locked priority formula:
     * `P = V_effective * (GenreBase * Importance) * W`.
     */
    fun computePriority(
        vEffective: Float,
        genre: SoundGenre,
        importance: Float,
        weightW: Float = 1.0f
    ): Float {
        val safeEff = vEffective.coerceIn(0.0f, 1.0f)
        val safeImp = importance.coerceIn(MIN_IMPORTANCE, MAX_IMPORTANCE)
        val safeW = weightW.coerceAtLeast(0.0f)
        return safeEff * (genre.basePriority * safeImp) * safeW
    }

    fun evaluateVoicePriority(voice: ActiveVoice, pressure: Float): VoicePriorityResult {
        val cost = estimateProcessingCost(voice)
        val w = computeWeightW(pressure, cost)
        val p = computePriority(voice.vEffective, voice.genre, voice.importance, w)
        voice.weightW = w
        voice.priorityScore = p
        return VoicePriorityResult(priority = p, weightW = w, processingCost = cost)
    }

    /**
     * True if [voice] qualifies for the reserved priority allocation that ordinary low-priority
     * voices cannot consume.
     */
    fun isProtectedVoice(voice: ActiveVoice): Boolean {
        return voice.isProtectedPriority ||
            voice.genre.isProtectedByDefault ||
            voice.importance >= PROTECTED_IMPORTANCE_THRESHOLD
    }

    fun isProtectedEvent(genre: SoundGenre, importance: Float, isMusic: Boolean): Boolean {
        return isMusic || genre.isProtectedByDefault || importance >= PROTECTED_IMPORTANCE_THRESHOLD
    }

    /**
     * Executes the locked 4-step resource allocation pass:
     * 1. **CULL** inaudible voices (ATC)
     * 2. **STEAL** lowest-priority individual non-protected voices (if over budget)
     * 3. **DEGRADE** low-priority group members
     * 4. **PROTECT** important UI/gameplay sounds (priority reserve)
     */
    fun runAllocationPass(
        voices: List<ActiveVoice>,
        voiceBudget: Int,
        atcSystem: AtcSystem,
        onStealVoice: (ActiveVoice) -> Unit
    ): AllocationPassReport {
        val steps = ArrayList<AllocationStep>(4)
        val pressure = computePressure(voices.size, voiceBudget, lastFrameTimeMs)
        val tier = selectTier(voices.size, lastFrameTimeMs)

        // Step 1: Cull inaudible voices (ATC)
        steps.add(AllocationStep.CULL)
        var culledCount = 0
        for (v in voices) {
            if (!v.isPlaying) continue
            evaluateVoicePriority(v, pressure)
            if (atcSystem.evaluateVoice(v)) {
                culledCount++
            }
        }

        // Step 2: Steal lowest-priority individual voices when active non-culled count exceeds budget
        steps.add(AllocationStep.STEAL)
        val activeNonCulled = voices.filter { it.isPlaying && !it.isCulledByAtc }
        var stolenCount = 0
        val excess = activeNonCulled.size - voiceBudget
        if (excess > 0) {
            val stealCandidates = activeNonCulled
                .filter { !isProtectedVoice(it) && !it.isSumMixed }
                .sortedWith(compareBy<ActiveVoice> { it.priorityScore }.thenBy { it.handle.id })
            for (victim in stealCandidates) {
                if (stolenCount >= excess) break
                onStealVoice(victim)
                stolenCount++
            }
        }

        // Step 3: Degrade low-priority group members (and apply global tier floor)
        steps.add(AllocationStep.DEGRADE)
        var degradedCount = 0
        for (v in voices) {
            if (!v.isPlaying || v.isCulledByAtc) continue
            val protected = isProtectedVoice(v)
            val targetTier = when {
                protected -> if (tier == VoiceTier.TIER_3) VoiceTier.TIER_1 else VoiceTier.TIER_0
                v.isSumMixed && pressure >= 0.45f -> tier.degraded()
                pressure >= 0.75f && v.priorityScore < LOW_PRIORITY_DEGRADE_THRESHOLD -> tier.degraded()
                else -> tier
            }
            if (targetTier.level > v.voiceTier.level) {
                degradedCount++
            }
            v.voiceTier = targetTier
        }

        // Step 4: Protect important UI / gameplay sounds (reserve capacity)
        steps.add(AllocationStep.PROTECT)
        var protectedCount = 0
        for (v in voices) {
            if (!v.isPlaying) continue
            val isProt = isProtectedVoice(v)
            v.isProtectedPriority = isProt
            if (isProt) {
                protectedCount++
            }
        }

        val report = AllocationPassReport(
            stepsExecuted = steps,
            culledCount = culledCount,
            stolenCount = stolenCount,
            degradedCount = degradedCount,
            protectedCount = protectedCount,
            activeTier = tier,
            pressure = pressure
        )
        lastAllocationReport = report
        return report
    }

    companion object {
        const val MIN_IMPORTANCE = 0.0f
        const val MAX_IMPORTANCE = 10.0f
        const val DEFAULT_IMPORTANCE = 5.0f
        const val PROTECTED_IMPORTANCE_THRESHOLD = 8.0f
        const val DEFAULT_PRIORITY_RESERVE = 8
        const val LOW_PRIORITY_DEGRADE_THRESHOLD = 1.5f
        const val PRESSURE_ACTIVATION_LOW = 0.70f
        const val PRESSURE_ACTIVATION_HIGH = 1.00f
        const val MIN_WEIGHT_W = 0.80f
        const val MAX_WEIGHT_W = 1.00f
    }
}
