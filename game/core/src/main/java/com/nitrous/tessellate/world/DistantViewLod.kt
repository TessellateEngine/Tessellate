package com.nitrous.tessellate.world

import com.nitrous.tessellate.settings.GameSettings
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * TDD-035.6 §5 — Leaves quality cycling modes.
 */
enum class LeavesQualityMode(val wireValue: String, val displayLabel: String) {
    DEFAULT("default", "Default"),
    FAST("fast", "Fast"),
    FANCY("fancy", "Fancy"),
    FANCIER("fancier", "Fancier"),
    SMART("smart", "Smart"),
    PRO("pro", "Pro");

    companion object {
        fun fromWire(raw: String?): LeavesQualityMode =
            entries.firstOrNull { it.wireValue.equals(raw?.trim(), ignoreCase = true) } ?: DEFAULT
    }
}

enum class FarplaneMode(val wireValue: String, val displayLabel: String) {
    STATIC("static", "Static"),
    DYNAMIC("dynamic", "Dynamic");

    companion object {
        fun fromWire(raw: String?): FarplaneMode =
            entries.firstOrNull { it.wireValue.equals(raw?.trim(), ignoreCase = true) } ?: DYNAMIC
    }
}

enum class Layer3Style(val wireValue: String, val displayLabel: String) {
    DOWNSAMPLED_TEXTURE("downsampled_texture", "Downsampled Texture"),
    SOLID_COLOR("solid_color", "Solid Color");

    companion object {
        fun fromWire(raw: String?): Layer3Style =
            entries.firstOrNull { it.wireValue.equals(raw?.trim(), ignoreCase = true) } ?: DOWNSAMPLED_TEXTURE
    }
}

enum class LodQualityPreset(val wireValue: String, val displayLabel: String) {
    LOW("low", "Low"),
    MEDIUM("medium", "Medium"),
    HIGH("high", "High");

    companion object {
        fun fromWire(raw: String?): LodQualityPreset =
            entries.firstOrNull { it.wireValue.equals(raw?.trim(), ignoreCase = true) } ?: MEDIUM
    }
}

enum class LodUpdateRate(val hz: Int, val wireValue: String, val displayLabel: String) {
    HZ_20(20, "20", "20 Hz"),
    HZ_30(30, "30", "30 Hz"),
    HZ_60(60, "60", "60 Hz"),
    UNLIMITED(0, "0", "Unlimited");

    companion object {
        fun fromWire(raw: String?): LodUpdateRate =
            entries.firstOrNull { it.wireValue == raw?.trim() } ?: HZ_30
    }
}

enum class LodCellSize(val dim: Int, val wireValue: String, val displayLabel: String) {
    SIZE_1(1, "1", "1x1"),
    SIZE_2(2, "2", "2x2"),
    SIZE_4(4, "4", "4x4");

    companion object {
        fun fromWire(raw: String?): LodCellSize =
            entries.firstOrNull { it.wireValue == raw?.trim() } ?: SIZE_1
    }
}

enum class LodMaxCellSize(val dim: Int, val wireValue: String, val displayLabel: String) {
    SIZE_2(2, "2", "2x2"),
    SIZE_4(4, "4", "4x4"),
    SIZE_8(8, "8", "8x8");

    companion object {
        fun fromWire(raw: String?): LodMaxCellSize =
            entries.firstOrNull { it.wireValue == raw?.trim() } ?: SIZE_4
    }
}

enum class Layer3EntityPolicy(val wireValue: String, val displayLabel: String) {
    NONE("none", "None"),
    MASSIVE_ONLY("massive_only", "Massive Only"),
    FORCE_TAG_ONLY("force_tag_only", "Force-Tag Only");

    companion object {
        fun fromWire(raw: String?): Layer3EntityPolicy =
            entries.firstOrNull { it.wireValue.equals(raw?.trim(), ignoreCase = true) } ?: NONE
    }
}

enum class LodMergeAxis(val wireValue: String, val displayLabel: String) {
    AUTO("auto", "Auto"),
    EAST_WEST_FIRST("east_west", "EastWest-First"),
    NORTH_SOUTH_FIRST("north_south", "NorthSouth-First");

    companion object {
        fun fromWire(raw: String?): LodMergeAxis =
            entries.firstOrNull { it.wireValue.equals(raw?.trim(), ignoreCase = true) } ?: AUTO
    }
}

enum class LodMemoryProfile(val wireValue: String, val displayLabel: String, val maxQueuedRegens: Int) {
    LOW("low", "LOW", 64),
    BALANCED("balanced", "BALANCED", 256),
    PERFORMANCE("performance", "PERFORMANCE", 1024);

    companion object {
        fun fromWire(raw: String?): LodMemoryProfile =
            entries.firstOrNull { it.wireValue.equals(raw?.trim(), ignoreCase = true) } ?: BALANCED
    }
}

enum class Layer2LightSource(val wireValue: String, val displayLabel: String) {
    CHUNK_DATA("chunk_data", "Chunk Data"),
    LIVE_LIGHT("live_light", "Live Light");

    companion object {
        fun fromWire(raw: String?): Layer2LightSource =
            entries.firstOrNull { it.wireValue.equals(raw?.trim(), ignoreCase = true) } ?: CHUNK_DATA
    }
}

