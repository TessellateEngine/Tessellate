package com.nitrous.tessellate.audio

import java.util.concurrent.ConcurrentHashMap

/**
 * Adaptive sample-rate quality tiers (TDD-033.5 Part C1).
 *
 * Strictly separated from `V_original` and `V_effective`: this tier controls only
 * processing fidelity and anti-alias cutoff, never mutating voice volumes.
 */
enum class SampleRateTier(
    val tierIndex: Int,
    val sampleRateHz: Int,
    val wireName: String
) {
    TIER_48K(0, 48000, "48k"),
    TIER_36K(1, 36000, "36k"),
    TIER_24K(2, 24000, "24k"),
    TIER_12K(3, 12000, "12k"),
    CULLED(4, 0, "culled");

    val isPlayable: Boolean get() = sampleRateHz > 0

    companion object {
        fun fromIndex(index: Int): SampleRateTier =
            entries.firstOrNull { it.tierIndex == index } ?: TIER_48K
    }
}

/**
 * Configurable asymmetric hysteresis boundaries for [AdaptiveSampleRateSystem].
 *
 * Locked defaults (TDD-033.5 Part C1):
 * - 48/36: downshift `< 25%`, upshift `> 27%`
 * - 36/24: downshift `< 15%`, upshift `> 17%`
 * - 24/12: downshift `< 5%`,  upshift `> 6%`
 * - 12/cull: downshift `< 3%`, upshift `> 4%`
 */
data class AdaptiveRateThresholds(
    val down48To36: Float = 0.25f,
    val up36To48: Float = 0.27f,
    val down36To24: Float = 0.15f,
    val up24To36: Float = 0.17f,
    val down24To12: Float = 0.05f,
    val up12To24: Float = 0.06f,
    val down12ToCull: Float = 0.03f,
    val upCullTo12: Float = 0.04f
) {
    fun normalized(): AdaptiveRateThresholds {
        val dCull = down12ToCull.coerceIn(0.0f, 0.20f)
        val uCull = upCullTo12.coerceIn(dCull, 0.25f)
        val d12 = down24To12.coerceIn(uCull, 0.40f)
        val u12 = up12To24.coerceIn(d12, 0.45f)
        val d24 = down36To24.coerceIn(u12, 0.60f)
        val u24 = up24To36.coerceIn(d24, 0.65f)
        val d36 = down48To36.coerceIn(u24, 0.90f)
        val u36 = up36To48.coerceIn(d36, 1.0f)
        return copy(
            down48To36 = d36,
            up36To48 = u36,
            down36To24 = d24,
            up24To36 = u24,
            down24To12 = d12,
            up12To24 = u12,
            down12ToCull = dCull,
            upCullTo12 = uCull
        )
    }
}

/**
 * Selects per-voice [SampleRateTier] from `V_effective` using nearest-tier rounding,
 * asymmetric hysteresis, safe mixer-boundary staging, optional performance mode,
 * fixed 48 kHz Music exemption, and per-genre 12 kHz exclusion hooks.
 *
 * Invariant: **Consumes `V_effective`; NEVER modifies `V_original` or `V_effective`.**
 */
