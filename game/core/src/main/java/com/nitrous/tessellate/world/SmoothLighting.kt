package com.nitrous.tessellate.world

import kotlin.math.roundToInt

/**
 * TDD-035.7b §2.1 — Smooth lighting preset profiles (`Agony` = high).
 * Changing any Custom knob flips the active profile to [CUSTOM].
 */
enum class SmoothLightingProfile(val wireValue: String, val displayLabel: String) {
    BASIC("basic", "Basic"),
    MEDIUM("medium", "Medium"),
    AGONY("agony", "Agony"),
    CUSTOM("custom", "Custom");

    companion object {
        fun fromWire(raw: String?): SmoothLightingProfile =
            entries.firstOrNull { it.wireValue.equals(raw?.trim(), ignoreCase = true) } ?: MEDIUM
    }
}

/**
 * TDD-035.7b §2.1 — Bounded Block Shape Evaluation mode for smooth lighting.
 * Never simplifies actual block geometry through models.
 */
enum class BlockShapeEvalMode(val wireValue: String, val displayLabel: String) {
    OFF("off", "Off"),
    SIMPLE("simple", "Simple"),
    FULL("full", "Full");

    companion object {
        fun fromWire(raw: String?): BlockShapeEvalMode =
            entries.firstOrNull { it.wireValue.equals(raw?.trim(), ignoreCase = true) } ?: SIMPLE
    }
}

/**
 * Bounded smooth lighting configuration consumed by [ChunkGeometryBuilder] and [ParallelChunkMesher].
 *
 * Notice there are intentionally NO radius/strength multipliers that could push smooth lighting
 * into full-bright-on-darkness; every light output stays strictly bounded to `[Chunk.MIN_LIGHT..Chunk.MAX_LIGHT]`.
 *
 * Honest note on [bitwiseSimd]: true 128-lane NEON bitwise SIMD lighting requires a bitboard
 * chunk representation (parked in the attic). When enabled alongside `enableSimd`, this selects
 * the deterministic integer-packed, ART auto-vectorizable fast blend lane.
 */
data class SmoothLightingConfig(
    val enabled: Boolean = true,
    val profile: SmoothLightingProfile = SmoothLightingProfile.MEDIUM,
    val interpolation: Boolean = true,
    val blockShapeEvaluation: BlockShapeEvalMode = BlockShapeEvalMode.SIMPLE,
    val bitwiseOptimization: Boolean = false,
    val bitwiseSimd: Boolean = false
) {
    companion object {
        /** Fixed preset values for each non-Custom profile. */
        fun forProfile(
            profile: SmoothLightingProfile,
            enabled: Boolean = true,
            simdMasterEnabled: Boolean = false
        ): SmoothLightingConfig = when (profile) {
            SmoothLightingProfile.BASIC -> SmoothLightingConfig(
                enabled = enabled,
                profile = SmoothLightingProfile.BASIC,
                interpolation = false,
                blockShapeEvaluation = BlockShapeEvalMode.OFF,
                bitwiseOptimization = false,
                bitwiseSimd = false
            )
            SmoothLightingProfile.MEDIUM -> SmoothLightingConfig(
                enabled = enabled,
                profile = SmoothLightingProfile.MEDIUM,
                interpolation = true,
                blockShapeEvaluation = BlockShapeEvalMode.SIMPLE,
                bitwiseOptimization = false,
                bitwiseSimd = false
            )
            SmoothLightingProfile.AGONY -> SmoothLightingConfig(
                enabled = enabled,
                profile = SmoothLightingProfile.AGONY,
                interpolation = true,
                blockShapeEvaluation = BlockShapeEvalMode.FULL,
                bitwiseOptimization = true,
                bitwiseSimd = simdMasterEnabled
            )
            SmoothLightingProfile.CUSTOM -> SmoothLightingConfig(
                enabled = enabled,
                profile = SmoothLightingProfile.CUSTOM
            )
        }

        /**
         * Returns [SmoothLightingProfile.CUSTOM] whenever any knob diverges from [currentProfile]'s
         * locked preset — ensuring changing any Custom knob flips the profile instantly to `Custom`.
         */
        fun resolveProfileForKnobs(
            currentProfile: SmoothLightingProfile,
            interpolation: Boolean,
            blockShapeEvaluation: BlockShapeEvalMode,
            bitwiseOptimization: Boolean,
            bitwiseSimd: Boolean,
            simdMasterEnabled: Boolean
        ): SmoothLightingProfile {
            if (currentProfile == SmoothLightingProfile.CUSTOM) return SmoothLightingProfile.CUSTOM
            val expected = forProfile(currentProfile, simdMasterEnabled = simdMasterEnabled)
            val matches = expected.interpolation == interpolation &&
                expected.blockShapeEvaluation == blockShapeEvaluation &&
                expected.bitwiseOptimization == bitwiseOptimization &&
                expected.bitwiseSimd == bitwiseSimd
            return if (matches) currentProfile else SmoothLightingProfile.CUSTOM
        }
    }
}

/**
 * Pure-JVM, allocation-free lighting & AO math helpers for [ChunkGeometryBuilder].
 * Implements:
 * - Integer-packed 4-corner light & AO signatures
 * - Deterministic fixed-point bitwise averaging (cross-device identical, slightly quantized)
 * - JVM/ART auto-vectorizable primitive blend loops
 */
object SmoothLightingMath {
    const val LIGHT_BIAS: Int = 16
    const val MAX_LIGHT_BIASED: Int = 32

    /** Vertex shade multipliers for AO levels 0..3 (0 = unoccluded, 3 = deepest corner). */
    val AO_SHADE_FACTORS: FloatArray = floatArrayOf(1.0f, 0.82f, 0.66f, 0.50f)