enum class DistantViewLayer {
    /** Full chunks: geometry, entities, live lighting. */
    LAYER_1_FULL,
    /** Real chunks, stripped entities (unless massive/force-rendered), chunk-data lighting. */
    LAYER_2_STRIPPED,
    /** Evil DH: downsampled-texture or solid-color voxel LODs. */
    LAYER_3_LOD,
    /** Beyond Distant View Distance. */
    BEYOND
}

/**
 * Result of enforcing TDD-035.6 distance ordering (`L3 >= L2`, both `<= DVD`).
 */
data class DistanceEnforcementResult(
    val distantViewDistanceChunks: Int,
    val layer2DistanceChunks: Int,
    val layer3DistanceChunks: Int,
    val wasAdjusted: Boolean,
    val rejectionToastMessage: String? = null
)

enum class DistanceSliderField {
    DISTANT_VIEW_DISTANCE,
    LAYER_2_DISTANCE,
    LAYER_3_DISTANCE
}

object DistantViewDistances {
    val DVD_RANGE = GameSettings.DISTANT_VIEW_DISTANCE_RANGE
    val LAYER_RANGE = GameSettings.LAYER_DISTANCE_RANGE

    /**
     * Enforces: `layer3 >= layer2` and both `<= distantViewDistance`.
     * Clamps invalid slider crossings and returns a user-facing toast message when adjusted.
     */
    fun enforce(
        distantViewDistance: Int,
        layer2Distance: Int,
        layer3Distance: Int,
        changedField: DistanceSliderField? = null
    ): DistanceEnforcementResult {
        val dvd = distantViewDistance.coerceIn(DVD_RANGE)
        var l2 = layer2Distance.coerceIn(LAYER_RANGE.first, dvd)
        var l3 = layer3Distance.coerceIn(LAYER_RANGE.first, dvd)
        var adjusted = (dvd != distantViewDistance || l2 != layer2Distance || l3 != layer3Distance)
        var message: String? = null

        if (l3 < l2) {
            adjusted = true
            when (changedField) {
                DistanceSliderField.LAYER_2_DISTANCE -> {
                    l2 = l3
                    message = "Layer 2 Distance cannot exceed Layer 3 Distance ($l3 ch); clamped."
                }
                DistanceSliderField.LAYER_3_DISTANCE -> {
                    l3 = l2
                    message = "Layer 3 Distance must be >= Layer 2 Distance ($l2 ch); clamped."
                }
                else -> {
                    l3 = l2
                    message = "Layer ordering enforced (Layer 3 >= Layer 2)."
                }
            }
        }
        if (l2 > dvd || l3 > dvd) {
            adjusted = true
            l2 = min(l2, dvd)
            l3 = min(l3, dvd)
            message = "Layer distances cannot exceed Distant View Distance ($dvd ch); clamped."
        }
        if (adjusted && message == null) {
            message = "Distant View distances clamped to valid ordering."
        }
        return DistanceEnforcementResult(
            distantViewDistanceChunks = dvd,
            layer2DistanceChunks = l2,
            layer3DistanceChunks = l3,
            wasAdjusted = adjusted,
            rejectionToastMessage = message
        )
    }

    /**
     * Computes effective layer switch thresholds in blocks, accounting for the hidden
     * `LOD Rot` toggle ("causes myopia") which aggressively pushes LOD tiers closer.
     */
    fun effectiveLayerThresholdsBlocks(
        renderDistanceChunks: Int,
        layer2DistanceChunks: Int,
        layer3DistanceChunks: Int,
        distantViewDistanceChunks: Int,
        lodRotEnabled: Boolean
    ): EffectiveLayerThresholds {
        val safeDvd = distantViewDistanceChunks.coerceAtLeast(1)
        val safeL3 = layer3DistanceChunks.coerceIn(1, safeDvd)
        val safeL2 = layer2DistanceChunks.coerceIn(1, safeL3)
        val rdBlocks = renderDistanceChunks.coerceAtLeast(1) * 16f
        val l2Blocks = if (lodRotEnabled) min(rdBlocks, 16f) else max(rdBlocks, safeL2 * 16f)
        val l3Blocks = if (lodRotEnabled) min(l2Blocks + 16f, 32f) else max(l2Blocks, safeL3 * 16f)
        val dvdBlocks = if (lodRotEnabled) max(l3Blocks + 64f, safeDvd * 16f * 0.5f) else safeDvd * 16f
        return EffectiveLayerThresholds(
            layer1EndBlocks = l2Blocks,
            layer2EndBlocks = l3Blocks,
            layer3EndBlocks = dvdBlocks
        )
    }

    fun classifyLayer(
        distanceBlocks: Float,
        thresholds: EffectiveLayerThresholds,
        distantViewEnabled: Boolean
    ): DistantViewLayer {
        if (!distantViewEnabled) {
            return if (distanceBlocks <= thresholds.layer1EndBlocks) {
                DistantViewLayer.LAYER_1_FULL
            } else {
                DistantViewLayer.BEYOND
            }
        }
        return when {
            distanceBlocks <= thresholds.layer1EndBlocks -> DistantViewLayer.LAYER_1_FULL
            distanceBlocks <= thresholds.layer2EndBlocks -> DistantViewLayer.LAYER_2_STRIPPED
            distanceBlocks <= thresholds.layer3EndBlocks -> DistantViewLayer.LAYER_3_LOD
            else -> DistantViewLayer.BEYOND
        }
    }

