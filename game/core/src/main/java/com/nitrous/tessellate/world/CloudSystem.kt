package com.nitrous.tessellate.world

import com.nitrous.tessellate.graphics.GlConstants
import com.nitrous.tessellate.graphics.GraphicsBackend
import com.nitrous.tessellate.graphics.Shader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Cloud rendering quality tier (TDD-036 §2).
 */
enum class CloudRenderTier(val wireId: String) {
    OFF("off"),
    FLAT("flat"),   // 2D quad grid at cloud altitude
    FANCY("fancy"); // 3D extruded prism grid with directional face shading

    companion object {
        fun fromWireId(raw: String?): CloudRenderTier =
            entries.firstOrNull { it.wireId.equals(raw?.trim(), ignoreCase = true) } ?: FANCY
    }
}

/**
 * Weather-driven cloud density preset (TDD-036 §2).
 */
enum class CloudWeatherVariant(val wireId: String, val baseThreshold: Int, val noiseSprinkleChance: Float) {
    CLEAR("clear", baseThreshold = 195, noiseSprinkleChance = 0.02f),
    PARTLY_CLOUDY("partly_cloudy", baseThreshold = 148, noiseSprinkleChance = 0.08f),
    CLOUDY("cloudy", baseThreshold = 112, noiseSprinkleChance = 0.18f),
    OVERCAST("overcast", baseThreshold = 78, noiseSprinkleChance = 0.30f);

    companion object {
        fun fromWireId(raw: String?): CloudWeatherVariant =
            entries.firstOrNull { it.wireId.equals(raw?.trim(), ignoreCase = true) } ?: PARTLY_CLOUDY
    }
}

/**
 * Authoritative configuration for the world-anchored cloud system (TDD-036 §2).
 * Drift vector is intentionally moddable via settings or Lua API (`clouds.setDirection`).
 */
data class CloudConfig(
    val tier: CloudRenderTier = CloudRenderTier.FANCY,
    val weatherVariant: CloudWeatherVariant = CloudWeatherVariant.PARTLY_CLOUDY,
    val driftDirX: Float = 1.0f,
    val driftDirZ: Float = 0.25f,
    val driftSpeedBlocksPerSec: Float = 2.4f,
    val cloudAltitudeY: Float = 192.0f,
    val cloudThicknessBlocks: Float = 4.0f,
    val cloudDistanceChunks: Int = 24,
    val cloudyNoiseEnabled: Boolean = true,
    val mapSizeTexels: Int = CloudMapTexture.DEFAULT_SIZE,
    val cellSizeBlocks: Int = CloudMapTexture.CELL_SIZE_BLOCKS
) {
    val worldSpanBlocks: Float
        get() = (mapSizeTexels * cellSizeBlocks).toFloat()

    val cloudDistanceBlocks: Float
        get() = (cloudDistanceChunks.coerceAtLeast(1) * 16).toFloat()

    val fadeStartBlocks: Float
        get() = (cloudDistanceBlocks * 0.65f).coerceAtLeast(16f)

    fun normalizedDriftDir(): Pair<Float, Float> {
        val len = sqrt(driftDirX * driftDirX + driftDirZ * driftDirZ)
        return if (len > 1e-5f) (driftDirX / len) to (driftDirZ / len) else 1f to 0f
    }
}

/**
 * 1 texel = 1 cloud cell (16×16 world blocks). A 512×512 map encodes an entire 8192×8192-block
 * cloud canopy with zero per-cloud vertex storage overhead (TDD-036 §2).
 */
