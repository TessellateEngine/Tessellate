package com.nitrous.tessellate.world

import com.nitrous.tessellate.api.ApiResult
import com.nitrous.tessellate.api.WorldFillCode

/**
 * Shape modes for runtime `world.fill` (TDD-035c §3).
 */
enum class FillShape(val wireName: String) {
    BOX("box"),
    SPHERE("sphere");

    companion object {
        fun fromWireName(raw: String?): FillShape? {
            if (raw.isNullOrBlank()) return null
            val norm = raw.trim().lowercase()
            return entries.firstOrNull { it.wireName == norm }
        }
    }
}

/**
 * Replace modes for runtime `world.fill` (TDD-035c §3).
 */
enum class FillReplaceMode(val wireName: String) {
    REPLACE("replace"),
    REPLACE_ONLY("replaceonly"),
    NO_BREAK("nobreak");

    companion object {
        fun fromWireName(raw: String?): FillReplaceMode? {
            if (raw.isNullOrBlank()) return null
            val norm = raw.trim().lowercase().replace("_", "")
            return entries.firstOrNull { it.wireName == norm }
        }
    }
}

/**
 * Axis-aligned inclusive integer region passed to `world.fill`.
 */
data class FillRegion(
    val x0: Int,
    val y0: Int,
    val z0: Int,
    val x1: Int,
    val y1: Int,
    val z1: Int
) {
    val minX: Int get() = minOf(x0, x1)
    val maxX: Int get() = maxOf(x0, x1)
    val minY: Int get() = minOf(y0, y1)
    val maxY: Int get() = maxOf(y0, y1)
    val minZ: Int get() = minOf(z0, z1)
    val maxZ: Int get() = maxOf(z0, z1)

    val sizeX: Long get() = (maxX.toLong() - minX.toLong()) + 1L
    val sizeY: Long get() = (maxY.toLong() - minY.toLong()) + 1L
    val sizeZ: Long get() = (maxZ.toLong() - minZ.toLong()) + 1L

    fun volumeClamped(cap: Long): Long {
        val xy = if (sizeX > 0L && sizeY > cap / sizeX) return cap + 1L else sizeX * sizeY
        return if (xy > 0L && sizeZ > cap / xy) cap + 1L else xy * sizeZ
    }
}

/**
 * Runtime atomic batch fill options (TDD-035c §3).
 */
data class FillOptions(
    val shape: FillShape = FillShape.BOX,
    val replaceMode: FillReplaceMode = FillReplaceMode.REPLACE,
    val replaceFilter: String? = null,
    val force: Boolean = false
)

/**
 * Pre-allocated out-parameter holder receiving the number of blocks actually changed
 * by `world.fill` (TDD-035.3 §9).
 */
class FillCountOut(@JvmField var value: Int = 0)

/**
 * Atomic runtime batch fill implementation under `world.modify` (TDD-035c §3).
 *
 * Guarantees:
 * - Complete pre-validation (block ID, shape, replace mode, volume cap, loaded bounds,
 *   tick write budget, and protected blocks when `!force`) executes BEFORE any write.
 * - Any failure rejects the ENTIRE fill with zero writes (no partial fills across ticks).
 * - Batch commit writes directly to chunk storage without per-block neighbor notification spam
 *   and schedules deferred lighting updates once per touched chunk.
 */
object WorldFillService {
    const val MAX_FILL_VOLUME: Int = 32_768
    const val DEFAULT_TICK_WRITE_BUDGET: Int = 8_192