    /**
     * Computes dynamic far plane distance (Farplane2-style): Static keeps fixed far plane;
     * Dynamic extends per active layer up to Distant View Distance.
     */
    fun computeFarPlane(
        mode: FarplaneMode,
        staticFarPlane: Float,
        renderDistanceChunks: Int,
        distantViewEnabled: Boolean,
        distantViewDistanceChunks: Int
    ): Float {
        val baseRdFar = max(staticFarPlane, renderDistanceChunks * 16f * 1.6f)
        return when (mode) {
            FarplaneMode.STATIC -> baseRdFar
            FarplaneMode.DYNAMIC -> {
                if (!distantViewEnabled) baseRdFar
                else max(baseRdFar, distantViewDistanceChunks * 16f + 32f)
            }
        }
    }

    /**
     * Entity visibility rule per layer:
     * - Layer 1: all entities render.
     * - Layer 2: disabled unless `layer2EntitiesEnabled`, OR entity is massive/force-rendered.
     * - Layer 3: controlled by [Layer3EntityPolicy] (`NONE`, `MASSIVE_ONLY`, `FORCE_TAG_ONLY`).
     */
    fun shouldRenderEntity(
        layer: DistantViewLayer,
        layer2EntitiesEnabled: Boolean,
        layer3Policy: Layer3EntityPolicy,
        isMassive: Boolean,
        isForceRendered: Boolean
    ): Boolean = when (layer) {
        DistantViewLayer.LAYER_1_FULL -> true
        DistantViewLayer.LAYER_2_STRIPPED -> layer2EntitiesEnabled || isMassive || isForceRendered
        DistantViewLayer.LAYER_3_LOD -> when (layer3Policy) {
            Layer3EntityPolicy.NONE -> false
            Layer3EntityPolicy.MASSIVE_ONLY -> isMassive || isForceRendered
            Layer3EntityPolicy.FORCE_TAG_ONLY -> isForceRendered
        }
        DistantViewLayer.BEYOND -> false
    }
}

data class EffectiveLayerThresholds(
    val layer1EndBlocks: Float,
    val layer2EndBlocks: Float,
    val layer3EndBlocks: Float
)

/**
 * Cell size scaling math (`1×1 → 2×2 → 4×4`, max `8×8`). Doubling cell dims reduces
 * cell count by `~¼` per doubling!
 */
object LodCellScaling {
    private val VALID_CELL_SIZES = intArrayOf(1, 2, 4, 8)

    fun cellsPerChunkFace(cellDim: Int): Int {
        val safe = cellDim.coerceIn(1, 8)
        val perAxis = ceil(Chunk.SIZE.toDouble() / safe.toDouble()).toInt()
        return perAxis * perAxis
    }

    fun cellDimForDistance(
        distanceBlocks: Float,
        baseCell: LodCellSize,
        maxCell: LodMaxCellSize,
        layer2EndBlocks: Float,
        distantViewEndBlocks: Float,
        lodRotEnabled: Boolean = false
    ): Int {
        val minDim = baseCell.dim.coerceIn(1, maxCell.dim)
        val maxDim = maxCell.dim.coerceAtLeast(minDim)
        if (lodRotEnabled) {
            val tRot = ((distanceBlocks - 16f) / max(32f, distantViewEndBlocks * 0.25f)).coerceIn(0f, 1f)
            return pickStep(minDim, maxDim, tRot)
        }
        val span = max(16f, distantViewEndBlocks - layer2EndBlocks)
        val t = ((distanceBlocks - layer2EndBlocks) / span).coerceIn(0f, 1f)
        return pickStep(minDim, maxDim, t)
    }

    private fun pickStep(minDim: Int, maxDim: Int, normalizedDist: Float): Int {
        val startIdx = VALID_CELL_SIZES.indexOf(minDim).coerceAtLeast(0)
        val endIdx = VALID_CELL_SIZES.indexOf(maxDim).coerceAtLeast(startIdx)
        val steps = endIdx - startIdx
        val idx = startIdx + floor(normalizedDist * (steps + 0.999f)).toInt().coerceIn(0, steps)
        return VALID_CELL_SIZES[idx]
    }
}

/**
 * Policy evaluator for the 6 Leaves Quality modes (TDD-035.6 §5).
 */
data class LeafRenderDecision(
    val isTransparent: Boolean,
    val cullDepthBlocks: Int,
    val dynamicBackfaceCull: Boolean,
    val renderInnerCoreOpaque: Boolean
)