class CloudMapTexture(
    val size: Int = DEFAULT_SIZE,
    val cellSizeBlocks: Int = CELL_SIZE_BLOCKS,
    val seed: Long = 1337L
) {
    /** Row-major alpha/density texel array (`0` = empty, `1..255` = cloud cell). */
    val texels: ByteArray = ByteArray(size * size)
    /** Contiguous blob ID per cell (`-1` = empty). */
    val blobIds: IntArray = IntArray(size * size) { -1 }

    var blobs: List<CloudBlob> = emptyList()
        private set

    var shapeBatches: List<CloudShapeBatch> = emptyList()
        private set

    var noiseSprinkledCellCount: Int = 0
        private set

    @Volatile
    var lastVariant: CloudWeatherVariant = CloudWeatherVariant.PARTLY_CLOUDY
        private set

    @Volatile
    var lastNoiseEnabled: Boolean = true
        private set

    init {
        generate(CloudWeatherVariant.PARTLY_CLOUDY, cloudyNoiseEnabled = true)
    }

    /**
     * Generates the deterministic cloud map texture, applies weather noise sprinkle for cloudy
     * variants, floods contiguous cells into [CloudBlob]s, and groups identical shapes into
     * [CloudShapeBatch]es.
     */
    fun generate(variant: CloudWeatherVariant, cloudyNoiseEnabled: Boolean) {
        lastVariant = variant
        lastNoiseEnabled = cloudyNoiseEnabled
        noiseSprinkledCellCount = 0
        texels.fill(0)
        blobIds.fill(-1)

        val threshold = variant.baseThreshold
        val sprinkleChance = if (cloudyNoiseEnabled) variant.noiseSprinkleChance else 0f
        var idx = 0
        for (z in 0 until size) {
            for (x in 0 until size) {
                val base = valueNoise2D(x, z, seed)
                val macro = valueNoise2D(x / 3, z / 3, seed xor 0x5A5A5A5AL)
                val combined = (base * 0.45f + macro * 0.55f).toInt().coerceIn(0, 255)
                if (combined >= threshold) {
                    texels[idx] = combined.toByte()
                } else if (sprinkleChance > 0f) {
                    val h = hash01(x, z, seed xor 0x2F6E2B1L)
                    if (h < sprinkleChance) {
                        texels[idx] = (threshold + 8).coerceAtMost(255).toByte()
                        noiseSprinkledCellCount++
                    }
                }
                idx++
            }
        }

        extractBlobsAndBatches()
    }

    fun isFilled(tx: Int, tz: Int): Boolean {
        val wx = ((tx % size) + size) % size
        val wz = ((tz % size) + size) % size
        return (texels[wz * size + wx].toInt() and 0xFF) != 0
    }

    /**
     * Samples an infinite world cell `(worldCellX, worldCellZ)` across tiled copies of this
     * `size×size` cloud forecast map, rotating each duplicate tile (`0°/90°/180°/270°`) so no
     * adjacent duplicate tiles ever share orientation (eliminates repeating seams).
     */
    fun sampleWorldCell(worldCellX: Long, worldCellZ: Long): Boolean {
        val s = size.toLong()
        val tileX = Math.floorDiv(worldCellX, s)
        val tileZ = Math.floorDiv(worldCellZ, s)
        val lx = Math.floorMod(worldCellX, s).toInt()
        val lz = Math.floorMod(worldCellZ, s).toInt()
        val maxIdx = size - 1
        val sx: Int
        val sz: Int
        when (tileRotationQuarterTurns(tileX, tileZ)) {
            1 -> { sx = maxIdx - lz; sz = lx }          // 90° CW
            2 -> { sx = maxIdx - lx; sz = maxIdx - lz } // 180°
            3 -> { sx = lz; sz = maxIdx - lx }          // 270° CW
            else -> { sx = lx; sz = lz }                // 0°
        }
        return (texels[sz * size + sx].toInt() and 0xFF) != 0
    }

    /**
     * Replaces the cloud pattern directly from decoded `world_sky_cloudforecast.png` texels
     * (`0` = clear, `1..255` = cloud) and rebuilds contiguous blobs & shape batches.
     */
    fun loadFromForecastTexels(sourceTexels: ByteArray, rebuildBlobs: Boolean = true) {
        val copyLen = minOf(texels.size, sourceTexels.size)
        texels.fill(0)
        blobIds.fill(-1)
        System.arraycopy(sourceTexels, 0, texels, 0, copyLen)
        noiseSprinkledCellCount = 0
        if (rebuildBlobs) {
            extractBlobsAndBatches()
        }
    }

    private fun extractBlobsAndBatches() {
        val maxQueue = size * size
        val queueX = IntArray(maxQueue)
        val queueZ = IntArray(maxQueue)
        val builtBlobs = ArrayList<CloudBlob>()
        var nextBlobId = 0

        for (z in 0 until size) {
            for (x in 0 until size) {
                val startIdx = z * size + x
                if ((texels[startIdx].toInt() and 0xFF) == 0 || blobIds[startIdx] != -1) continue

                var head = 0
                var tail = 0
                queueX[tail] = x
                queueZ[tail] = z
                tail++
                blobIds[startIdx] = nextBlobId

                var minX = x
                var maxX = x
                var minZ = z
                var maxZ = z
                var cellCount = 0

                // Bounded BFS — tail can never exceed maxQueue because every cell is visited at most once
                while (head < tail) {
                    val cx = queueX[head]
                    val cz = queueZ[head]
                    head++
                    cellCount++
                    if (cx < minX) minX = cx
                    if (cx > maxX) maxX = cx
                    if (cz < minZ) minZ = cz
                    if (cz > maxZ) maxZ = cz

                    val nx0 = cx - 1
                    val nx1 = cx + 1
                    val nz0 = cz - 1
                    val nz1 = cz + 1

                    if (nx0 >= 0) {
                        val ni = cz * size + nx0
                        if (blobIds[ni] == -1 && (texels[ni].toInt() and 0xFF) != 0) {
                            blobIds[ni] = nextBlobId; queueX[tail] = nx0; queueZ[tail] = cz; tail++
                        }
                    }
                    if (nx1 < size) {
                        val ni = cz * size + nx1
                        if (blobIds[ni] == -1 && (texels[ni].toInt() and 0xFF) != 0) {
                            blobIds[ni] = nextBlobId; queueX[tail] = nx1; queueZ[tail] = cz; tail++
                        }
                    }
                    if (nz0 >= 0) {
                        val ni = nz0 * size + cx
                        if (blobIds[ni] == -1 && (texels[ni].toInt() and 0xFF) != 0) {
                            blobIds[ni] = nextBlobId; queueX[tail] = cx; queueZ[tail] = nz0; tail++
                        }
                    }
                    if (nz1 < size) {
                        val ni = nz1 * size + cx
                        if (blobIds[ni] == -1 && (texels[ni].toInt() and 0xFF) != 0) {
                            blobIds[ni] = nextBlobId; queueX[tail] = cx; queueZ[tail] = nz1; tail++
                        }
                    }
                }

                // Compute canonical shape signature from bounding dims + relative cell occupancy hash
                val w = maxX - minX + 1
                val d = maxZ - minZ + 1
                var sig = (w.toLong() shl 32) xor (d.toLong() and 0xFFFFFFFFL)
                sig = sig * 31L + cellCount.toLong()
                val sampleCells = IntArray(cellCount * 2)
                var sc = 0
                for (i in 0 until head) {
                    val rx = queueX[i] - minX
                    val rz = queueZ[i] - minZ
                    sampleCells[sc++] = rx
                    sampleCells[sc++] = rz
                    sig = sig * 1315423911L + ((rx * 73856093) xor (rz * 19349663))
                }

                builtBlobs.add(
                    CloudBlob(
                        id = nextBlobId,
                        minTexelX = minX,
                        minTexelZ = minZ,
                        widthCells = w,
                        depthCells = d,
                        cellCount = cellCount,
                        shapeSignature = sig,
                        localCellsXZ = sampleCells
                    )
                )
                nextBlobId++
            }
        }

        val grouped = LinkedHashMap<Long, MutableList<CloudBlob>>()
        for (blob in builtBlobs) {
            grouped.getOrPut(blob.shapeSignature) { ArrayList() }.add(blob)
        }
        val finalBlobs = ArrayList<CloudBlob>(builtBlobs.size)
        val builtBatches = ArrayList<CloudShapeBatch>(grouped.size)
        for ((sig, list) in grouped) {
            // Share one greedy-merged geometry template across every blob with the same shape signature
            val sharedGeometry = CloudBlobMergedGeometry.build(list[0].widthCells, list[0].depthCells, list[0].localCellsXZ)
            for (i in 0 until list.size) {
                val updated = list[i].copy(mergedGeometry = sharedGeometry)
                list[i] = updated
                finalBlobs.add(updated)
            }
            builtBatches.add(CloudShapeBatch(shapeSignature = sig, blobs = list))
        }

        blobs = finalBlobs
        shapeBatches = builtBatches
    }

    private fun hashInt(x: Int, z: Int, seed: Long): Long {
        var h = seed xor (x.toLong() * 0x9E3779B97F4A7C15UL.toLong()) xor (z.toLong() * 0xBF58476D1CE4E5B9UL.toLong())
        h = (h xor (h ushr 30)) * 0xBF58476D1CE4E5B9UL.toLong()
        h = (h xor (h ushr 27)) * 0x94D049BB133111EBUL.toLong()
        return h xor (h ushr 31)
    }

    private fun hash01(x: Int, z: Int, seed: Long): Float =
        ((hashInt(x, z, seed) ushr 40).toInt() and 0xFFFFFF) / 16777216f

    private fun valueNoise2D(x: Int, z: Int, seed: Long): Float {
        val period = 8
        val gx = floor(x.toDouble() / period).toInt()
        val gz = floor(z.toDouble() / period).toInt()
        val fx = (x - gx * period).toFloat() / period.toFloat()
        val fz = (z - gz * period).toFloat() / period.toFloat()
        val sx = fx * fx * (3f - 2f * fx)
        val sz = fz * fz * (3f - 2f * fz)
        val n00 = hash01(gx, gz, seed)
        val n10 = hash01(gx + 1, gz, seed)
        val n01 = hash01(gx, gz + 1, seed)
        val n11 = hash01(gx + 1, gz + 1, seed)
        val nx0 = n00 + (n10 - n00) * sx
        val nx1 = n01 + (n11 - n01) * sx
        return (nx0 + (nx1 - nx0) * sz) * 255f
    }

    companion object {
        const val DEFAULT_SIZE: Int = 512
        const val CELL_SIZE_BLOCKS: Int = 16
        const val CLOUD_FORECAST_ASSET_PATH: String = "textures/world_sky_cloudforecast.png"

        /**
         * Deterministic quarter-turn rotation (`0..3` -> `0°/90°/180°/270°`) for tiled cloud
         * forecast duplicates. Adjacent horizontal tiles differ by `±1 mod 4` and adjacent
         * vertical tiles differ by `±2 mod 4`, guaranteeing no neighbor ever shares orientation.
         */
        fun tileRotationQuarterTurns(tileX: Long, tileZ: Long): Int {
            val raw = (tileX + tileZ * 2L) and 3L
            return raw.toInt()
        }
    }
}

