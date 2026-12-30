package com.nitrous.tessellate.audio

import com.nitrous.tessellate.math.Vec3
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Block geometry categories used by [OcclusionSystem] for shape-aware audio occlusion.
 */
enum class BlockShapeKind(val defaultBaseOcclusion: Float) {
    AIR(0.0f),
    FULL(1.0f),
    SLAB(0.5f),
    STAIRS(0.75f),
    CUSTOM(1.0f)
}

/**
 * Describes a block's acoustic occlusion geometry including shape, yaw rotation, and vertical orientation.
 *
 * - Full block: base occlusion `1.0`
 * - Slab: base occlusion `0.5`
 * - Stairs: base occlusion `0.75` with an actual open quadrant hole positioned according to
 *   [rotationQuarterTurns] (0 = opening faces -Z/North, 1 = +X/East, 2 = +Z/South, 3 = -X/West)
 *   and [upsideDown].
 */
data class BlockShapeDescriptor(
    val kind: BlockShapeKind,
    val rotationQuarterTurns: Int = 0,
    val upsideDown: Boolean = false,
    val baseOcclusion: Float = kind.defaultBaseOcclusion
) {
    val normalizedRotation: Int
        get() = ((rotationQuarterTurns % 4) + 4) % 4

    /**
     * Evaluates point occupancy inside the unit voxel `[0, 1)^3` for shape-aware occlusion.
     * Returns `1.0f` when the sample hits solid geometry and `0.0f` when passing through an open hole.
     */
    fun sampleLocalOcclusion(localX: Float, localY: Float, localZ: Float): Float {
        val lx = localX.coerceIn(0.0f, 0.9999f)
        val ly = localY.coerceIn(0.0f, 0.9999f)
        val lz = localZ.coerceIn(0.0f, 0.9999f)

        return when (kind) {
            BlockShapeKind.AIR -> 0.0f
            BlockShapeKind.FULL -> 1.0f
            BlockShapeKind.SLAB -> {
                val solid = if (upsideDown) ly >= 0.5f else ly < 0.5f
                if (solid) 1.0f else 0.0f
            }
            BlockShapeKind.STAIRS -> {
                val inStepHalf = if (upsideDown) ly < 0.5f else ly >= 0.5f
                if (!inStepHalf) {
                    // Full solid base slab of the stair
                    1.0f
                } else {
                    // Rotate XZ coordinates into canonical space where rotation 0 has the hole at z < 0.5
                    val holeTest = isInStairHoleCanonical(lx, lz, normalizedRotation)
                    if (holeTest) 0.0f else 1.0f
                }
            }
            BlockShapeKind.CUSTOM -> baseOcclusion.coerceIn(0.0f, 1.0f)
        }
    }

    /**
     * Computes effective occlusion in `[0.0, 1.0]` for a ray passing through this block from
     * normalized local entry point `(entryX, entryY, entryZ)` along direction `(dirX, dirY, dirZ)`.
     *
     * For stairs, the formula integrates the solid 3/4 geometry minus the rotated open quadrant hole,
     * so rays traversing the hole experience reduced occlusion compared to the solid back wall.
     */
    fun computeDirectionalOcclusion(
        entryX: Float = 0.5f,
        entryY: Float = 0.5f,
        entryZ: Float = 0.5f,
        dirX: Float = 0.0f,
        dirY: Float = 0.0f,
        dirZ: Float = 1.0f
    ): Float {
        return when (kind) {
            BlockShapeKind.AIR -> 0.0f
            BlockShapeKind.FULL -> 1.0f
            BlockShapeKind.SLAB -> 0.5f
            BlockShapeKind.STAIRS -> {
                val base = baseOcclusion.coerceIn(0.0f, 1.0f)
                val len = sqrt((dirX * dirX + dirY * dirY + dirZ * dirZ).toDouble()).toFloat()
                if (len < 1e-5f) return base

                val nx = dirX / len
                val ny = dirY / len
                val nz = dirZ / len
                val rot = normalizedRotation

                // Sample 4 points across the ray segment to capture the open stair hole with rotation
                var holeHits = 0
                val samples = 4
                for (i in 0 until samples) {
                    val t = (i + 0.5f) / samples.toFloat() - 0.5f
                    val sx = (entryX + nx * t).coerceIn(0.0f, 0.9999f)
                    val sy = (entryY + ny * t).coerceIn(0.0f, 0.9999f)
                    val sz = (entryZ + nz * t).coerceIn(0.0f, 0.9999f)
                    if (sampleLocalOcclusion(sx, sy, sz) == 0.0f) {
                        holeHits++
                    }
                }
                val holeFraction = holeHits.toFloat() / samples.toFloat()

                // Combine direction alignment toward the open face with exact hole fraction
                val holeFacingDot = when (rot) {
                    0 -> -nz // hole faces -Z (North)
                    1 -> nx  // hole faces +X (East)
                    2 -> nz  // hole faces +Z (South)
                    else -> -nx // hole faces -X (West)
                }
                val rotationalRelief = if (holeFraction > 0.0f) {
                    holeFraction * (0.25f + 0.15f * abs(holeFacingDot))
                } else {
                    0.0f
                }
                (base - rotationalRelief + if (holeHits == 0 && base < 1.0f) 0.10f * (1.0f - abs(holeFacingDot)) else 0.0f)
                    .coerceIn(0.0f, 1.0f)
            }
            BlockShapeKind.CUSTOM -> baseOcclusion.coerceIn(0.0f, 1.0f)
        }
    }

    companion object {
        val AIR = BlockShapeDescriptor(BlockShapeKind.AIR, baseOcclusion = 0.0f)
        val FULL = BlockShapeDescriptor(BlockShapeKind.FULL, baseOcclusion = 1.0f)
        val SLAB = BlockShapeDescriptor(BlockShapeKind.SLAB, baseOcclusion = 0.5f)
        val STAIRS = BlockShapeDescriptor(BlockShapeKind.STAIRS, baseOcclusion = 0.75f)

        /**
         * Returns true if `(lx, lz)` lies inside the open upper quadrant hole for a stair rotated
         * by [rotation] quarter turns around +Y:
         * - 0 (North): hole at `z < 0.5`
         * - 1 (East):  hole at `x >= 0.5`
         * - 2 (South): hole at `z >= 0.5`
         * - 3 (West):  hole at `x < 0.5`
         */
        fun isInStairHoleCanonical(lx: Float, lz: Float, rotation: Int): Boolean {
            return when (((rotation % 4) + 4) % 4) {
                0 -> lz < 0.5f
                1 -> lx >= 0.5f
                2 -> lz >= 0.5f
                else -> lx < 0.5f
            }
        }
    }
}