object LeavesQualityPolicy {
    fun evaluate(mode: LeavesQualityMode, leafDepthFromAir: Int, fpsEstimate: Int = 60): LeafRenderDecision {
        return when (mode) {
            LeavesQualityMode.DEFAULT ->
                if (fpsEstimate >= 45) LeafRenderDecision(isTransparent = true, cullDepthBlocks = 2, dynamicBackfaceCull = false, renderInnerCoreOpaque = false)
                else LeafRenderDecision(isTransparent = false, cullDepthBlocks = 1, dynamicBackfaceCull = true, renderInnerCoreOpaque = true)
            LeavesQualityMode.FAST ->
                LeafRenderDecision(isTransparent = false, cullDepthBlocks = 1, dynamicBackfaceCull = true, renderInnerCoreOpaque = true)
            LeavesQualityMode.FANCY ->
                LeafRenderDecision(isTransparent = true, cullDepthBlocks = 2, dynamicBackfaceCull = false, renderInnerCoreOpaque = false)
            LeavesQualityMode.FANCIER ->
                LeafRenderDecision(isTransparent = true, cullDepthBlocks = 6, dynamicBackfaceCull = false, renderInnerCoreOpaque = false)
            LeavesQualityMode.SMART -> {
                val dynamicDepth = when {
                    fpsEstimate >= 55 -> 4
                    fpsEstimate >= 35 -> 2
                    else -> 1
                }
                LeafRenderDecision(isTransparent = true, cullDepthBlocks = dynamicDepth, dynamicBackfaceCull = fpsEstimate < 45, renderInnerCoreOpaque = false)
            }
            LeavesQualityMode.PRO -> {
                // One transparent outer leaf layer; inner leaves opaque & backface-culled!
                val isOuter = leafDepthFromAir <= 1
                LeafRenderDecision(
                    isTransparent = isOuter,
                    cullDepthBlocks = 1,
                    dynamicBackfaceCull = !isOuter,
                    renderInnerCoreOpaque = !isOuter
                )
            }
        }
    }

    /** Returns true if a leaf block at [depthFromAir] should be culled for the given [mode]. */
    fun shouldCullLeafFace(mode: LeavesQualityMode, depthFromAir: Int, fpsEstimate: Int = 60): Boolean {
        val decision = evaluate(mode, depthFromAir, fpsEstimate)
        return depthFromAir > decision.cullDepthBlocks
    }
}

/**
 * Sparse ColumnBox-style LOD representation for a single 16×16×16 chunk, stored directly
 * inside the `.trf` LOD section (no SQLite, no separate DB).
 */
data class ChunkLodData(
    val chunkRevision: Long,
    val cellDim: Int,
    /** Grid dimension per X/Z axis (`16 / cellDim`, e.g. 16 for 1×1, 8 for 2×2, 4 for 4×4, 2 for 8×8). */
    val cellsPerAxis: Int,
    /** Signed top Y inside chunk (`0..15`), or `-1` if column cell is empty. */
    val topY: ByteArray,
    /** Signed bottom Y inside chunk (`0..15`), or `-1` if column cell is empty. */
    val bottomY: ByteArray,
    /** Solid flat ARGB color per cell (used in `SOLID_COLOR` mode). */
    val solidColorsArgb: IntArray,
    /** Downsampled average ARGB color per cell (used in `DOWNSAMPLED_TEXTURE` mode). */
    val downsampledColorsArgb: IntArray,
    /** True if the cell is completely sealed/opaque (used for neighbor-aware & cave culling). */
    val opaqueMask: BooleanArray,
    val dirty: Boolean = false
) {
    val cellCount: Int get() = cellsPerAxis * cellsPerAxis

    fun isEmpty(): Boolean {
        for (i in 0 until topY.size) {
            if (topY[i].toInt() >= 0) return false
        }
        return true
    }

    fun encodeBytes(): ByteArray {
        val count = cellCount
        // Header: magic(1)=0x4C('L'), version(1)=1, cellDim(1), cellsPerAxis(1), revision(8) = 12 bytes
        // Body per cell: topY(1) + bottomY(1) + solidArgb(4) + downsampledArgb(4) + opaque(1) = 11 bytes
        val out = ByteArray(12 + count * 11)
        out[0] = LOD_MAGIC
        out[1] = LOD_VERSION
        out[2] = cellDim.toByte()
        out[3] = cellsPerAxis.toByte()
        writeLongBE(out, 4, chunkRevision)
        var cursor = 12
        for (i in 0 until count) {
            out[cursor++] = topY[i]
            out[cursor++] = bottomY[i]
            writeIntBE(out, cursor, solidColorsArgb[i]); cursor += 4
            writeIntBE(out, cursor, downsampledColorsArgb[i]); cursor += 4
            out[cursor++] = if (opaqueMask[i]) 1 else 0
        }
        return out
    }

    companion object {
        const val LOD_MAGIC: Byte = 0x4C // 'L'
        const val LOD_VERSION: Byte = 0x01

        fun decodeBytes(bytes: ByteArray): ChunkLodData? {
            if (bytes.size < 12) return null
            if (bytes[0] != LOD_MAGIC || bytes[1] != LOD_VERSION) return null
            val cellDim = bytes[2].toInt() and 0xFF
            val cellsPerAxis = bytes[3].toInt() and 0xFF
            if (cellDim !in intArrayOf(1, 2, 4, 8)) return null
            if (cellsPerAxis <= 0 || cellsPerAxis > Chunk.SIZE) return null
            val count = cellsPerAxis * cellsPerAxis
            if (bytes.size != 12 + count * 11) return null
            val rev = readLongBE(bytes, 4)
            val topY = ByteArray(count)
            val botY = ByteArray(count)
            val solid = IntArray(count)
            val down = IntArray(count)
            val opq = BooleanArray(count)
            var cursor = 12
            for (i in 0 until count) {
                topY[i] = bytes[cursor++]
                botY[i] = bytes[cursor++]
                solid[i] = readIntBE(bytes, cursor); cursor += 4
                down[i] = readIntBE(bytes, cursor); cursor += 4
                opq[i] = bytes[cursor++].toInt() != 0
            }
            return ChunkLodData(
                chunkRevision = rev,
                cellDim = cellDim,
                cellsPerAxis = cellsPerAxis,
                topY = topY,
                bottomY = botY,
                solidColorsArgb = solid,
                downsampledColorsArgb = down,
                opaqueMask = opq
            )
        }

        private fun writeIntBE(buf: ByteArray, off: Int, v: Int) {
            buf[off] = (v ushr 24).toByte()
            buf[off + 1] = (v ushr 16).toByte()
            buf[off + 2] = (v ushr 8).toByte()
            buf[off + 3] = v.toByte()
        }

        private fun readIntBE(buf: ByteArray, off: Int): Int =
            ((buf[off].toInt() and 0xFF) shl 24) or
                ((buf[off + 1].toInt() and 0xFF) shl 16) or
                ((buf[off + 2].toInt() and 0xFF) shl 8) or
                (buf[off + 3].toInt() and 0xFF)

        private fun writeLongBE(buf: ByteArray, off: Int, v: Long) {
            buf[off] = (v ushr 56).toByte()
            buf[off + 1] = (v ushr 48).toByte()
            buf[off + 2] = (v ushr 40).toByte()
            buf[off + 3] = (v ushr 32).toByte()
            buf[off + 4] = (v ushr 24).toByte()
            buf[off + 5] = (v ushr 16).toByte()
            buf[off + 6] = (v ushr 8).toByte()
            buf[off + 7] = v.toByte()
        }

        private fun readLongBE(buf: ByteArray, off: Int): Long =
            ((buf[off].toLong() and 0xFFL) shl 56) or
                ((buf[off + 1].toLong() and 0xFFL) shl 48) or
                ((buf[off + 2].toLong() and 0xFFL) shl 40) or
                ((buf[off + 3].toLong() and 0xFFL) shl 32) or
                ((buf[off + 4].toLong() and 0xFFL) shl 24) or
                ((buf[off + 5].toLong() and 0xFFL) shl 16) or
                ((buf[off + 6].toLong() and 0xFFL) shl 8) or
                (buf[off + 7].toLong() and 0xFFL)
    }
}