    fun fill(
        world: World,
        region: FillRegion,
        blockId: String,
        shapeRaw: String? = "box",
        replaceModeRaw: String? = "replace",
        replaceFilter: String? = null,
        force: Boolean = false,
        countOut: FillCountOut? = null
    ): ApiResult {
        if (countOut != null) countOut.value = 0
        val targetBlock = BlockRegistry.get(blockId.trim())
            ?: return ApiResult.of(WorldFillCode.INVALID_BLOCK, "Unknown block '$blockId'.")

        val shape = if (shapeRaw.isNullOrBlank()) FillShape.BOX else FillShape.fromWireName(shapeRaw)
            ?: return ApiResult.of(WorldFillCode.INVALID_SHAPE, "Unknown fill shape '$shapeRaw' (expected box/sphere).")

        val replaceMode = if (replaceModeRaw.isNullOrBlank()) FillReplaceMode.REPLACE else FillReplaceMode.fromWireName(replaceModeRaw)
            ?: return ApiResult.of(WorldFillCode.INVALID_REPLACE, "Unknown replace mode '$replaceModeRaw' (expected replace/replaceOnly/noBreak).")

        val filterBlock: BlockType?
        val filterTag: String?
        if (replaceMode == FillReplaceMode.REPLACE_ONLY) {
            val cleanFilter = replaceFilter?.trim().orEmpty()
            if (cleanFilter.isEmpty()) {
                return ApiResult.of(WorldFillCode.INVALID_REPLACE, "replaceOnly requires a non-empty 'replaceFilter'.")
            }
            if (cleanFilter.startsWith("#")) {
                filterBlock = null
                filterTag = cleanFilter.removePrefix("#").lowercase()
            } else {
                filterBlock = BlockRegistry.get(cleanFilter)
                    ?: return ApiResult.of(WorldFillCode.INVALID_BLOCK, "Unknown replaceFilter block '$cleanFilter'.")
                filterTag = null
            }
        } else {
            filterBlock = null
            filterTag = null
        }

        return executeValidatedFill(
            world = world,
            region = region,
            targetBlock = targetBlock,
            shape = shape,
            replaceMode = replaceMode,
            filterBlock = filterBlock,
            filterTag = filterTag,
            force = force,
            countOut = countOut
        )
    }