/**
 * Precomputed greedy-merged local-space mesh for a [CloudBlob].
 *
 * Contiguous horizontal cells are merged into maximal rectangles for top/bottom faces, and
 * perimeter vertical faces are emitted ONLY on exposed exterior edges and greedy-merged along
 * contiguous spans. A solid `w x d` rectangle emits exactly **6 quads / 12 tris** in FANCY mode
 * (instead of `w * d * 12`) and **1 quad / 2 tris** in FLAT mode (instead of `w * d * 2`).
 */
class CloudBlobMergedGeometry(
    /** Packed `(x0, z0, x1, z1)` rects in local cell coordinates (`4` floats per flat quad). */
    val flatRects: FloatArray,
    /**
     * Packed `(ax, ayFlag, az, bx, byFlag, bz, cx, cyFlag, cz, dx, dyFlag, dz, shade)` quads
     * (`13` floats per fancy quad). `yFlag == 0f` maps to `relBottomY`, `1f` maps to `relTopY`.
     */
    val fancyQuads: FloatArray
) {
    val flatQuadCount: Int get() = flatRects.size / 4
    val flatTriangleCount: Int get() = flatQuadCount * 2
    val fancyQuadCount: Int get() = fancyQuads.size / 13
    val fancyTriangleCount: Int get() = fancyQuadCount * 2

    companion object {
        val EMPTY = CloudBlobMergedGeometry(FloatArray(0), FloatArray(0))

        private const val SHADE_TOP = 1.0f
        private const val SHADE_BOTTOM = 0.72f
        private const val SHADE_NORTH = 0.86f
        private const val SHADE_SOUTH = 0.86f
        private const val SHADE_WEST = 0.80f
        private const val SHADE_EAST = 0.90f

        fun build(widthCells: Int, depthCells: Int, localCellsXZ: IntArray): CloudBlobMergedGeometry {
            if (widthCells <= 0 || depthCells <= 0 || localCellsXZ.isEmpty()) return EMPTY
            val grid = BooleanArray(widthCells * depthCells)
            var i = 0
            while (i + 1 < localCellsXZ.size) {
                val rx = localCellsXZ[i]
                val rz = localCellsXZ[i + 1]
                if (rx in 0 until widthCells && rz in 0 until depthCells) {
                    grid[rz * widthCells + rx] = true
                }
                i += 2
            }

            // 1. Greedy 2D rectangle merge for Top (+Y) / Bottom (-Y) / Flat quads
            val consumed = BooleanArray(widthCells * depthCells)
            val flatList = ArrayList<Float>(16)
            for (z in 0 until depthCells) {
                val rowOff = z * widthCells
                var x = 0
                while (x < widthCells) {
                    val idx = rowOff + x
                    if (!grid[idx] || consumed[idx]) {
                        x++
                        continue
                    }
                    var w = 1
                    while (x + w < widthCells) {
                        val ni = rowOff + x + w
                        if (!grid[ni] || consumed[ni]) break
                        w++
                    }
                    var d = 1
                    outer@ while (z + d < depthCells) {
                        val nextRow = (z + d) * widthCells
                        for (dx in 0 until w) {
                            val ni = nextRow + x + dx
                            if (!grid[ni] || consumed[ni]) break@outer
                        }
                        d++
                    }
                    for (dz in 0 until d) {
                        val rOff = (z + dz) * widthCells
                        for (dx in 0 until w) {
                            consumed[rOff + x + dx] = true
                        }
                    }
                    flatList.add(x.toFloat())
                    flatList.add(z.toFloat())
                    flatList.add((x + w).toFloat())
                    flatList.add((z + d).toFloat())
                    x += w
                }
            }

            val flatArr = FloatArray(flatList.size) { flatList[it] }
            val fancyList = ArrayList<Float>((flatArr.size / 4) * 2 * 13 + 64)

            // Emit Top (+Y) and Bottom (-Y) from greedy merged rects
            var r = 0
            while (r + 3 < flatArr.size) {
                val x0 = flatArr[r]
                val z0 = flatArr[r + 1]
                val x1 = flatArr[r + 2]
                val z1 = flatArr[r + 3]
                // Top (+Y)
                appendQuad(fancyList, x0, 1f, z0, x1, 1f, z0, x1, 1f, z1, x0, 1f, z1, SHADE_TOP)
                // Bottom (-Y)
                appendQuad(fancyList, x0, 0f, z1, x1, 0f, z1, x1, 0f, z0, x0, 0f, z0, SHADE_BOTTOM)
                r += 4
            }

            // 2. Exposed perimeter side faces, greedy-merged along contiguous spans
            for (z in 0 until depthCells) {
                val rowOff = z * widthCells
                // North (-Z): edge at z where cell (x, z - 1) is empty
                var x = 0
                while (x < widthCells) {
                    val exposed = grid[rowOff + x] && (z == 0 || !grid[(z - 1) * widthCells + x])
                    if (!exposed) {
                        x++
                        continue
                    }
                    var run = 1
                    while (x + run < widthCells) {
                        val nx = x + run
                        val nextExposed = grid[rowOff + nx] && (z == 0 || !grid[(z - 1) * widthCells + nx])
                        if (!nextExposed) break
                        run++
                    }
                    val x0 = x.toFloat()
                    val x1 = (x + run).toFloat()
                    val zf = z.toFloat()
                    appendQuad(fancyList, x0, 0f, zf, x1, 0f, zf, x1, 1f, zf, x0, 1f, zf, SHADE_NORTH)
                    x += run
                }

                // South (+Z): edge at z + 1 where cell (x, z + 1) is empty
                x = 0
                while (x < widthCells) {
                    val exposed = grid[rowOff + x] && (z == depthCells - 1 || !grid[(z + 1) * widthCells + x])
                    if (!exposed) {
                        x++
                        continue
                    }
                    var run = 1
                    while (x + run < widthCells) {
                        val nx = x + run
                        val nextExposed = grid[rowOff + nx] && (z == depthCells - 1 || !grid[(z + 1) * widthCells + nx])
                        if (!nextExposed) break
                        run++
                    }
                    val x0 = x.toFloat()
                    val x1 = (x + run).toFloat()
                    val zf = (z + 1).toFloat()
                    appendQuad(fancyList, x1, 0f, zf, x0, 0f, zf, x0, 1f, zf, x1, 1f, zf, SHADE_SOUTH)
                    x += run
                }
            }

            for (x in 0 until widthCells) {
                // West (-X): edge at x where cell (x - 1, z) is empty
                var z = 0
                while (z < depthCells) {
                    val exposed = grid[z * widthCells + x] && (x == 0 || !grid[z * widthCells + (x - 1)])
                    if (!exposed) {
                        z++
                        continue
                    }
                    var run = 1
                    while (z + run < depthCells) {
                        val nz = z + run
                        val nextExposed = grid[nz * widthCells + x] && (x == 0 || !grid[nz * widthCells + (x - 1)])
                        if (!nextExposed) break
                        run++
                    }
                    val xf = x.toFloat()
                    val z0 = z.toFloat()
                    val z1 = (z + run).toFloat()
                    appendQuad(fancyList, xf, 0f, z1, xf, 0f, z0, xf, 1f, z0, xf, 1f, z1, SHADE_WEST)
                    z += run
                }

                // East (+X): edge at x + 1 where cell (x + 1, z) is empty
                z = 0
                while (z < depthCells) {
                    val exposed = grid[z * widthCells + x] && (x == widthCells - 1 || !grid[z * widthCells + (x + 1)])
                    if (!exposed) {
                        z++
                        continue
                    }
                    var run = 1
                    while (z + run < depthCells) {
                        val nz = z + run
                        val nextExposed = grid[nz * widthCells + x] && (x == widthCells - 1 || !grid[nz * widthCells + (x + 1)])
                        if (!nextExposed) break
                        run++
                    }
                    val xf = (x + 1).toFloat()
                    val z0 = z.toFloat()
                    val z1 = (z + run).toFloat()
                    appendQuad(fancyList, xf, 0f, z0, xf, 0f, z1, xf, 1f, z1, xf, 1f, z0, SHADE_EAST)
                    z += run
                }
            }

            val fancyArr = FloatArray(fancyList.size) { fancyList[it] }
            return CloudBlobMergedGeometry(flatRects = flatArr, fancyQuads = fancyArr)
        }

        private fun appendQuad(
            out: MutableList<Float>,
            ax: Float, ayFlag: Float, az: Float,
            bx: Float, byFlag: Float, bz: Float,
            cx: Float, cyFlag: Float, cz: Float,
            dx: Float, dyFlag: Float, dz: Float,
            shade: Float
        ) {
            out.add(ax); out.add(ayFlag); out.add(az)
            out.add(bx); out.add(byFlag); out.add(bz)
            out.add(cx); out.add(cyFlag); out.add(cz)
            out.add(dx); out.add(dyFlag); out.add(dz)
            out.add(shade)
        }
    }
}