/**
 * Generates [ChunkLodData] directly from a chunk already in memory at generation time.
 */
object LodGenerator {
    fun generateFromChunk(
        chunk: Chunk,
        cellDim: Int = 1,
        revision: Long = chunk.meshDirtyEpoch,
        colorLookup: (BlockType) -> Int = ::defaultBlockColorArgb
    ): ChunkLodData? {
        if (chunk.isEmpty) return null
        val safeDim = cellDim.coerceIn(1, 8).let {
            when {
                it >= 8 -> 8
                it >= 4 -> 4
                it >= 2 -> 2
                else -> 1
            }
        }
        val cellsPerAxis = Chunk.SIZE / safeDim
        val count = cellsPerAxis * cellsPerAxis
        val topY = ByteArray(count) { -1 }
        val bottomY = ByteArray(count) { -1 }
        val solidColors = IntArray(count)
        val downsampledColors = IntArray(count)
        val opaqueMask = BooleanArray(count)

        var anySolid = false
        for (cz in 0 until cellsPerAxis) {
            for (cx in 0 until cellsPerAxis) {
                val cellIdx = cz * cellsPerAxis + cx
                var maxY = -1
                var minY = Chunk.SIZE
                var rSum = 0L
                var gSum = 0L
                var bSum = 0L
                var sampleCount = 0
                var topColor = 0
                var solidCount = 0
                val totalColumns = safeDim * safeDim

                for (dz in 0 until safeDim) {
                    val lz = cz * safeDim + dz
                    for (dx in 0 until safeDim) {
                        val lx = cx * safeDim + dx
                        var colHasOpaque = false
                        for (ly in Chunk.SIZE - 1 downTo 0) {
                            val block = chunk.getBlockUnchecked(lx, ly, lz)
                            if (!block.isAir) {
                                anySolid = true
                                val c = colorLookup(block)
                                if (ly > maxY) {
                                    maxY = ly
                                    topColor = c
                                }
                                if (ly < minY) minY = ly
                                if (block.isOpaque) colHasOpaque = true
                                rSum += (c ushr 16) and 0xFF
                                gSum += (c ushr 8) and 0xFF
                                bSum += c and 0xFF
                                sampleCount++
                                break
                            }
                        }
                        if (colHasOpaque) solidCount++
                    }
                }

                if (maxY >= 0) {
                    topY[cellIdx] = maxY.toByte()
                    bottomY[cellIdx] = minY.toByte()
                    solidColors[cellIdx] = topColor
                    if (sampleCount > 0) {
                        val avgR = (rSum / sampleCount).toInt().coerceIn(0, 255)
                        val avgG = (gSum / sampleCount).toInt().coerceIn(0, 255)
                        val avgB = (bSum / sampleCount).toInt().coerceIn(0, 255)
                        downsampledColors[cellIdx] = (0xFF shl 24) or (avgR shl 16) or (avgG shl 8) or avgB
                    } else {
                        downsampledColors[cellIdx] = topColor
                    }
                    opaqueMask[cellIdx] = solidCount == totalColumns
                }
            }
        }
        if (!anySolid) return null
        return ChunkLodData(
            chunkRevision = revision,
            cellDim = safeDim,
            cellsPerAxis = cellsPerAxis,
            topY = topY,
            bottomY = bottomY,
            solidColorsArgb = solidColors,
            downsampledColorsArgb = downsampledColors,
            opaqueMask = opaqueMask
        )
    }