    private fun executeValidatedFill(
        world: World,
        region: FillRegion,
        targetBlock: BlockType,
        shape: FillShape,
        replaceMode: FillReplaceMode,
        filterBlock: BlockType?,
        filterTag: String?,
        force: Boolean,
        countOut: FillCountOut?
    ): ApiResult {
        val vol = region.volumeClamped(MAX_FILL_VOLUME.toLong())
        if (vol > MAX_FILL_VOLUME.toLong()) {
            return ApiResult.of(
                WorldFillCode.TOO_LARGE,
                "Fill region volume exceeds cap ($MAX_FILL_VOLUME blocks)."
            )
        }

        if (region.minY < world.minY || region.maxY >= world.maxYExclusive) {
            return ApiResult.of(WorldFillCode.OUT_OF_BOUNDS, "Fill Y bounds [${region.minY}..${region.maxY}] outside world height [${world.minY}..${world.maxPlaceableY}].")
        }

        val minCx = region.minX shr 4
        val maxCx = region.maxX shr 4
        val minCy = region.minY shr 4
        val maxCy = region.maxY shr 4
        val minCz = region.minZ shr 4
        val maxCz = region.maxZ shr 4

        // Verify ALL chunks intersecting region are loaded before touching anything
        for (cy in minCy..maxCy) {
            for (cz in minCz..maxCz) {
                for (cx in minCx..maxCx) {
                    if (world.getChunk(cx, cy, cz) == null) {
                        return ApiResult.of(
                            WorldFillCode.OUT_OF_BOUNDS,
                            "Chunk ($cx, $cy, $cz) is not loaded."
                        )
                    }
                }
            }
        }

        val cxCenter = (region.minX + region.maxX) * 0.5
        val cyCenter = (region.minY + region.maxY) * 0.5
        val czCenter = (region.minZ + region.maxZ) * 0.5
        val rx = ((region.maxX - region.minX) * 0.5).coerceAtLeast(0.5)
        val ry = ((region.maxY - region.minY) * 0.5).coerceAtLeast(0.5)
        val rz = ((region.maxZ - region.minZ) * 0.5).coerceAtLeast(0.5)
        val invRxSq = 1.0 / (rx * rx)
        val invRySq = 1.0 / (ry * ry)
        val invRzSq = 1.0 / (rz * rz)

        fun insideShape(x: Int, y: Int, z: Int): Boolean {
            if (shape == FillShape.BOX) return true
            val dx = x - cxCenter
            val dy = y - cyCenter
            val dz = z - czCenter
            return (dx * dx * invRxSq + dy * dy * invRySq + dz * dz * invRzSq) <= 1.0
        }

        fun matchesReplace(existing: BlockType): Boolean {
            return when (replaceMode) {
                FillReplaceMode.REPLACE -> true
                FillReplaceMode.NO_BREAK -> existing.isAir
                FillReplaceMode.REPLACE_ONLY -> {
                    if (filterBlock != null) {
                        existing.id == filterBlock.id
                    } else {
                        matchesSimpleTag(existing, filterTag.orEmpty())
                    }
                }
            }
        }

        // Pre-validation pass: count planned writes AND check protected blocks BEFORE any mutation
        var plannedWrites = 0
        for (y in region.minY..region.maxY) {
            val cy = y shr 4
            val ly = y and 15
            for (z in region.minZ..region.maxZ) {
                val cz = z shr 4
                val lz = z and 15
                for (x in region.minX..region.maxX) {
                    if (!insideShape(x, y, z)) continue
                    val chunk = world.getChunk(x shr 4, cy, cz)
                        ?: return ApiResult.of(WorldFillCode.OUT_OF_BOUNDS, "Chunk missing during pre-validation.")
                    val lx = x and 15
                    val existing = chunk.getBlockUnchecked(lx, ly, lz)
                    if (!matchesReplace(existing)) continue

                    if (!force && chunk.isProtectedBlockUnchecked(lx, ly, lz, existing)) {
                        return ApiResult.of(
                            WorldFillCode.PROTECTED_REGION,
                            "Protected block '${existing.identifier.normalizedString}' at ($x, $y, $z) blocks fill (set force=true to override)."
                        )
                    }
                    plannedWrites++
                }
            }
        }

        if (!world.tryConsumeFillBudget(plannedWrites)) {
            return ApiResult.of(
                WorldFillCode.BUDGET_EXCEEDED,
                "Fill requires $plannedWrites writes, exceeding remaining tick write budget (${world.remainingFillWriteBudget})."
            )
        }

        // Atomic commit phase: batch-write directly to chunks without per-block neighbor spam
        val touchedChunks = HashSet<Chunk>()
        var changedCount = 0
        for (y in region.minY..region.maxY) {
            val cy = y shr 4
            val ly = y and 15
            for (z in region.minZ..region.maxZ) {
                val cz = z shr 4
                val lz = z and 15
                for (x in region.minX..region.maxX) {
                    if (!insideShape(x, y, z)) continue
                    val chunk = world.getChunk(x shr 4, cy, cz) ?: continue
                    val lx = x and 15
                    val existing = chunk.getBlockUnchecked(lx, ly, lz)
                    if (!matchesReplace(existing)) continue

                    val localIdx = (ly shl 8) or (lz shl 4) or lx
                    if (chunk.blocks[localIdx] != targetBlock.id) {
                        chunk.blocks[localIdx] = targetBlock.id
                        if (force && chunk.isStructureBlockUnchecked(lx, ly, lz)) {
                            chunk.setStructureBlock(lx, ly, lz, false)
                        }
                        chunk.saveEpoch++
                        chunk.needsSave = true
                        touchedChunks.add(chunk)
                        changedCount++
                    }
                }
            }
        }

        // Single deferred lighting + mesh dirty mark per touched chunk (no per-block notification spam)
        for (chunk in touchedChunks) {
            chunk.recalculateEmpty()
            chunk.markDirty()
            world.lightEngine.scheduleChunkLightUpdate(chunk)
        }

        if (countOut != null) countOut.value = changedCount
        return ApiResult.OK
    }

    private fun matchesSimpleTag(block: BlockType, tag: String): Boolean {
        return when (tag) {
            "air" -> block.isAir
            "solid" -> block.isSolid
            "opaque" -> block.isOpaque
            "transparent" -> block.isTransparent
            "cutout" -> block.isCutout
            else -> block.identifier.path.equals(tag, ignoreCase = true)
        }
    }
}
