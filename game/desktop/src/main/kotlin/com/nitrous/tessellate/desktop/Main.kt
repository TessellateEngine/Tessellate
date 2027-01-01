package com.nitrous.tessellate.desktop

import com.nitrous.tessellate.audio.AudioBackend
import com.nitrous.tessellate.desktop.audio.OpenALAudioFramework
import com.nitrous.tessellate.desktop.graphics.DesktopGraphicsBackend
import com.nitrous.tessellate.entity.ItemDropEntity
import com.nitrous.tessellate.graphics.GraphicsBackend
import com.nitrous.tessellate.math.Vec3
import com.nitrous.tessellate.world.BlockType
import com.nitrous.tessellate.world.NativeBufferPool
import com.nitrous.tessellate.world.ParallelChunkMesher
import com.nitrous.tessellate.world.World

/**
 * Non-graphics Desktop JVM logic runner (TDD-035.9 §5).
 * Drives the shared `:core` simulation loop directly with zero OpenGL initialization
 * (desktop GL 4.5 graphics is scheduled for TDD-040).
 */
data class DesktopLogicReport(
    val ticksExecuted: Int,
    val chunkExists: Boolean,
    val probedBlock: BlockType,
    val mergedDropCount: Int,
    val yawRadians: Float?,
    val meshFloatCount: Int,
    val graphicsBackendReady: Boolean,
    val audioBackendReady: Boolean
)

fun runDesktopLogicPath(ticks: Int = 4, deltaTime: Float = 0.05f): DesktopLogicReport {
    com.nitrous.tessellate.optimization.SoaBenchmarkRunner.defaultGcCountProvider =
        com.nitrous.tessellate.desktop.benchmark.JvmGcCountProvider
    val testVec = Vec3(1.0, 2.0, 3.0)
    check(testVec.length() > 0.0)

    val graphicsBackend: GraphicsBackend = DesktopGraphicsBackend()
    val graphicsStubbed = try {
        graphicsBackend.initialize()
        false
    } catch (_: NotImplementedError) {
        true
    }

    val audioBackend: AudioBackend = OpenALAudioFramework()
    val audioStubbed = try {
        audioBackend.initialize()
        false
    } catch (_: NotImplementedError) {
        true
    }

    val world = World(chunksX = 1, chunksY = 1, chunksZ = 1)
    val mesher = ParallelChunkMesher()
    val pool = NativeBufferPool(capacity = 50, defaultBufferBytes = 4096)
    return try {
        world.setBlock(8, 4, 8, BlockType.STONE)
        val dropA = ItemDropEntity(Vec3(8.5, 6.0, 8.5))
        val dropB = ItemDropEntity(Vec3(8.8, 6.0, 8.5))
        world.spawnEntity(dropA)
        world.spawnEntity(dropB)

        var merged = 0
        for (i in 0 until ticks.coerceAtLeast(1)) {
            world.tickEntities(deltaTime)
            merged += world.mergeNearbyItemDrops().mergedCount
        }
        val renderState = dropA.createRenderState()

        pool.setEnabled(true)
        val pooled = pool.borrowBuffer(256)
        if (pooled != null) {
            pool.markUploaded(pooled, uploadedFrameIndex = 1L)
            pool.floodGcTick(currentFrameIndex = 2L)
        }

        val chunk = world.getChunk(0, 0, 0)
        var meshFloats = 0
        if (chunk != null) {
            mesher.submitDirtyChunk(chunk, world, { 0 }, forceRebuild = true)
            var meshOut = mesher.pollCompletedMesh()
            val deadline = System.currentTimeMillis() + 3000L
            while (meshOut == null && System.currentTimeMillis() < deadline) {
                Thread.sleep(5)
                meshOut = mesher.pollCompletedMesh()
            }
            meshFloats = meshOut?.opaqueVertexFloatLength ?: 0
        }

        DesktopLogicReport(
            ticksExecuted = ticks.coerceAtLeast(1),
            chunkExists = chunk != null,
            probedBlock = world.getBlock(8, 4, 8),
            mergedDropCount = merged,
            yawRadians = renderState?.yawRadians,
            meshFloatCount = meshFloats,
            graphicsBackendReady = !graphicsStubbed,
            audioBackendReady = !audioStubbed
        )
    } finally {
        mesher.shutdown()
        pool.release()
        world.destroy()
    }
}

fun main() {
    val report = runDesktopLogicPath()
    println(
        "Tessellate Desktop logic path ready (no GL; TDD-040 pending) " +
            "(ticks=${report.ticksExecuted}, chunkExists=${report.chunkExists}, " +
            "block=${report.probedBlock}, merged=${report.mergedDropCount}, " +
            "yawRad=${report.yawRadians}, meshFloats=${report.meshFloatCount})."
    )
}