    fun defaultBlockColorArgb(block: BlockType): Int {
        val path = block.identifier.path.lowercase()
        return when {
            path.contains("grass") -> 0xFF5D9B47.toInt()
            path.contains("dirt") -> 0xFF866043.toInt()
            path.contains("stone") || path.contains("cobble") -> 0xFF7D7D7D.toInt()
            path.contains("water") -> 0xFF3F76E4.toInt()
            path.contains("sand") -> 0xFFDBD3A0.toInt()
            path.contains("leaf") || path.contains("leaves") -> 0xFF3A7A2C.toInt()
            path.contains("log") || path.contains("wood") -> 0xFF6B5135.toInt()
            path.contains("snow") -> 0xFFF2F6FA.toInt()
            path.contains("bedrock") -> 0xFF2B2B2B.toInt()
            else -> 0xFF9A9A9A.toInt()
        }
    }
}

/**
 * Axis-merged ColumnBox quad emitted by [LodMeshBuilder].
 */
data class LodMergedQuad(
    val startCellX: Int,
    val startCellZ: Int,
    val widthCells: Int,
    val depthCells: Int,
    val topY: Int,
    val bottomY: Int,
    val colorArgb: Int,
    /** Bitmask of exposed side faces: 1=+X, 2=-X, 4=+Z, 8=-Z, 16=+Y (top), 32=-Y (bottom). */
    val exposedFaceMask: Int
)

/**
 * One-axis greedy merge (EastWest-first or NorthSouth-first) with cave culling and
 * neighbor-aware face emission (ColumnBox-style) — cheaper than full Quashing.
 */
object LodMeshBuilder {
    const val FACE_POS_X = 1
    const val FACE_NEG_X = 2
    const val FACE_POS_Z = 4
    const val FACE_NEG_Z = 8
    const val FACE_POS_Y = 16
    const val FACE_NEG_Y = 32

    private val visitedScratch = ThreadLocal.withInitial { BooleanArray(Chunk.SIZE * Chunk.SIZE) }