    /** Fixed-point Q8 AO shade multipliers (`factor * 256`) for deterministic integer math. */
    val AO_SHADE_Q8: IntArray = intArrayOf(256, 210, 169, 128)

    /** Evaluates classic voxel corner AO level (`0..3`) from side1, side2, corner occlusion flags. */
    @Suppress("NOTHING_TO_INLINE")
    inline fun computeCornerAoLevel(side1Opaque: Boolean, side2Opaque: Boolean, cornerOpaque: Boolean): Int {
        return if (side1Opaque && side2Opaque) {
            3
        } else {
            (if (side1Opaque) 1 else 0) +
                (if (side2Opaque) 1 else 0) +
                (if (cornerOpaque) 1 else 0)
        }
    }

    /**
     * Averages 4 biased light samples (`0..32`) strictly bounded to `[0..32]`.
     *
     * When [useBitwise] is true, uses deterministic fixed-point integer shift/add (`(sum + 2) ushr 2`)
     * so results are bit-identical across every CPU/JVM device (quantized to integer light steps).
     * When false, uses standard float averaging rounded to nearest integer.
     */
    fun averageCornerLightBiased(
        l0: Int,
        l1: Int,
        l2: Int,
        l3: Int,
        useBitwise: Boolean
    ): Int {
        val raw = if (useBitwise) {
            // Deterministic fixed-point bitwise divide-by-4 with half-up rounding
            (l0 + l1 + l2 + l3 + 2) ushr 2
        } else {
            ((l0 + l1 + l2 + l3) * 0.25f).roundToInt()
        }
        return raw.coerceIn(0, MAX_LIGHT_BIASED)
    }

    /**
     * Full-mode corner evaluation weighted by neighbor shape openness (`0..256` Q8):
     * opaque neighbors contribute 0 weight, cutout/non-full shapes contribute partial weight (`192`),
     * and open air contributes full weight (`256`). Still strictly bounded — never amplifies light!
     */
    fun weightedCornerLightBiased(
        l0: Int, w0: Int,
        l1: Int, w1: Int,
        l2: Int, w2: Int,
        l3: Int, w3: Int,
        useBitwise: Boolean
    ): Int {
        val weightSum = w0 + w1 + w2 + w3
        if (weightSum <= 0) return l0.coerceIn(0, MAX_LIGHT_BIASED)
        val raw = if (useBitwise) {
            // Fixed-point integer weighted average (quantized, deterministic across devices)
            val weighted = (l0 * w0) + (l1 * w1) + (l2 * w2) + (l3 * w3)
            ((weighted + (weightSum ushr 1)) / weightSum)
        } else {
            val weighted = (l0 * w0 + l1 * w1 + l2 * w2 + l3 * w3).toFloat()
            (weighted / weightSum.toFloat()).roundToInt()
        }
        return raw.coerceIn(0, MAX_LIGHT_BIASED)
    }

    /** Packs 4 byte values (e.g., 4 corner lights or 4 corner AO levels) into one 32-bit Int. */
    @Suppress("NOTHING_TO_INLINE")
    inline fun pack4(c0: Int, c1: Int, c2: Int, c3: Int): Int {
        return (c0 and 0xFF) or
            ((c1 and 0xFF) shl 8) or
            ((c2 and 0xFF) shl 16) or
            ((c3 and 0xFF) shl 24)
    }

    /** Combines face directional shade (`0..255`) with corner AO level (`0..3`). */
    fun applyAoToShadeByte(baseShadeByte: Int, aoLevel: Int, useBitwise: Boolean): Int {
        val clampedAo = aoLevel.coerceIn(0, 3)
        return if (useBitwise) {
            ((baseShadeByte * AO_SHADE_Q8[clampedAo]) ushr 8).coerceIn(0, 255)
        } else {
            (baseShadeByte * AO_SHADE_FACTORS[clampedAo]).roundToInt().coerceIn(0, 255)
        }
    }

    /**
     * JVM/ART auto-vectorizable batch blend for integer-packed light arrays.
     * Writes smoothed biased light values into [outBlended] with zero heap allocations.
     */
    fun batchBlendLightBitwise(
        c0: IntArray,
        c1: IntArray,
        c2: IntArray,
        c3: IntArray,
        outBlended: IntArray,
        count: Int
    ) {
        val n = minOf(count, c0.size, c1.size, c2.size, c3.size, outBlended.size)
        for (i in 0 until n) {
            val avg = (c0[i] + c1[i] + c2[i] + c3[i] + 2) ushr 2
            outBlended[i] = if (avg < 0) 0 else if (avg > MAX_LIGHT_BIASED) MAX_LIGHT_BIASED else avg
        }
    }
}

/**
 * TDD-035.7b §3.2 — Separate texture minification filter setting.
 */
enum class MinificationFilterMode(val wireValue: String, val displayLabel: String) {
    NEAREST("nearest", "Nearest"),
    BILINEAR("bilinear", "Bilinear"),
    TRILINEAR("trilinear", "Trilinear");

    companion object {
        fun fromWire(raw: String?): MinificationFilterMode =
            entries.firstOrNull { it.wireValue.equals(raw?.trim(), ignoreCase = true) } ?: TRILINEAR
    }
}

/**
 * TDD-035.7b §3.2 — Separate texture magnification filter setting.
 */
enum class MagnificationFilterMode(val wireValue: String, val displayLabel: String) {
    NEAREST("nearest", "Nearest"),
    BILINEAR("bilinear", "Bilinear");

    companion object {
        fun fromWire(raw: String?): MagnificationFilterMode =
            entries.firstOrNull { it.wireValue.equals(raw?.trim(), ignoreCase = true) } ?: NEAREST
    }
}