class AdaptiveSampleRateSystem(
    initialThresholds: AdaptiveRateThresholds = AdaptiveRateThresholds(),
    @Volatile var performanceMode: Boolean = false
) {
    @Volatile
    var thresholds: AdaptiveRateThresholds = initialThresholds.normalized()
        private set

    /**
     * Genres excluded from the lowest (`12 kHz`) tier (e.g., if perceptual testing reveals
     * unacceptable detail loss on a specific category). Floors them at `24 kHz` while playable.
     */
    private val excludedFromLowestTier: MutableSet<SoundGenre> = ConcurrentHashMap.newKeySet()

    @Volatile
    var safeBoundaryTransitionCount: Long = 0L
        private set

    fun configureThresholds(newThresholds: AdaptiveRateThresholds): AdaptiveRateThresholds {
        val safe = newThresholds.normalized()
        thresholds = safe
        return safe
    }

    fun setGenreExcludedFromLowestTier(genre: SoundGenre, excluded: Boolean) {
        if (excluded) {
            excludedFromLowestTier.add(genre)
        } else {
            excludedFromLowestTier.remove(genre)
        }
    }

    fun isGenreExcludedFromLowestTier(genre: SoundGenre): Boolean =
        excludedFromLowestTier.contains(genre)

    /**
     * Contiguous nearest-tier selection with locked rounding rules:
     * - Upper boundaries round **down** (`25.1% -> 25% -> 36 kHz`, `14.x% -> 24 kHz`, `4.x% -> 12 kHz`).
     * - Lower boundary rounds **up** (`3.5% -> 4% -> 12 kHz`).
     *
     * Table:
     * - `100%–26%`: 48 kHz
     * - `25%–15%`:  36 kHz
     * - `14%–5%`:   24 kHz
     * - `4%–3%`:    12 kHz
     * - `< 3%`:     Culled
     */
    fun selectContiguousTier(vEffective: Float): SampleRateTier {
        val pct = vEffective.coerceIn(0.0f, 1.0f) * 100.0f
        return when {
            pct >= 26.0f -> SampleRateTier.TIER_48K
            pct >= 15.0f -> SampleRateTier.TIER_36K // includes 25.x% rounded down to 25%
            pct >= 5.0f -> SampleRateTier.TIER_24K  // includes 14.x% rounded down to 14%
            pct >= 3.0f -> SampleRateTier.TIER_12K  // includes 4.x% rounded down & 3.5% rounded up to 4%
            else -> SampleRateTier.CULLED
        }
    }

    /**
     * Selects the next [SampleRateTier] from [currentTier] and [vEffective] applying
     * asymmetric hysteresis (and optional [performanceMode] hold-until-crossed behavior).
     */
    fun selectNextTier(
        currentTier: SampleRateTier,
        vEffective: Float,
        isMusic: Boolean = false,
        genre: SoundGenre = SoundGenre.OTHER
    ): SampleRateTier {
        // Music is ALWAYS fixed at 48 kHz (excluded from adaptive tiers).
        if (isMusic || genre == SoundGenre.MUSIC) {
            return SampleRateTier.TIER_48K
        }

        val v = vEffective.coerceIn(0.0f, 1.0f)
        val t = thresholds
        val rawNext = when (currentTier) {
            SampleRateTier.TIER_48K -> when {
                v < t.down12ToCull -> SampleRateTier.CULLED
                v < t.down24To12 -> SampleRateTier.TIER_12K
                v < t.down36To24 -> SampleRateTier.TIER_24K
                v < t.down48To36 -> SampleRateTier.TIER_36K
                else -> SampleRateTier.TIER_48K
            }
            SampleRateTier.TIER_36K -> when {
                v > t.up36To48 -> SampleRateTier.TIER_48K
                v < t.down12ToCull -> SampleRateTier.CULLED
                v < t.down24To12 -> SampleRateTier.TIER_12K
                v < t.down36To24 -> SampleRateTier.TIER_24K
                else -> SampleRateTier.TIER_36K
            }
            SampleRateTier.TIER_24K -> when {
                v > t.up36To48 -> SampleRateTier.TIER_48K
                v > t.up24To36 -> SampleRateTier.TIER_36K
                v < t.down12ToCull -> SampleRateTier.CULLED
                v < t.down24To12 -> SampleRateTier.TIER_12K
                else -> SampleRateTier.TIER_24K
            }
            SampleRateTier.TIER_12K -> when {
                v > t.up36To48 -> SampleRateTier.TIER_48K
                v > t.up24To36 -> SampleRateTier.TIER_36K
                v > t.up12To24 -> SampleRateTier.TIER_24K
                v < t.down12ToCull -> SampleRateTier.CULLED
                else -> SampleRateTier.TIER_12K
            }
            SampleRateTier.CULLED -> when {
                v > t.up36To48 -> SampleRateTier.TIER_48K
                v > t.up24To36 -> SampleRateTier.TIER_36K
                v > t.up12To24 -> SampleRateTier.TIER_24K
                v > t.upCullTo12 -> SampleRateTier.TIER_12K
                else -> SampleRateTier.CULLED
            }
        }

        // In performance mode, strictly hold previous tier unless crossing completely into a known tier band.
        val afterMode = if (performanceMode && rawNext != currentTier) {
            when (rawNext) {
                SampleRateTier.TIER_48K -> if (v >= t.up36To48) rawNext else currentTier
                SampleRateTier.TIER_36K -> if (v <= t.down48To36 || v >= t.up24To36) rawNext else currentTier
                SampleRateTier.TIER_24K -> if (v <= t.down36To24 || v >= t.up12To24) rawNext else currentTier
                SampleRateTier.TIER_12K -> if (v <= t.down24To12 || v >= t.upCullTo12) rawNext else currentTier
                SampleRateTier.CULLED -> if (v <= t.down12ToCull) rawNext else currentTier
            }
        } else {
            rawNext
        }

        // Honor perceptual lowest-tier exclusion hook for categories that lose unacceptable detail at 12 kHz
        return if (afterMode == SampleRateTier.TIER_12K && excludedFromLowestTier.contains(genre)) {
            SampleRateTier.TIER_24K
        } else {
            afterMode
        }
    }

    /**
     * Stages a pending tier update for [voice] WITHOUT altering `vOriginal` or `vEffective`.
     * The staged tier is committed only at a safe mixer block boundary via [commitPendingTransition].
     */
    fun stageVoiceTransition(voice: ActiveVoice): SampleRateTier {
        val isMusic = voice.isMusic || voice.genre == SoundGenre.MUSIC || voice.category == SoundCategory.MUSIC
        val current = voice.activeSampleRateTier
        val next = if (!voice.hasInitializedSampleRateTier) {
            voice.hasInitializedSampleRateTier = true
            val initial = if (isMusic) {
                SampleRateTier.TIER_48K
            } else {
                val base = selectContiguousTier(voice.vEffective)
                if (base == SampleRateTier.TIER_12K && excludedFromLowestTier.contains(voice.genre)) {
                    SampleRateTier.TIER_24K
                } else {
                    base
                }
            }
            initial
        } else {
            selectNextTier(
                currentTier = current,
                vEffective = voice.vEffective,
                isMusic = isMusic,
                genre = voice.genre
            )
        }

        voice.pendingSampleRateTier = if (next != current) next else null
        return next
    }

    /**
     * Commits any prepared pending tier transition at a safe mixer block boundary.
     * Never called mid-buffer. Keeps previous tier until the new tier is ready.
     * Returns `true` if a tier transition was committed on this boundary.
     */
    fun commitPendingTransition(voice: ActiveVoice): Boolean {
        val pending = voice.pendingSampleRateTier ?: return false
        voice.pendingSampleRateTier = null
        val changed = pending != voice.activeSampleRateTier
        if (changed) {
            voice.activeSampleRateTier = pending
            voice.sampleRateTier = pending.tierIndex
            safeBoundaryTransitionCount++
        }
        return changed
    }

    /**
     * Convenience helper called at a safe mixer block boundary: stages then commits atomically
     * before sample synthesis for the block begins.
     */
    fun updateAtSafeMixerBoundary(voice: ActiveVoice): SampleRateTier {
        stageVoiceTransition(voice)
        commitPendingTransition(voice)
        // Always ensure sampleRateTier mirrors activeSampleRateTier
        voice.sampleRateTier = voice.activeSampleRateTier.tierIndex
        return voice.activeSampleRateTier
    }
}
