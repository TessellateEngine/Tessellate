package com.nitrous.tessellate.headless

import com.nitrous.tessellate.world.BlockType

fun main() {
    val engine = HeadlessEngine(chunksX = 2, chunksY = 1, chunksZ = 2)
    try {
        engine.setBlock(8, 4, 8, BlockType.STONE)
        engine.spawnItemDrop(8.5, 6.0, 8.5)
        engine.spawnItemDrop(8.7, 6.0, 8.5)
        engine.stepTicks(count = 4, deltaTime = 0.05f)
        val probe = engine.probeSnapshot(
            cx = 0, cy = 0, cz = 0,
            bx = 8, by = 4, bz = 8,
            ex = 8.5, ey = 6.0, ez = 8.5,
            entityRadius = 3.0
        )
        val meshFloats = engine.verifyCpuMeshProbe(0, 0, 0)
        println(
            "Tessellate Headless JVM ready " +
                "(ticks=${probe.totalTicks}, chunks=${probe.chunkCount}, entities=${probe.entityCount}, " +
                "merged=${probe.mergedDropCount}, chunkExists=${probe.lastProbeChunkExists}, " +
                "block=${probe.lastProbeBlockType}, entityFound=${probe.lastProbeEntityFound}, " +
                "meshFloats=$meshFloats)."
        )
    } finally {
        engine.shutdown()
    }
}