/**
 * Provides block acoustic shape descriptors derived from world/mod block metadata.
 */
fun interface BlockShapeResolver {
    fun resolveBlockShape(wx: Int, wy: Int, wz: Int): BlockShapeDescriptor
}

/**
 * Configuration for [OcclusionSystem].
 *
 * [gridSize] is a player setting whose default comes from the first-launch benchmark.
 * [recomputeIntervalTicks] is clamped to `[5, 30]` ticks with default `10`.
 */
data class OcclusionConfig(
    val gridSize: Int = DEFAULT_GRID_SIZE,
    val recomputeIntervalTicks: Int = DEFAULT_RECOMPUTE_INTERVAL_TICKS,
    val maxOcclusionAttenuation: Float = 0.99f,
    val granularityScale: Int = 1,
    val verticalSampleSpan: Int = 2
) {
    val clampedGridSize: Int
        get() = gridSize.coerceIn(MIN_GRID_SIZE, MAX_GRID_SIZE)

    val clampedRecomputeIntervalTicks: Int
        get() = recomputeIntervalTicks.coerceIn(MIN_RECOMPUTE_INTERVAL_TICKS, MAX_RECOMPUTE_INTERVAL_TICKS)

    val clampedGranularityScale: Int
        get() = granularityScale.coerceIn(1, 4)

    companion object {
        const val MIN_GRID_SIZE = 8
        const val MAX_GRID_SIZE = 128
        const val DEFAULT_GRID_SIZE = 16

        const val MIN_RECOMPUTE_INTERVAL_TICKS = 5
        const val MAX_RECOMPUTE_INTERVAL_TICKS = 30
        const val DEFAULT_RECOMPUTE_INTERVAL_TICKS = 10
    }
}

