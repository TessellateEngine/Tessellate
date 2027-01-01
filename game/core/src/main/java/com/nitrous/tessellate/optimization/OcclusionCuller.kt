package com.nitrous.tessellate.optimization

/**
 * TDD-034b Section 1.1 — Occlusion culling mode (player setting).
 * Default is [HIERARCHY_FROM_EXISTING_DEPTH] (no extra pre-pass).
 */
enum class OcclusionMode(val displayName: String) {
    HIERARCHY_FROM_EXISTING_DEPTH("Hierarchy from existing depth"),
    DEPTH_PRE_PASS("Depth pre-pass (testing)")
}

enum class OcclusionBackend {
    HI_Z,
    CONSERVATIVE_DEPTH_FALLBACK
}

data class ScreenSpaceBounds(
    val minX: Int,
    val minY: Int,
    val maxX: Int,
    val maxY: Int,
    val nearestDepth: Float
)

/**
 * Hierarchical Z-buffer (Hi-Z) pyramid storing conservative **maximum** (farthest) depth
 * per mip tile. False negatives (drawing hidden geometry) are strictly preferred over
 * false positives (culling visible geometry).
 */
class HiZDepthPyramid(
    val baseWidth: Int,
    val baseHeight: Int
) {
    private val levels: ArrayList<FloatArray> = ArrayList()
    private val levelWidths: IntArray
    private val levelHeights: IntArray

    init {
        var w = baseWidth.coerceAtLeast(1)
        var h = baseHeight.coerceAtLeast(1)
        val widths = ArrayList<Int>()
        val heights = ArrayList<Int>()
        var mipSteps = 0
        while (mipSteps < MAX_MIP_LEVELS) {
            mipSteps++
            widths.add(w)
            heights.add(h)
            levels.add(FloatArray(w * h) { 1.0f })
            if (w == 1 && h == 1) break
            w = (w + 1) / 2
            h = (h + 1) / 2
        }
        levelWidths = widths.toIntArray()
        levelHeights = heights.toIntArray()
    }

    val mipCount: Int get() = levels.size

    fun buildFromDepthBuffer(baseDepth: FloatArray) {
        val level0 = levels[0]
        val copyLen = minOf(level0.size, baseDepth.size)
        System.arraycopy(baseDepth, 0, level0, 0, copyLen)
        for (i in copyLen until level0.size) {
            level0[i] = 1.0f
        }

        for (lvl in 1 until levels.size) {
            val prev = levels[lvl - 1]
            val prevW = levelWidths[lvl - 1]
            val prevH = levelHeights[lvl - 1]
            val cur = levels[lvl]
            val curW = levelWidths[lvl]
            val curH = levelHeights[lvl]

            for (y in 0 until curH) {
                val py0 = (y * 2).coerceAtMost(prevH - 1)
                val py1 = (y * 2 + 1).coerceAtMost(prevH - 1)
                for (x in 0 until curW) {
                    val px0 = (x * 2).coerceAtMost(prevW - 1)
                    val px1 = (x * 2 + 1).coerceAtMost(prevW - 1)
                    val d0 = prev[py0 * prevW + px0]
                    val d1 = prev[py0 * prevW + px1]
                    val d2 = prev[py1 * prevW + px0]
                    val d3 = prev[py1 * prevW + px1]
                    cur[y * curW + x] = maxOf(maxOf(d0, d1), maxOf(d2, d3))
                }
            }
        }
    }

    /**
     * Conservative test: returns `true` ONLY when [bounds].nearestDepth is strictly behind
     * the farthest occluder depth covering the entire projected screen footprint.
     */
    fun isBoxOccluded(bounds: ScreenSpaceBounds): Boolean {
        if (bounds.maxX < 0 || bounds.maxY < 0 || bounds.minX >= baseWidth || bounds.minY >= baseHeight) {
            return false // Off-screen is frustum culling's job, not occlusion
        }
        val clampedMinX = bounds.minX.coerceIn(0, baseWidth - 1)
        val clampedMaxX = bounds.maxX.coerceIn(clampedMinX, baseWidth - 1)
        val clampedMinY = bounds.minY.coerceIn(0, baseHeight - 1)
        val clampedMaxY = bounds.maxY.coerceIn(clampedMinY, baseHeight - 1)

        val span = maxOf(clampedMaxX - clampedMinX + 1, clampedMaxY - clampedMinY + 1)
        var lvl = 0
        var s = span
        while (s > 2 && lvl < levels.lastIndex) {
            s = (s + 1) / 2
            lvl++
        }

        val scale = 1 shl lvl
        val lw = levelWidths[lvl]
        val lh = levelHeights[lvl]
        val tx0 = (clampedMinX / scale).coerceIn(0, lw - 1)
        val tx1 = (clampedMaxX / scale).coerceIn(tx0, lw - 1)
        val ty0 = (clampedMinY / scale).coerceIn(0, lh - 1)
        val ty1 = (clampedMaxY / scale).coerceIn(ty0, lh - 1)

        val depth = levels[lvl]
        var maxOccluderDepth = 0.0f
        for (ty in ty0..ty1) {
            val row = ty * lw
            for (tx in tx0..tx1) {
                val d = depth[row + tx]
                if (d > maxOccluderDepth) {
                    maxOccluderDepth = d
                }
            }
        }
        // Conservative epsilon keeps borderline silhouettes visible
        return bounds.nearestDepth > (maxOccluderDepth + DEPTH_EPSILON)
    }

    companion object {
        const val DEPTH_EPSILON = 1e-4f
        const val MAX_MIP_LEVELS = 32
    }
}

