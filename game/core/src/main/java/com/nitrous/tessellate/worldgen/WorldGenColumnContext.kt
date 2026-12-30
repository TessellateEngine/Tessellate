package com.nitrous.tessellate.worldgen

import com.nitrous.tessellate.world.Chunk

/**
 * Per-column `(chunkX, chunkZ)` terrain heightmap context computed ONCE and shared across all
 * vertical chunks (`Y = 0, 16, 32, ...`) in that column during procedural generation.
 */
class WorldGenColumnContext(
    val seed: Long,
    val chunkX: Long,
    val chunkZ: Long
) {
    val heightmap: IntArray = IntArray(Chunk.SIZE * Chunk.SIZE)
    var surfaceComputeCount: Int = 0
        private set

    init {
        val baseX = chunkX * Chunk.SIZE
        val baseZ = chunkZ * Chunk.SIZE
        for (lz in 0 until Chunk.SIZE) {
            val wz = baseZ + lz
            val rowOffset = lz shl 4
            for (lx in 0 until Chunk.SIZE) {
                val wx = baseX + lx
                heightmap[rowOffset or lx] = SurfacePass.computeSurfaceY(seed, wx, wz)
                surfaceComputeCount++
            }
        }
    }

    @Suppress("NOTHING_TO_INLINE")
    inline fun getSurfaceY(lx: Int, lz: Int): Int {
        return heightmap[(lz shl 4) or lx]
    }

    fun matchesColumn(cx: Long, cz: Long): Boolean {
        return chunkX == cx && chunkZ == cz
    }
}