/**
 * Shared 2D 4-bit graded occlusion cache centered on the listener (TDD-033.5 Part A2).
 *
 * Key invariants:
 * - Each cell stores a 4-bit value `0..15` (two cells packed per byte), mapping linearly to `[0.0, 1.0]`.
 * - Shape-aware occlusion integrates full blocks (`1.0`), slabs (`0.5`), rotated stairs (`0.75` with hole),
 *   and custom mod block-shape descriptors.
 * - Moving the listener invalidates the spatial cache origin lazily; it NEVER triggers a full-grid rebuild.
 * - Sound start/move triggers incremental recompute around the source.
 * - World/block/chunk changes mark cells dirty for periodic tickwise recompute (`5..30` ticks, default `10`).
 */
class OcclusionSystem(
    initialConfig: OcclusionConfig = OcclusionConfig(),
    @Volatile var blockShapeResolver: BlockShapeResolver? = null
) {
    private val lock = Any()

    @Volatile
    var config: OcclusionConfig = initialConfig
        private set

    private var gridSize: Int = initialConfig.clampedGridSize
    private var halfGrid: Int = gridSize / 2
    private var originWorldX: Int = 0
    private var originWorldZ: Int = 0
    private var sampleWorldY: Int = 64

    // Packed 4-bit nibble cache: low nibble = even cell index, high nibble = odd cell index
    private var packedCells: ByteArray = ByteArray((gridSize * gridSize + 1) / 2)
    private var dirtyCells: BooleanArray = BooleanArray(gridSize * gridSize)

    private var cacheOriginDirty: Boolean = true
    private var geometryDirty: Boolean = true
    private var ticksSincePeriodicRecompute: Int = 0

    // Telemetry for verification & benchmarking
    @Volatile var incrementalRecomputeCount: Long = 0L
        private set
    @Volatile var periodicRecomputeCount: Long = 0L
        private set
    @Volatile var fullGridRecomputeOnListenerMoveCount: Long = 0L
        private set
    @Volatile var invalidationCount: Long = 0L
        private set
    @Volatile var lastDirtyCellCount: Int = 0
        private set

    fun updateConfig(newConfig: OcclusionConfig) {
        synchronized(lock) {
            val newSize = newConfig.clampedGridSize
            config = newConfig
            if (newSize != gridSize) {
                gridSize = newSize
                halfGrid = newSize / 2
                packedCells = ByteArray((newSize * newSize + 1) / 2)
                dirtyCells = BooleanArray(newSize * newSize)
            }
            markAllDirtyLocked()
        }
    }

    fun getGridSize(): Int = gridSize

    fun getPackedByteCount(): Int = synchronized(lock) { packedCells.size }

    /**
     * Listener move invalidates the listener-relative cache origin without triggering a full-grid rebuild.
     */
    fun onListenerMoved(listenerPos: Vec3) {
        synchronized(lock) {
            val newX = floor(listenerPos.x).toInt()
            val newY = floor(listenerPos.y).toInt()
            val newZ = floor(listenerPos.z).toInt()
            val movedHorizontally = (newX != originWorldX || newZ != originWorldZ)
            val movedVertically = (newY != sampleWorldY)
            if (!movedHorizontally && !movedVertically) return

            val dx = newX - originWorldX
            val dz = newZ - originWorldZ
            originWorldX = newX
            originWorldZ = newZ
            sampleWorldY = newY
            cacheOriginDirty = true
            invalidationCount++

            if (movedHorizontally) {
                shiftCacheLocked(dx, dz)
            }
            if (movedVertically) {
                // Defer evaluation to periodic tickwise or source-incremental recompute
                markAllDirtyLocked()
            }
        }
    }

    /**
     * Triggered when a sound starts or moves: incrementally updates occlusion cells around [sourcePos].
     */
    fun onSourceMoved(sourcePos: Vec3, radiusCells: Int = 2) {
        recomputeAroundSource(sourcePos, radiusCells)
    }

    /**
     * Triggered when a world block changes: marks affected cache cell(s) dirty.
     */
    fun onBlockChanged(wx: Int, wy: Int, wz: Int) {
        synchronized(lock) {
            invalidationCount++
            val radius = 1
            for (dz in -radius..radius) {
                for (dx in -radius..radius) {
                    markCellDirtyWorldLocked(wx + dx, wz + dz)
                }
            }
            geometryDirty = true
        }
    }

    /**
     * Triggered when a chunk loads, unloads, or finishes geometry rebuild.
     */
    fun onChunkChanged(chunkX: Int, chunkZ: Int) {
        synchronized(lock) {
            invalidationCount++
            val minX = chunkX * 16
            val maxX = minX + 15
            val minZ = chunkZ * 16
            val maxZ = minZ + 15
            val gMinX = originWorldX - halfGrid
            val gMaxX = gMinX + gridSize - 1
            val gMinZ = originWorldZ - halfGrid
            val gMaxZ = gMinZ + gridSize - 1

            val startX = maxOf(minX, gMinX)
            val endX = minOf(maxX, gMaxX)
            val startZ = maxOf(minZ, gMinZ)
            val endZ = minOf(maxZ, gMaxZ)
            if (startX <= endX && startZ <= endZ) {
                for (z in startZ..endZ) {
                    for (x in startX..endX) {
                        markCellDirtyWorldLocked(x, z)
                    }
                }
                geometryDirty = true
            }
        }
    }

    /**
     * Triggered on broad world geometry changes (e.g., world load/swap).
     */
    fun onWorldGeometryChanged() {
        synchronized(lock) {
            invalidationCount++
            markAllDirtyLocked()
        }
    }

    /**
     * Incrementally recomputes cached 4-bit occlusion values in a square neighborhood around [sourcePos].
     */
    fun recomputeAroundSource(sourcePos: Vec3, radiusCells: Int = 2): Int {
        val resolver = blockShapeResolver
        val clampedRadius = radiusCells.coerceIn(0, halfGrid)
        val sx = floor(sourcePos.x).toInt()
        val sy = floor(sourcePos.y).toInt()
        val sz = floor(sourcePos.z).toInt()
        var updated = 0

        synchronized(lock) {
            for (dz in -clampedRadius..clampedRadius) {
                for (dx in -clampedRadius..clampedRadius) {
                    val wx = sx + dx
                    val wz = sz + dz
                    val idx = worldToIndexLocked(wx, wz)
                    if (idx >= 0) {
                        val occ = if (resolver != null) {
                            computeColumnOcclusion(resolver, wx, sy, wz)
                        } else {
                            dequantize4Bit(getNibbleLocked(idx))
                        }
                        setNibbleLocked(idx, quantizeTo4Bit(occ))
                        dirtyCells[idx] = false
                        updated++
                    }
                }
            }
            incrementalRecomputeCount++
            recountDirtyLocked()
        }
        return updated
    }

    /**
     * Advances the periodic tickwise recompute cadence (`5..30` ticks, default `10`).
     * Returns true when a periodic recompute executed on this tick.
     */
    fun onTick(listenerPos: Vec3): Boolean {
        onListenerMoved(listenerPos)
        val interval = config.clampedRecomputeIntervalTicks
        val resolver = blockShapeResolver
        synchronized(lock) {
            ticksSincePeriodicRecompute++
            if (ticksSincePeriodicRecompute < interval) {
                return false
            }
            ticksSincePeriodicRecompute = 0
            if (!cacheOriginDirty && !geometryDirty && lastDirtyCellCount == 0) {
                return false
            }

            if (resolver != null) {
                val baseX = originWorldX - halfGrid
                val baseZ = originWorldZ - halfGrid
                for (gz in 0 until gridSize) {
                    for (gx in 0 until gridSize) {
                        val idx = gz * gridSize + gx
                        if (dirtyCells[idx]) {
                            val occ = computeColumnOcclusion(resolver, baseX + gx, sampleWorldY, baseZ + gz)
                            setNibbleLocked(idx, quantizeTo4Bit(occ))
                            dirtyCells[idx] = false
                        }
                    }
                }
            } else {
                for (i in dirtyCells.indices) {
                    dirtyCells[i] = false
                }
            }

            cacheOriginDirty = false
            geometryDirty = false
            lastDirtyCellCount = 0
            periodicRecomputeCount++
            return true
        }
    }

    fun isCacheOriginDirty(): Boolean = synchronized(lock) { cacheOriginDirty }

    fun getDirtyCellCount(): Int = synchronized(lock) { lastDirtyCellCount }

    fun getTicksSincePeriodicRecompute(): Int = synchronized(lock) { ticksSincePeriodicRecompute }

    /**
     * Directly writes a 4-bit quantized occlusion value (`0..15`) for world cell `(wx, wz)`.
     * Values outside the listener-centered cache window are ignored safely.
     */
    fun setCellRaw(wx: Int, wz: Int, rawValue: Int): Boolean {
        synchronized(lock) {
            val idx = worldToIndexLocked(wx, wz)
            if (idx < 0) return false
            setNibbleLocked(idx, rawValue.coerceIn(0, MAX_NIBBLE_VALUE))
            dirtyCells[idx] = false
            recountDirtyLocked()
            return true
        }
    }

    /**
     * Directly writes a floating-point occlusion `[0.0, 1.0]` quantized into the 4-bit cache.
     */
    fun setCellOcclusion(wx: Int, wz: Int, occlusion: Float): Boolean {
        return setCellRaw(wx, wz, quantizeTo4Bit(occlusion))
    }

    /**
     * Reads the 4-bit quantized occlusion value (`0..15`) for `(wx, wz)`. Returns `0` outside cache bounds.
     */
    fun getCellRaw(wx: Int, wz: Int): Int {
        synchronized(lock) {
            val idx = worldToIndexLocked(wx, wz)
            if (idx < 0) return 0
            return getNibbleLocked(idx)
        }
    }

    /**
     * Reads the normalized occlusion fraction in `[0.0, 1.0]` from the 4-bit cache.
     */
    fun getCellOcclusion(wx: Int, wz: Int): Float = dequantize4Bit(getCellRaw(wx, wz))

    /**
     * Computes occlusion attenuation multiplier `A_occlusion ∈ [0.0, 1.0]` between [listener] and [source].
     * `1.0f` = unobstructed, lower values = attenuated by walls/slabs/stairs along the line of sight.
     */
    fun computeOcclusionAttenuation(listener: Vec3, source: Vec3): Float {
        val dx = source.x - listener.x
        val dy = source.y - listener.y
        val dz = source.z - listener.z
        val dist = sqrt(dx * dx + dy * dy + dz * dz)
        if (dist < 0.05) return 1.0f

        val maxOcc = config.maxOcclusionAttenuation.coerceIn(0.0f, 1.0f)
        val stepCount = max(1, (dist * config.clampedGranularityScale * 2.0).toInt()).coerceAtMost(96)
        val resolver = blockShapeResolver

        val dirX = (dx / dist).toFloat()
        val dirY = (dy / dist).toFloat()
        val dirZ = (dz / dist).toFloat()

        var accumulatedOcclusion = 0.0f
        var lastWx = Int.MIN_VALUE
        var lastWy = Int.MIN_VALUE
        var lastWz = Int.MIN_VALUE

        for (i in 1 until stepCount) {
            val t = i.toDouble() / stepCount.toDouble()
            val px = listener.x + dx * t
            val py = listener.y + dy * t
            val pz = listener.z + dz * t

            val wx = floor(px).toInt()
            val wy = floor(py).toInt()
            val wz = floor(pz).toInt()
            if (wx == lastWx && wy == lastWy && wz == lastWz) continue
            lastWx = wx
            lastWy = wy
            lastWz = wz

            val cellOcc = if (resolver != null) {
                val shape = resolver.resolveBlockShape(wx, wy, wz)
                val entryX = (px - wx).toFloat()
                val entryY = (py - wy).toFloat()
                val entryZ = (pz - wz).toFloat()
                val dirOcc = shape.computeDirectionalOcclusion(entryX, entryY, entryZ, dirX, dirY, dirZ)
                // Keep 4-bit cache consistent with observed quantized value
                dequantize4Bit(quantizeTo4Bit(dirOcc))
            } else {
                getCellOcclusion(wx, wz)
            }

            if (cellOcc > 0.0f) {
                // Smooth multiplicative accumulation so slabs/stairs soften sound while stacked full blocks strongly muffle
                accumulatedOcclusion += cellOcc * (1.0f - accumulatedOcclusion)
                if (accumulatedOcclusion >= 0.999f) {
                    accumulatedOcclusion = 1.0f
                    break
                }
            }
        }

        return (1.0f - (accumulatedOcclusion * maxOcc)).coerceIn(0.0f, 1.0f)
    }

    private fun computeColumnOcclusion(resolver: BlockShapeResolver, wx: Int, wy: Int, wz: Int): Float {
        val centerShape = resolver.resolveBlockShape(wx, wy, wz)
        val centerOcc = centerShape.computeDirectionalOcclusion()
        val span = config.verticalSampleSpan.coerceIn(0, 3)
        if (span == 0) return centerOcc

        var weightedSum = centerOcc * 2.0f
        var weightTotal = 2.0f
        for (dy in 1..span) {
            val weight = 1.0f / (dy + 1).toFloat()
            weightedSum += resolver.resolveBlockShape(wx, wy + dy, wz).baseOcclusion.coerceIn(0f, 1f) * weight
            weightTotal += weight
        }
        return (weightedSum / weightTotal).coerceIn(0.0f, 1.0f)
    }

    private fun shiftCacheLocked(dx: Int, dz: Int) {
        if (abs(dx) >= gridSize || abs(dz) >= gridSize) {
            packedCells.fill(0)
            markAllDirtyLocked()
            return
        }
        val nextPacked = ByteArray(packedCells.size)
        val nextDirty = BooleanArray(dirtyCells.size) { true }

        for (nz in 0 until gridSize) {
            val oz = nz + dz
            if (oz !in 0 until gridSize) continue
            for (nx in 0 until gridSize) {
                val ox = nx + dx
                if (ox !in 0 until gridSize) continue
                val oldIdx = oz * gridSize + ox
                val newIdx = nz * gridSize + nx
                val oldVal = getNibbleLocked(oldIdx)
                setNibbleInArray(nextPacked, newIdx, oldVal)
                nextDirty[newIdx] = dirtyCells[oldIdx]
            }
        }

        packedCells = nextPacked
        dirtyCells = nextDirty
        recountDirtyLocked()
    }

    private fun markAllDirtyLocked() {
        dirtyCells.fill(true)
        lastDirtyCellCount = dirtyCells.size
        geometryDirty = true
    }

    private fun markCellDirtyWorldLocked(wx: Int, wz: Int) {
        val idx = worldToIndexLocked(wx, wz)
        if (idx >= 0 && !dirtyCells[idx]) {
            dirtyCells[idx] = true
            lastDirtyCellCount++
        }
    }

    private fun recountDirtyLocked() {
        var count = 0
        for (d in dirtyCells) {
            if (d) count++
        }
        lastDirtyCellCount = count
    }

    private fun worldToIndexLocked(wx: Int, wz: Int): Int {
        val gx = wx - (originWorldX - halfGrid)
        val gz = wz - (originWorldZ - halfGrid)
        if (gx !in 0 until gridSize || gz !in 0 until gridSize) return -1
        return gz * gridSize + gx
    }

    private fun getNibbleLocked(cellIndex: Int): Int {
        val byteVal = packedCells[cellIndex ushr 1].toInt() and 0xFF
        return if ((cellIndex and 1) == 0) {
            byteVal and 0x0F
        } else {
            (byteVal ushr 4) and 0x0F
        }
    }

    private fun setNibbleLocked(cellIndex: Int, nibble: Int) {
        setNibbleInArray(packedCells, cellIndex, nibble)
    }

    private fun setNibbleInArray(target: ByteArray, cellIndex: Int, nibble: Int) {
        val byteIndex = cellIndex ushr 1
        val safe = nibble and 0x0F
        val current = target[byteIndex].toInt() and 0xFF
        val updated = if ((cellIndex and 1) == 0) {
            (current and 0xF0) or safe
        } else {
            (current and 0x0F) or (safe shl 4)
        }
        target[byteIndex] = updated.toByte()
    }

    companion object {
        const val MAX_NIBBLE_VALUE = 15

        fun quantizeTo4Bit(occlusion: Float): Int {
            return (occlusion.coerceIn(0.0f, 1.0f) * MAX_NIBBLE_VALUE.toFloat())
                .roundToInt()
                .coerceIn(0, MAX_NIBBLE_VALUE)
        }

        fun dequantize4Bit(rawNibble: Int): Float {
            return rawNibble.coerceIn(0, MAX_NIBBLE_VALUE).toFloat() / MAX_NIBBLE_VALUE.toFloat()
        }
    }
}