    fun buildMergedQuads(
        lod: ChunkLodData,
        style: Layer3Style = Layer3Style.DOWNSAMPLED_TEXTURE,
        mergeAxis: LodMergeAxis = LodMergeAxis.EAST_WEST_FIRST,
        caveCulling: Boolean = true,
        backfaceCulling: Boolean = true
    ): List<LodMergedQuad> {
        val n = lod.cellsPerAxis
        val needed = n * n
        var visited = visitedScratch.get()!!
        if (visited.size < needed) {
            visited = BooleanArray(needed)
            visitedScratch.set(visited)
        } else {
            for (i in 0 until needed) visited[i] = false
        }
        val colors = if (style == Layer3Style.SOLID_COLOR) lod.solidColorsArgb else lod.downsampledColorsArgb
        val out = ArrayList<LodMergedQuad>(n * 2)
        val eastWestFirst = when (mergeAxis) {
            LodMergeAxis.NORTH_SOUTH_FIRST -> false
            LodMergeAxis.EAST_WEST_FIRST, LodMergeAxis.AUTO -> true
        }

        // Precompute neighbor-aware exposed face mask + optional cave culling
        fun faceMaskFor(cx: Int, cz: Int): Int {
            val idx = cz * n + cx
            val top = lod.topY[idx].toInt()
            if (top < 0) return 0
            val bot = lod.bottomY[idx].toInt()
            var mask = FACE_POS_Y
            if (!backfaceCulling) mask = mask or FACE_NEG_Y
            val pxOcc = cx + 1 < n && lod.opaqueMask[cz * n + (cx + 1)] && lod.topY[cz * n + (cx + 1)].toInt() >= top && lod.bottomY[cz * n + (cx + 1)].toInt() <= bot
            val nxOcc = cx - 1 >= 0 && lod.opaqueMask[cz * n + (cx - 1)] && lod.topY[cz * n + (cx - 1)].toInt() >= top && lod.bottomY[cz * n + (cx - 1)].toInt() <= bot
            val pzOcc = cz + 1 < n && lod.opaqueMask[(cz + 1) * n + cx] && lod.topY[(cz + 1) * n + cx].toInt() >= top && lod.bottomY[(cz + 1) * n + cx].toInt() <= bot
            val nzOcc = cz - 1 >= 0 && lod.opaqueMask[(cz - 1) * n + cx] && lod.topY[(cz - 1) * n + cx].toInt() >= top && lod.bottomY[(cz - 1) * n + cx].toInt() <= bot
            if (!pxOcc) mask = mask or FACE_POS_X
            if (!nxOcc) mask = mask or FACE_NEG_X
            if (!pzOcc) mask = mask or FACE_POS_Z
            if (!nzOcc) mask = mask or FACE_NEG_Z
            if (caveCulling && pxOcc && nxOcc && pzOcc && nzOcc && top < Chunk.SIZE - 1 && lod.opaqueMask[idx]) {
                // Keep only top surface on sealed interior column
                mask = FACE_POS_Y
            }
            return mask
        }

        if (eastWestFirst) {
            for (cz in 0 until n) {
                var cx = 0
                while (cx < n) {
                    val idx = cz * n + cx
                    val top = lod.topY[idx].toInt()
                    if (visited[idx] || top < 0) {
                        cx++
                        continue
                    }
                    val bot = lod.bottomY[idx].toInt()
                    val col = colors[idx]
                    val baseMask = faceMaskFor(cx, cz)
                    var width = 1
                    while (cx + width < n) {
                        val nIdx = cz * n + (cx + width)
                        if (!visited[nIdx] &&
                            lod.topY[nIdx].toInt() == top &&
                            lod.bottomY[nIdx].toInt() == bot &&
                            colors[nIdx] == col
                        ) {
                            visited[nIdx] = true
                            width++
                        } else {
                            break
                        }
                    }
                    visited[idx] = true
                    out.add(LodMergedQuad(cx, cz, width, 1, top, bot, col, baseMask))
                    cx += width
                }
            }
        } else {
            for (cx in 0 until n) {
                var cz = 0
                while (cz < n) {
                    val idx = cz * n + cx
                    val top = lod.topY[idx].toInt()
                    if (visited[idx] || top < 0) {
                        cz++
                        continue
                    }
                    val bot = lod.bottomY[idx].toInt()
                    val col = colors[idx]
                    val baseMask = faceMaskFor(cx, cz)
                    var depth = 1
                    while (cz + depth < n) {
                        val nIdx = (cz + depth) * n + cx
                        if (!visited[nIdx] &&
                            lod.topY[nIdx].toInt() == top &&
                            lod.bottomY[nIdx].toInt() == bot &&
                            colors[nIdx] == col
                        ) {
                            visited[nIdx] = true
                            depth++
                        } else {
                            break
                        }
                    }
                    visited[idx] = true
                    out.add(LodMergedQuad(cx, cz, 1, depth, top, bot, col, baseMask))
                    cz += depth
                }
            }
        }
        return out
    }
}

/**
 * Bounded background LOD invalidation & regeneration queue (TDD-035.6 §3).
 *
 * - Tracks `chunkRevision` vs cached `lodRevision`.
 * - Serves stale LOD fallback until background regeneration completes.
 * - Never executes regeneration inside the simulation tick loop!
 * - Pauses automatically on fast player movement.
 */