/**
 * Gated chunk-level and face-level occlusion culler (TDD-034b Section 1.1).
 * Disabled by default until benchmark confirmation passes.
 */
class ConservativeOcclusionCuller(
    var enabled: Boolean = false,
    var mode: OcclusionMode = OcclusionMode.HIERARCHY_FROM_EXISTING_DEPTH,
    var backend: OcclusionBackend = OcclusionBackend.HI_Z
) {
    var testedChunksCount: Long = 0L
        private set
    var culledChunksCount: Long = 0L
        private set
    var testedFacesCount: Long = 0L
        private set
    var culledFacesCount: Long = 0L
        private set
    var fallbackReason: String? = null
        private set

    fun fallbackToConservativeDepth(reason: String) {
        backend = OcclusionBackend.CONSERVATIVE_DEPTH_FALLBACK
        fallbackReason = reason
    }

    fun resetFrameStats() {
        testedChunksCount = 0L
        culledChunksCount = 0L
        testedFacesCount = 0L
        culledFacesCount = 0L
    }

    /**
     * Chunk-level conservative occlusion test.
     * Transparent/cutout passes skip aggressive culling to preserve rendering order guarantees.
     */
    fun shouldCullChunk(
        pyramid: HiZDepthPyramid?,
        bounds: ScreenSpaceBounds,
        isTransparentOrCutoutPass: Boolean = false
    ): Boolean {
        if (!enabled || pyramid == null || isTransparentOrCutoutPass) return false
        testedChunksCount++
        val occluded = when (backend) {
            OcclusionBackend.HI_Z -> pyramid.isBoxOccluded(bounds)
            OcclusionBackend.CONSERVATIVE_DEPTH_FALLBACK -> {
                // Fallback is strictly more conservative (extra depth margin)
                pyramid.isBoxOccluded(
                    bounds.copy(nearestDepth = bounds.nearestDepth - CONSERVATIVE_FALLBACK_MARGIN)
                )
            }
        }
        if (occluded) {
            culledChunksCount++
        }
        return occluded
    }

    /**
     * Face-level conservative occlusion test against a nearer opaque occluder.
     */
    fun shouldCullFace(
        faceNearestDepth: Float,
        occluderFarthestDepth: Float,
        isTransparentOrCutoutFace: Boolean = false
    ): Boolean {
        if (!enabled || isTransparentOrCutoutFace) return false
        testedFacesCount++
        val margin = if (backend == OcclusionBackend.CONSERVATIVE_DEPTH_FALLBACK) {
            CONSERVATIVE_FALLBACK_MARGIN
        } else {
            HiZDepthPyramid.DEPTH_EPSILON
        }
        val occluded = faceNearestDepth > (occluderFarthestDepth + margin)
        if (occluded) {
            culledFacesCount++
        }
        return occluded
    }

    companion object {
        const val CONSERVATIVE_FALLBACK_MARGIN = 0.01f
    }
}