/**
 * Contiguous shape extracted from the cloud map texture.
 */
data class CloudBlob(
    val id: Int,
    val minTexelX: Int,
    val minTexelZ: Int,
    val widthCells: Int,
    val depthCells: Int,
    val cellCount: Int,
    val shapeSignature: Long,
    val localCellsXZ: IntArray,
    val mergedGeometry: CloudBlobMergedGeometry = CloudBlobMergedGeometry.build(widthCells, depthCells, localCellsXZ)
)

/**
 * Group of [CloudBlob]s sharing the same shape signature so they draw in a single batch.
 */
data class CloudShapeBatch(
    val shapeSignature: Long,
    val blobs: List<CloudBlob>
)

/**
 * Per-frame telemetry for the cloud system (zero allocations).
 */
data class CloudFrameStats(
    val totalBlobsEvaluated: Int,
    val blobsSkippedByDistance: Int,
    val blobsFrustumCulled: Int,
    val blobsRendered: Int,
    val shapeBatchesSubmitted: Int,
    val cellsRendered: Int,
    val driftOffsetX: Double,
    val driftOffsetZ: Double,
    val tier: CloudRenderTier,
    val mergedQuadsRendered: Int = 0,
    val trianglesRendered: Int = 0,
    val unmergedEquivalentTriangles: Int = 0
)

