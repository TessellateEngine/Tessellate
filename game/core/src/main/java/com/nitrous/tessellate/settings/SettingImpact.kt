package com.nitrous.tessellate.settings

import kotlin.math.roundToInt

/**
 * Qualitative three-axis impact metadata for [SettingDefinition] (TDD-035.5b §3).
 *
 * Labels are strictly engine-owned via [ImpactLadder]; modders only declare
 * numeric label indices (`0..15`) or [Variable] and never supply custom label text.
 * Labels represent a device-independent qualitative estimate, not a measured promise.
 */
sealed class SettingImpact {
    /**
     * Linearly interpolates the setting's current value across its declared `[min, max]`
     * range onto `[minLabel, maxLabel]` in `0..15`, rounding to nearest and clamping.
     */
    data class Range(val minLabel: Int, val maxLabel: Int) : SettingImpact() {
        val safeMin: Int = minLabel.coerceIn(ImpactLadder.MIN_INDEX, ImpactLadder.MAX_INDEX)
        val safeMax: Int = maxLabel.coerceIn(ImpactLadder.MIN_INDEX, ImpactLadder.MAX_INDEX)
    }

    /**
     * Impact depends heavily on hardware/scene/content; rendered without a numeric ladder claim.
     */
    data object Variable : SettingImpact()

    fun resolve(value: Any?, min: Double?, max: Double?): ResolvedImpact {
        return when (this) {
            is Variable -> ResolvedImpact(
                isVariable = true,
                labelIndex = -1,
                label = ImpactLadder.VARIABLE_LABEL
            )
            is Range -> {
                val numeric = when (value) {
                    is Number -> value.toDouble()
                    is Boolean -> if (value) 1.0 else 0.0
                    is String -> value.toDoubleOrNull()
                    else -> null
                }
                val effMin = if (value is Boolean) 0.0 else min
                val effMax = if (value is Boolean) 1.0 else max
                val idx = ImpactLadder.interpolateIndex(
                    value = numeric,
                    min = effMin,
                    max = effMax,
                    minLabel = safeMin,
                    maxLabel = safeMax
                )
                ResolvedImpact(
                    isVariable = false,
                    labelIndex = idx,
                    label = ImpactLadder.labelFor(idx)
                )
            }
        }
    }
}

data class ResolvedImpact(
    val isVariable: Boolean,
    val labelIndex: Int,
    val label: String
)

/**
 * Engine-owned 16-label qualitative impact ladder (0..15).
 */
object ImpactLadder {
    const val MIN_INDEX: Int = 0
    const val MAX_INDEX: Int = 15
    const val VARIABLE_LABEL: String = "Variable"
    const val VANILLA_DESCRIPTION_PLACEHOLDER: String = "Option Changes thing lmao TBD"

    val LABELS: List<String> = listOf(
        "Indistinguishable", // 0
        "Negligible",        // 1
        "Barely Noticeable", // 2
        "Minor",             // 3
        "Noticeable",        // 4
        "Moderate",          // 5
        "Measurable",        // 6
        "Significant",       // 7
        "Substantial",       // 8
        "Heavy",             // 9
        "Severe",            // 10
        "Absurd",            // 11
        "Excessive",         // 12
        "Calamitous",        // 13
        "Why",               // 14
        "Why The HELL"       // 15
    )

    fun labelFor(index: Int): String = LABELS[index.coerceIn(MIN_INDEX, MAX_INDEX)]

    /**
     * Maps [value] within `[min, max]` to `[minLabel, maxLabel]`, rounding to nearest integer
     * and clamping strictly to `0..15`. Falls back to [minLabel] if range is missing/degenerate.
     */
    fun interpolateIndex(
        value: Double?,
        min: Double?,
        max: Double?,
        minLabel: Int,
        maxLabel: Int
    ): Int {
        val lo = minLabel.coerceIn(MIN_INDEX, MAX_INDEX)
        val hi = maxLabel.coerceIn(MIN_INDEX, MAX_INDEX)
        if (value == null || !value.isFinite() || min == null || max == null || !min.isFinite() || !max.isFinite()) {
            return lo
        }
        val span = max - min
        if (span <= 0.0) {
            return lo
        }
        val t = ((value - min) / span).coerceIn(0.0, 1.0)
        val raw = lo + (hi - lo) * t
        return raw.roundToInt().coerceIn(MIN_INDEX, MAX_INDEX)
    }

    /**
     * Parses a mod-supplied impact declaration using strictly numeric indices (0..15)
     * or `"variable"`. Returns `null` if a caller attempts to pass custom label strings.
     */
    fun parseRangeOrVariable(minLabel: Any?, maxLabel: Any?): SettingImpact? {
        if (minLabel is String && minLabel.trim().equals("variable", ignoreCase = true)) {
            return SettingImpact.Variable
        }
        val lo = (minLabel as? Number)?.toDouble() ?: return null
        val hi = (maxLabel as? Number)?.toDouble() ?: return null
        if (!lo.isFinite() || !hi.isFinite()) return null
        if (lo % 1.0 != 0.0 || hi % 1.0 != 0.0) return null
        val loInt = lo.toInt()
        val hiInt = hi.toInt()
        if (loInt !in MIN_INDEX..MAX_INDEX || hiInt !in MIN_INDEX..MAX_INDEX) return null
        return SettingImpact.Range(loInt, hiInt)
    }
}

/**
 * Depth-precision guard preventing extreme far/near ratios that cause severe Z-fighting
 * (TDD-035.5b §2).
 */
object NearFarRatioGuard {
    const val MIN_NEAR: Float = 0.05f
    const val MAX_NEAR: Float = 0.5f
    const val MIN_FAR: Float = 64f
    const val MAX_FAR: Float = 640f
    const val MAX_FAR_NEAR_RATIO: Float = 10_000f

    data class ClampedPlanes(
        val near: Float,
        val far: Float,
        val wasAdjusted: Boolean
    ) {
        val ratio: Float get() = far / near
    }

    fun recommendedFarForRenderDistance(renderDistanceChunks: Int): Float {
        val rd = renderDistanceChunks.coerceIn(GameSettings.RENDER_DISTANCE_RANGE.first, GameSettings.RENDER_DISTANCE_RANGE.last)
        return maxOf(250f, rd * 16f * 1.6f).coerceIn(MIN_FAR, MAX_FAR)
    }

    fun guard(candidateNear: Float, candidateFar: Float, renderDistanceChunks: Int): ClampedPlanes {
        val safeNearInput = if (candidateNear.isFinite()) candidateNear else 0.1f
        val rdFarCap = recommendedFarForRenderDistance(renderDistanceChunks)
        val safeFarInput = if (candidateFar.isFinite()) candidateFar else rdFarCap

        var near = safeNearInput.coerceIn(MIN_NEAR, MAX_NEAR)
        var far = safeFarInput.coerceIn(MIN_FAR, rdFarCap)

        if (far / near > MAX_FAR_NEAR_RATIO) {
            val minSafeNear = (far / MAX_FAR_NEAR_RATIO).coerceIn(MIN_NEAR, MAX_NEAR)
            near = maxOf(near, minSafeNear)
            if (far / near > MAX_FAR_NEAR_RATIO) {
                far = (near * MAX_FAR_NEAR_RATIO).coerceIn(MIN_FAR, rdFarCap)
            }
        }
        val adjusted = near != candidateNear || far != candidateFar
        return ClampedPlanes(near = near, far = far, wasAdjusted = adjusted)
    }
}
