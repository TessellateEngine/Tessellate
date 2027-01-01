package com.nitrous.tessellate.headless

import com.nitrous.tessellate.world.BlockType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeadlessEngineTest {

    @Test
    fun `headless engine runs simulation ticks and answers chunk block and entity probes without GL`() {
        val engine = HeadlessEngine(chunksX = 2, chunksY = 1, chunksZ = 2)
        try {
            // Chunk existence probes
            assertTrue("Origin chunk (0,0,0) must exist", engine.hasChunk(0, 0, 0))
            assertFalse("Out-of-bounds chunk (99,0,99) must not exist", engine.hasChunk(99, 0, 99))

            // Block state probes (transition AIR -> STONE at y=10)
            assertEquals(BlockType.AIR, engine.getBlock(8, 10, 8))
            assertTrue(engine.setBlock(8, 10, 8, BlockType.STONE))
            assertEquals(BlockType.STONE, engine.getBlock(8, 10, 8))
            assertEquals(BlockType.AIR, engine.getBlock(8, 11, 8))

            // Entity simulation + probe
            engine.spawnItemDrop(8.5, 6.0, 8.5)
            engine.spawnItemDrop(8.7, 6.0, 8.5)
            assertTrue("Entity must be found near spawn", engine.hasEntityAt(8.5, 6.0, 8.5, radius = 2.0))
            assertFalse("No entity expected far away", engine.hasEntityAt(30.0, 6.0, 30.0, radius = 1.0))

            engine.stepTicks(count = 5, deltaTime = 0.05f)
            assertEquals(5L, engine.totalTicks)

            val snapshot = engine.probeSnapshot(
                cx = 0, cy = 0, cz = 0,
                bx = 8, by = 10, bz = 8,
                ex = 8.5, ey = 6.0, ez = 8.5,
                entityRadius = 3.0
            )
            assertTrue(snapshot.lastProbeChunkExists)
            assertEquals(BlockType.STONE, snapshot.lastProbeBlockType)
            assertTrue(snapshot.entityCount >= 1)

            // False-render CPU mesh probe (zero GL surface)
            val meshFloats = engine.verifyCpuMeshProbe(0, 0, 0)
            assertTrue("Expected CPU mesh vertices for placed stone block", meshFloats > 0)
        } finally {
            engine.shutdown()
        }
    }

    @Test
    fun `headless engine pool respects configured capacity up to 200`() {
        val engine = HeadlessEngine(chunksX = 1, chunksY = 1, chunksZ = 1, poolCapacity = 50)
        try {
            engine.bufferPool.reconfigureLimits(newCapacity = 140, newBufferBytes = 16_384)
            engine.bufferPool.setEnabled(true)
            assertEquals(140, engine.bufferPool.configuredCapacity)
            assertEquals(140, engine.bufferPool.availableCount)
            val borrowed = (0 until 120).mapNotNull { engine.bufferPool.borrowBuffer(256) }
            assertEquals("Pool must grow beyond 50 up to configuredCapacity (140)", 120, borrowed.size)
            borrowed.forEach { engine.bufferPool.releaseBuffer(it) }
            assertEquals(140, engine.bufferPool.availableCount)
        } finally {
            engine.shutdown()
        }
    }

    @Test
    fun `jvm gc count provider reads management beans and populates benchmark report`() {
        val engine = HeadlessEngine(chunksX = 1, chunksY = 1, chunksZ = 1)
        try {
            val count = JvmGcCountProvider.readGcCount()
            assertTrue("JVM JvmGcCountProvider should return non-negative GC count, got $count", count >= 0L)
            assertFalse("JVM GC status must not be unavailable", JvmGcCountProvider.readGcStatus() == "unavailable")

            val table = com.nitrous.tessellate.optimization.SoaBenchmarkTable(capacity = 8)
            val row = com.nitrous.tessellate.optimization.SoaBenchmarkRunner.measurePath(
                table = table,
                pathId = "headless.tick",
                category = "Simulation",
                iterations = 4,
                warmupIterations = 1
            ) {
                engine.stepTicks(1, 0.05f)
            }
            assertTrue("Recorded GC delta on JVM must be >= 0 (was ${table.gcCounts[row]})", table.gcCounts[row] >= 0)
            val report = table.formatReport()
            assertFalse("JVM benchmark report must have numeric gc= count", report.contains("gc=unavailable"))
        } finally {
            engine.shutdown()
        }
    }
}