/**
 * World-anchored cloud renderer with:
 * - 1 texel = 16×16 block cloud map texture (`512×512` default)
 * - Blob extraction + shape batching
 * - Per-tile distance fade + skip *before* frustum culling
 * - Blob frustum culling using extracted clip planes
 * - World-time drift along moddable direction vector + seamless wrap around player
 * - Flat (2D quad grid) and Fancy (3D prism grid) tiers
 * - Zero heap allocations inside [render]
 */
class CloudSystem(
    private val backend: GraphicsBackend,
    val cloudMap: CloudMapTexture = CloudMapTexture(size = DEFAULT_RUNTIME_MAP_SIZE, cellSizeBlocks = CloudMapTexture.CELL_SIZE_BLOCKS),
    initialConfig: CloudConfig = CloudConfig(mapSizeTexels = cloudMap.size, cellSizeBlocks = cloudMap.cellSizeBlocks)
) {
    @Volatile
    var config: CloudConfig = initialConfig.copy(mapSizeTexels = cloudMap.size, cellSizeBlocks = cloudMap.cellSizeBlocks)
        private set

    private var shader: Shader? = null
    private var vao: Int = 0
    private var vbo: Int = 0
    private var mapTextureId: Int = 0
    private var vertexCapacityFloats: Int = MAX_FLOATS_PER_FRAME
    private var vertexScratch: FloatArray = FloatArray(vertexCapacityFloats)
    private var vertexDirectBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(vertexCapacityFloats * 4).order(ByteOrder.nativeOrder())
    private val vertexFloatBuffer = vertexDirectBuffer.asFloatBuffer()

    // Pre-allocated frustum plane storage (6 planes × 4 floats = nx, ny, nz, d)
    private val frustumPlanes = FloatArray(24)
    private val relativeMvpScratch = FloatArray(16)

    @Volatile
    var isShaderReady: Boolean = false
        private set

    @Volatile
    var totalRenderCalls: Long = 0L
        private set

    @Volatile
    var lastFrameStats: CloudFrameStats = CloudFrameStats(0, 0, 0, 0, 0, 0, 0.0, 0.0, config.tier)
        private set

    fun updateConfig(newConfig: CloudConfig) {
        val normalized = newConfig.copy(mapSizeTexels = cloudMap.size, cellSizeBlocks = cloudMap.cellSizeBlocks)
        val regenNeeded =
            normalized.weatherVariant != config.weatherVariant ||
                normalized.cloudyNoiseEnabled != config.cloudyNoiseEnabled
        config = normalized
        if (regenNeeded) {
            cloudMap.generate(normalized.weatherVariant, normalized.cloudyNoiseEnabled)
            if (mapTextureId != 0) {
                uploadCloudMapTexture()
            }
        }
    }

    /** Mod API entry point: override cloud drift direction and speed. */
    fun setDirection(dirX: Float, dirZ: Float, speedBlocksPerSec: Float = config.driftSpeedBlocksPerSec) {
        val safeSpeed = if (speedBlocksPerSec.isFinite()) speedBlocksPerSec.coerceIn(0f, 64f) else config.driftSpeedBlocksPerSec
        val safeX = if (dirX.isFinite()) dirX else config.driftDirX
        val safeZ = if (dirZ.isFinite()) dirZ else config.driftDirZ
        config = config.copy(driftDirX = safeX, driftDirZ = safeZ, driftSpeedBlocksPerSec = safeSpeed)
    }

    fun initGl() {
        release()
        val compiled = Shader(CLOUD_VERTEX_SHADER, CLOUD_FRAGMENT_SHADER, backend)
        if (compiled.compile()) {
            shader = compiled
            isShaderReady = true
        } else {
            compiled.release()
        }
        vao = backend.createVertexArray()
        vbo = backend.createBuffer()
        if (vao != 0 && vbo != 0) {
            backend.bindVertexArray(vao)
            backend.bindBuffer(GlConstants.GL_ARRAY_BUFFER, vbo)
            backend.allocateBuffer(GlConstants.GL_ARRAY_BUFFER, vertexCapacityFloats * 4, GlConstants.GL_DYNAMIC_DRAW)
            val strideBytes = FLOATS_PER_VERTEX * 4
            // pos (vec3), shade (float), alpha (float)
            backend.enableVertexAttribArray(0)
            backend.vertexAttribPointer(0, 3, GlConstants.GL_FLOAT, false, strideBytes, 0)
            backend.enableVertexAttribArray(1)
            backend.vertexAttribPointer(1, 1, GlConstants.GL_FLOAT, false, strideBytes, 12)
            backend.enableVertexAttribArray(2)
            backend.vertexAttribPointer(2, 1, GlConstants.GL_FLOAT, false, strideBytes, 16)
            backend.bindVertexArray(0)
        }
        mapTextureId = backend.createTexture()
        if (mapTextureId != 0) {
            uploadCloudMapTexture()
        }
    }

    private fun uploadCloudMapTexture() {
        backend.bindTexture(GlConstants.GL_TEXTURE_2D, mapTextureId)
        backend.setTextureParameteri(GlConstants.GL_TEXTURE_2D, GlConstants.GL_TEXTURE_MIN_FILTER, GlConstants.GL_NEAREST)
        backend.setTextureParameteri(GlConstants.GL_TEXTURE_2D, GlConstants.GL_TEXTURE_MAG_FILTER, GlConstants.GL_NEAREST)
        backend.setTextureParameteri(GlConstants.GL_TEXTURE_2D, GlConstants.GL_TEXTURE_WRAP_S, GlConstants.GL_REPEAT)
        backend.setTextureParameteri(GlConstants.GL_TEXTURE_2D, GlConstants.GL_TEXTURE_WRAP_T, GlConstants.GL_REPEAT)
        // Cloud geometry is synthesized directly from cloudMap.shapeBatches on CPU; allocate GPU texture storage only.
        backend.uploadTexture2D(
            GlConstants.GL_TEXTURE_2D,
            0,
            GlConstants.GL_RGBA,
            cloudMap.size,
            cloudMap.size,
            0,
            GlConstants.GL_RGBA,
            GlConstants.GL_UNSIGNED_BYTE,
            null
        )
        backend.bindTexture(GlConstants.GL_TEXTURE_2D, 0)
    }

    /**
     * Computes world-space wrapped cloud anchor for a given texel origin and world time.
     * Clouds drift strictly by [worldTimeSeconds] along [CloudConfig.normalizedDriftDir] and wrap
     * around the player's `(cameraX, cameraZ)` modulo [CloudConfig.worldSpanBlocks].
     */
    fun computeWrappedOffset(
        worldTimeSeconds: Double,
        cameraX: Double,
        cameraZ: Double
    ): Pair<Double, Double> {
        val cfg = config
        val (nx, nz) = cfg.normalizedDriftDir()
        val driftX = worldTimeSeconds * cfg.driftSpeedBlocksPerSec * nx
        val driftZ = worldTimeSeconds * cfg.driftSpeedBlocksPerSec * nz
        val span = cfg.worldSpanBlocks.toDouble().coerceAtLeast(16.0)
        val wx = wrapCentered(driftX - cameraX, span)
        val wz = wrapCentered(driftZ - cameraZ, span)
        return wx to wz
    }

    private fun wrapCentered(value: Double, span: Double): Double {
        val half = span * 0.5
        var r = ((value + half) % span)
        if (r < 0.0) r += span
        return r - half
    }

    /**
     * Renders visible world-anchored cloud shape batches using the camera's **view-projection**
     * matrix (camera-relative eye at origin). Clouds are anchored in world space, NOT camera-locked.
     */
    fun render(
        viewProjMatrix: FloatArray,
        cameraX: Double,
        cameraY: Double,
        cameraZ: Double,
        worldTimeSeconds: Double,
        skyZenithR: Float = 0.96f,
        skyZenithG: Float = 0.97f,
        skyZenithB: Float = 1.0f,
        horizonR: Float = 0.72f,
        horizonG: Float = 0.80f,
        horizonB: Float = 0.95f
    ): CloudFrameStats {
        val cfg = config
        if (cfg.tier == CloudRenderTier.OFF) {
            val offStats = CloudFrameStats(0, 0, 0, 0, 0, 0, 0.0, 0.0, CloudRenderTier.OFF)
            lastFrameStats = offStats
            return offStats
        }

        extractFrustumPlanes(viewProjMatrix, frustumPlanes)

        val (nx, nz) = cfg.normalizedDriftDir()
        val driftX = worldTimeSeconds * cfg.driftSpeedBlocksPerSec * nx
        val driftZ = worldTimeSeconds * cfg.driftSpeedBlocksPerSec * nz
        val span = cfg.worldSpanBlocks.toDouble().coerceAtLeast(16.0)
        val halfSpan = span * 0.5
        val cell = cfg.cellSizeBlocks.toFloat()
        val maxDist = cfg.cloudDistanceBlocks
        val maxDistSq = maxDist * maxDist
        val fadeStart = cfg.fadeStartBlocks
        val fadeRange = max(1f, maxDist - fadeStart)
        val relBottomY = (cfg.cloudAltitudeY - cameraY).toFloat()
        val relTopY = if (cfg.tier == CloudRenderTier.FANCY) relBottomY + cfg.cloudThicknessBlocks else relBottomY
        val isFancy = cfg.tier == CloudRenderTier.FANCY

        var totalBlobs = 0
        var skippedDist = 0
        var frustumCulled = 0
        var renderedBlobs = 0
        var batchesSubmitted = 0
        var cellsRendered = 0
        var mergedQuadsRendered = 0
        var trianglesRendered = 0
        var unmergedEquivalentTriangles = 0
        var floatWritePos = 0
        val floatsPerQuad = 6 * FLOATS_PER_VERTEX
        val thickness = relTopY - relBottomY

        val batches = cloudMap.shapeBatches
        for (bi in 0 until batches.size) {
            val batch = batches[bi]
            var batchHadVisible = false
            val blobs = batch.blobs
            for (i in 0 until blobs.size) {
                totalBlobs++
                val blob = blobs[i]
                val baseWorldX = blob.minTexelX * cell.toDouble() + driftX
                val baseWorldZ = blob.minTexelZ * cell.toDouble() + driftZ
                val relMinX = wrapCentered(baseWorldX - cameraX, span).toFloat()
                val relMinZ = wrapCentered(baseWorldZ - cameraZ, span).toFloat()
                val relMaxX = relMinX + blob.widthCells * cell
                val relMaxZ = relMinZ + blob.depthCells * cell

                // Nearest XZ distance to player (0, 0) in camera-relative space — distance skip BEFORE frustum cull!
                val clampedX = if (0f < relMinX) relMinX else if (0f > relMaxX) relMaxX else 0f
                val clampedZ = if (0f < relMinZ) relMinZ else if (0f > relMaxZ) relMaxZ else 0f
                val distSq = clampedX * clampedX + clampedZ * clampedZ
                if (distSq > maxDistSq || abs(relMinX) > halfSpan || abs(relMinZ) > halfSpan) {
                    skippedDist++
                    continue
                }

                // Blob-level frustum culling against 6 extracted clip planes
                if (!aabbIntersectsFrustum(relMinX, relBottomY, relMinZ, relMaxX, relTopY, relMaxZ, frustumPlanes)) {
                    frustumCulled++
                    continue
                }

                val dist = sqrt(distSq)
                val alpha = if (dist <= fadeStart) 0.88f else ((1f - (dist - fadeStart) / fadeRange) * 0.88f).coerceIn(0f, 0.88f)
                if (alpha <= 0.01f) {
                    skippedDist++
                    continue
                }

                val merged = blob.mergedGeometry
                if (isFancy) {
                    val quads = merged.fancyQuads
                    val neededFloats = merged.fancyQuadCount * floatsPerQuad
                    if (floatWritePos + neededFloats > vertexCapacityFloats) continue
                    var q = 0
                    while (q + 12 < quads.size) {
                        val ax = relMinX + quads[q] * cell
                        val ay = relBottomY + quads[q + 1] * thickness
                        val az = relMinZ + quads[q + 2] * cell
                        val bx = relMinX + quads[q + 3] * cell
                        val by = relBottomY + quads[q + 4] * thickness
                        val bz = relMinZ + quads[q + 5] * cell
                        val cx = relMinX + quads[q + 6] * cell
                        val cy = relBottomY + quads[q + 7] * thickness
                        val cz = relMinZ + quads[q + 8] * cell
                        val dx = relMinX + quads[q + 9] * cell
                        val dy = relBottomY + quads[q + 10] * thickness
                        val dz = relMinZ + quads[q + 11] * cell
                        val shade = quads[q + 12]
                        floatWritePos = putQuad(vertexScratch, floatWritePos, ax, ay, az, bx, by, bz, cx, cy, cz, dx, dy, dz, shade, alpha)
                        mergedQuadsRendered++
                        trianglesRendered += 2
                        q += 13
                    }
                    unmergedEquivalentTriangles += blob.cellCount * 12
                } else {
                    val rects = merged.flatRects
                    val neededFloats = merged.flatQuadCount * floatsPerQuad
                    if (floatWritePos + neededFloats > vertexCapacityFloats) continue
                    var q = 0
                    while (q + 3 < rects.size) {
                        val x0 = relMinX + rects[q] * cell
                        val z0 = relMinZ + rects[q + 1] * cell
                        val x1 = relMinX + rects[q + 2] * cell
                        val z1 = relMinZ + rects[q + 3] * cell
                        floatWritePos = emitFlatQuad(vertexScratch, floatWritePos, x0, relBottomY, z0, x1, z1, alpha)
                        mergedQuadsRendered++
                        trianglesRendered += 2
                        q += 4
                    }
                    unmergedEquivalentTriangles += blob.cellCount * 2
                }
                cellsRendered += blob.cellCount
                renderedBlobs++
                batchHadVisible = true
            }
            if (batchHadVisible) {
                batchesSubmitted++
            }
        }

        val activeShader = shader
        val vertexCount = floatWritePos / FLOATS_PER_VERTEX
        if (activeShader != null && activeShader.programId != 0 && vao != 0 && vbo != 0 && vertexCount > 0) {
            System.arraycopy(viewProjMatrix, 0, relativeMvpScratch, 0, 16)
            backend.setDepthTest(true)
            backend.setDepthMask(false)
            backend.setBlending(true)
            backend.setCullFace(false)
            activeShader.bind()
            activeShader.setUniformMatrix4fv("uMVPMatrix", relativeMvpScratch)
            activeShader.setUniform3f("uCloudColor", skyZenithR, skyZenithG, skyZenithB)
            activeShader.setUniform3f("uHorizonColor", horizonR, horizonG, horizonB)
            activeShader.setUniform1f("uFadeStart", fadeStart)
            activeShader.setUniform1f("uFadeEnd", maxDist)

            val floatBuf = vertexFloatBuffer
            floatBuf.clear()
            floatBuf.put(vertexScratch, 0, floatWritePos)
            floatBuf.flip()

            backend.bindVertexArray(vao)
            backend.bindBuffer(GlConstants.GL_ARRAY_BUFFER, vbo)
            backend.uploadBufferSubData(GlConstants.GL_ARRAY_BUFFER, 0, floatBuf)
            backend.drawArrays(GlConstants.GL_TRIANGLES, 0, vertexCount)
            backend.bindVertexArray(0)
            activeShader.unbind()
            backend.setCullFace(true)
            backend.setBlending(false)
            backend.setDepthMask(true)
            totalRenderCalls++
        }

        val stats = CloudFrameStats(
            totalBlobsEvaluated = totalBlobs,
            blobsSkippedByDistance = skippedDist,
            blobsFrustumCulled = frustumCulled,
            blobsRendered = renderedBlobs,
            shapeBatchesSubmitted = batchesSubmitted,
            cellsRendered = cellsRendered,
            driftOffsetX = driftX,
            driftOffsetZ = driftZ,
            tier = cfg.tier,
            mergedQuadsRendered = mergedQuadsRendered,
            trianglesRendered = trianglesRendered,
            unmergedEquivalentTriangles = unmergedEquivalentTriangles
        )
        lastFrameStats = stats
        return stats
    }

    fun invalidate() {
        shader?.invalidate()
        vao = 0
        vbo = 0
        mapTextureId = 0
        isShaderReady = false
    }

    fun release() {
        shader?.release()
        shader = null
        isShaderReady = false
        if (vbo != 0) {
            backend.deleteBuffer(vbo)
            vbo = 0
        }
        if (vao != 0) {
            backend.deleteVertexArray(vao)
            vao = 0
        }
        if (mapTextureId != 0) {
            backend.deleteTexture(mapTextureId)
            mapTextureId = 0
        }
    }

    private fun emitFlatQuad(
        out: FloatArray,
        offset: Int,
        x0: Float,
        y: Float,
        z0: Float,
        x1: Float,
        z1: Float,
        alpha: Float
    ): Int {
        var o = offset
        o = putV(out, o, x0, y, z0, 1.0f, alpha)
        o = putV(out, o, x1, y, z0, 1.0f, alpha)
        o = putV(out, o, x1, y, z1, 1.0f, alpha)
        o = putV(out, o, x0, y, z0, 1.0f, alpha)
        o = putV(out, o, x1, y, z1, 1.0f, alpha)
        o = putV(out, o, x0, y, z1, 1.0f, alpha)
        return o
    }

    private fun emitFancyPrism(
        out: FloatArray,
        offset: Int,
        x0: Float,
        y0: Float,
        z0: Float,
        x1: Float,
        y1: Float,
        z1: Float,
        alpha: Float
    ): Int {
        var o = offset
        // Top (+Y)
        o = putQuad(out, o, x0, y1, z0, x1, y1, z0, x1, y1, z1, x0, y1, z1, 1.0f, alpha)
        // Bottom (-Y)
        o = putQuad(out, o, x0, y0, z1, x1, y0, z1, x1, y0, z0, x0, y0, z0, 0.72f, alpha)
        // North (-Z)
        o = putQuad(out, o, x0, y0, z0, x1, y0, z0, x1, y1, z0, x0, y1, z0, 0.86f, alpha)
        // South (+Z)
        o = putQuad(out, o, x1, y0, z1, x0, y0, z1, x0, y1, z1, x1, y1, z1, 0.86f, alpha)
        // West (-X)
        o = putQuad(out, o, x0, y0, z1, x0, y0, z0, x0, y1, z0, x0, y1, z1, 0.80f, alpha)
        // East (+X)
        o = putQuad(out, o, x1, y0, z0, x1, y0, z1, x1, y1, z1, x1, y1, z0, 0.90f, alpha)
        return o
    }

    private fun putQuad(
        out: FloatArray,
        offset: Int,
        ax: Float, ay: Float, az: Float,
        bx: Float, by: Float, bz: Float,
        cx: Float, cy: Float, cz: Float,
        dx: Float, dy: Float, dz: Float,
        shade: Float,
        alpha: Float
    ): Int {
        var o = offset
        o = putV(out, o, ax, ay, az, shade, alpha)
        o = putV(out, o, bx, by, bz, shade, alpha)
        o = putV(out, o, cx, cy, cz, shade, alpha)
        o = putV(out, o, ax, ay, az, shade, alpha)
        o = putV(out, o, cx, cy, cz, shade, alpha)
        o = putV(out, o, dx, dy, dz, shade, alpha)
        return o
    }

    private fun putV(out: FloatArray, offset: Int, x: Float, y: Float, z: Float, shade: Float, alpha: Float): Int {
        out[offset] = x
        out[offset + 1] = y
        out[offset + 2] = z
        out[offset + 3] = shade
        out[offset + 4] = alpha
        return offset + 5
    }

    private fun extractFrustumPlanes(m: FloatArray, out: FloatArray) {
        // Left, Right, Bottom, Top, Near, Far (column-major MVP)
        setPlane(out, 0, m[3] + m[0], m[7] + m[4], m[11] + m[8], m[15] + m[12])
        setPlane(out, 4, m[3] - m[0], m[7] - m[4], m[11] - m[8], m[15] - m[12])
        setPlane(out, 8, m[3] + m[1], m[7] + m[5], m[11] + m[9], m[15] + m[13])
        setPlane(out, 12, m[3] - m[1], m[7] - m[5], m[11] - m[9], m[15] - m[13])
        setPlane(out, 16, m[3] + m[2], m[7] + m[6], m[11] + m[10], m[15] + m[14])
        setPlane(out, 20, m[3] - m[2], m[7] - m[6], m[11] - m[10], m[15] - m[14])
    }

    private fun setPlane(out: FloatArray, o: Int, nx: Float, ny: Float, nz: Float, d: Float) {
        val invLen = 1f / sqrt(nx * nx + ny * ny + nz * nz).coerceAtLeast(1e-6f)
        out[o] = nx * invLen
        out[o + 1] = ny * invLen
        out[o + 2] = nz * invLen
        out[o + 3] = d * invLen
    }

    private fun aabbIntersectsFrustum(
        minX: Float, minY: Float, minZ: Float,
        maxX: Float, maxY: Float, maxZ: Float,
        planes: FloatArray
    ): Boolean {
        var o = 0
        while (o < 24) {
            val nx = planes[o]
            val ny = planes[o + 1]
            val nz = planes[o + 2]
            val d = planes[o + 3]
            val px = if (nx >= 0f) maxX else minX
            val py = if (ny >= 0f) maxY else minY
            val pz = if (nz >= 0f) maxZ else minZ
            if (nx * px + ny * py + nz * pz + d < 0f) {
                return false
            }
            o += 4
        }
        return true
    }

    companion object {
        const val DEFAULT_RUNTIME_MAP_SIZE: Int = 64
        const val FLOATS_PER_VERTEX: Int = 5
        const val FLAT_FLOATS_PER_CELL: Int = 6 * FLOATS_PER_VERTEX
        const val FANCY_FLOATS_PER_CELL: Int = 36 * FLOATS_PER_VERTEX
        const val MAX_CELLS_PER_FRAME: Int = 2048
        const val MAX_FLOATS_PER_FRAME: Int = MAX_CELLS_PER_FRAME * FANCY_FLOATS_PER_CELL

        val CLOUD_VERTEX_SHADER: String = """
            #version 300 es
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in float aShade;
            layout(location = 2) in float aAlpha;

            uniform mat4 uMVPMatrix;

            out float vShade;
            out float vAlpha;
            out float vDistXZ;

            void main() {
                vShade = aShade;
                vAlpha = aAlpha;
                vDistXZ = length(aPos.xz);
                gl_Position = uMVPMatrix * vec4(aPos, 1.0);
            }
        """.trimIndent()

        val CLOUD_FRAGMENT_SHADER: String = """
            #version 300 es
            precision mediump float;
            in float vShade;
            in float vAlpha;
            in float vDistXZ;

            uniform vec3 uCloudColor;
            uniform vec3 uHorizonColor;
            uniform float uFadeStart;
            uniform float uFadeEnd;

            out vec4 fragColor;

            void main() {
                float fog = clamp((vDistXZ - uFadeStart) / max(1.0, uFadeEnd - uFadeStart), 0.0, 1.0);
                vec3 lit = mix(uCloudColor * vShade, uHorizonColor, fog);
                float alpha = vAlpha * (1.0 - fog);
                if (alpha <= 0.01) discard;
                fragColor = vec4(lit, alpha);
            }
        """.trimIndent()
    }
}