class LodRegenerationQueue(
    @Volatile var maxQueueSize: Int = 256,
    @Volatile var fastMovementThresholdBlocksPerSec: Float = 24f,
    @Volatile var pauseOnFastMovement: Boolean = true
) {
    private val lock = Any()
    private val cache = HashMap<ChunkPos, ChunkLodData>()
    private val dirtyQueue = ArrayDeque<ChunkPos>()
    private val dirtySet = HashSet<ChunkPos>()
    private val latestRevisions = HashMap<ChunkPos, Long>()

    @Volatile var pausedByMovement: Boolean = false
        private set
    @Volatile var totalGenerated: Long = 0L
        private set
    @Volatile var totalDropped: Long = 0L
        private set
    @Volatile var totalStaleFallbacks: Long = 0L
        private set

    private val invalidatedListeners = java.util.concurrent.CopyOnWriteArrayList<(cx: Int, cz: Int, rev: Long) -> Unit>()
    private val updatedListeners = java.util.concurrent.CopyOnWriteArrayList<(cx: Int, cz: Int, rev: Long) -> Unit>()
    private val invalidatedListenerCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val updatedListenerCount = java.util.concurrent.atomic.AtomicInteger(0)

    fun addInvalidatedListener(listener: (cx: Int, cz: Int, rev: Long) -> Unit): Boolean {
        if (invalidatedListenerCount.get() >= 64) return false
        invalidatedListeners.add(listener)
        invalidatedListenerCount.incrementAndGet()
        return true
    }

    fun addUpdatedListener(listener: (cx: Int, cz: Int, rev: Long) -> Unit): Boolean {
        if (updatedListenerCount.get() >= 64) return false
        updatedListeners.add(listener)
        updatedListenerCount.incrementAndGet()
        return true
    }

    fun getLatestRevision(cx: Int, cz: Int): Long = synchronized(lock) {
        val lx = cx.toLong()
        val lz = cz.toLong()
        var maxRev = 0L
        for ((pos, rev) in latestRevisions) {
            if (pos.x == lx && pos.z == lz && rev > maxRev) {
                maxRev = rev
            }
        }
        maxRev
    }

    fun invalidateColumn(cx: Int, cz: Int, newRevision: Long = 0L): Int {
        val lx = cx.toLong()
        val lz = cz.toLong()
        var count = 0
        val toInvalidate = synchronized(lock) {
            val targets = HashSet<ChunkPos>()
            for (pos in cache.keys) {
                if (pos.x == lx && pos.z == lz) targets.add(pos)
            }
            for (pos in latestRevisions.keys) {
                if (pos.x == lx && pos.z == lz) targets.add(pos)
            }
            if (targets.isEmpty()) {
                targets.add(ChunkPos(lx, 0L, lz))
            }
            targets
        }
        for (pos in toInvalidate) {
            val rev = if (newRevision > 0L) newRevision else (synchronized(lock) { (latestRevisions[pos] ?: 0L) + 1L })
            if (invalidate(pos, rev)) count++
        }
        return count
    }

    fun pendingCount(): Int = synchronized(lock) { dirtyQueue.size }
    fun cachedCount(): Int = synchronized(lock) { cache.size }

    fun putGenerated(pos: ChunkPos, lod: ChunkLodData) {
        synchronized(lock) {
            cache[pos] = lod
            latestRevisions[pos] = max(latestRevisions[pos] ?: 0L, lod.chunkRevision)
            dirtySet.remove(pos)
        }
        totalGenerated++
        notifyUpdated(pos.x.toInt(), pos.z.toInt(), lod.chunkRevision)
    }

    private fun notifyInvalidated(cx: Int, cz: Int, rev: Long) {
        if (invalidatedListenerCount.get() == 0) return
        for (l in invalidatedListeners) {
            try { l(cx, cz, rev) } catch (_: Throwable) {}
        }
    }

    private fun notifyUpdated(cx: Int, cz: Int, rev: Long) {
        if (updatedListenerCount.get() == 0) return
        for (l in updatedListeners) {
            try { l(cx, cz, rev) } catch (_: Throwable) {}
        }
    }

    /**
     * Marks a chunk dirty (called when blocks mutate). Does NOT regenerate on the tick loop!
     * Returns `true` if queued, `false` if deduplicated or dropped due to bounded capacity.
     */
    fun invalidate(pos: ChunkPos, newRevision: Long): Boolean {
        synchronized(lock) {
            latestRevisions[pos] = max(latestRevisions[pos] ?: 0L, newRevision)
            val existing = cache[pos]
            if (existing != null && !existing.dirty) {
                cache[pos] = existing.copy(dirty = true)
            }
            if (dirtySet.contains(pos)) return false
            if (dirtyQueue.size >= maxQueueSize.coerceAtLeast(1)) {
                totalDropped++
                return false
            }
            dirtySet.add(pos)
            dirtyQueue.addLast(pos)
        }
        notifyInvalidated(pos.x.toInt(), pos.z.toInt(), newRevision)
        return true
    }

    /**
     * Returns cached LOD immediately — even if marked dirty (stale fallback) — until
     * background regeneration replaces it.
     */
    fun getLodWithStaleFallback(pos: ChunkPos): ChunkLodData? = synchronized(lock) {
        val data = cache[pos]
        if (data != null && data.dirty) {
            totalStaleFallbacks++
        }
        data
    }

    /**
     * Updates movement speed gate; pauses background LOD work during fast travel.
     */
    fun updatePlayerSpeed(dxPerSec: Double, dyPerSec: Double, dzPerSec: Double) {
        if (!pauseOnFastMovement) {
            pausedByMovement = false
            return
        }
        val speed = sqrt(dxPerSec * dxPerSec + dyPerSec * dyPerSec + dzPerSec * dzPerSec)
        pausedByMovement = speed >= fastMovementThresholdBlocksPerSec.toDouble()
    }

    /**
     * Processes up to [maxItems] pending regenerations on a background worker thread.
     * Immediately yields (returns 0) when paused by fast movement.
     */
    fun processBackgroundBatch(
        maxItems: Int,
        regenerator: (ChunkPos, Long) -> ChunkLodData?
    ): Int {
        if (pausedByMovement || maxItems <= 0) return 0
        var processed = 0
        while (processed < maxItems && !pausedByMovement) {
            val nextPair: Pair<ChunkPos, Long>? = synchronized(lock) {
                val pos = dirtyQueue.removeFirstOrNull() ?: return@synchronized null
                dirtySet.remove(pos)
                val rev = latestRevisions[pos] ?: 0L
                pos to rev
            }
            if (nextPair == null) break
            val (pos, rev) = nextPair
            val regenerated = regenerator(pos, rev)
            if (regenerated != null) {
                synchronized(lock) {
                    val currentRev = latestRevisions[pos] ?: rev
                    cache[pos] = regenerated.copy(dirty = regenerated.chunkRevision < currentRev)
                }
                totalGenerated++
                notifyUpdated(pos.x.toInt(), pos.z.toInt(), regenerated.chunkRevision)
            }
            processed++
        }
        return processed
    }

    fun clear() {
        synchronized(lock) {
            cache.clear()
            dirtyQueue.clear()
            dirtySet.clear()
            latestRevisions.clear()
        }
    }
}
