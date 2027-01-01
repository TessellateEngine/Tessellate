package com.nitrous.tessellate.headless

import com.nitrous.tessellate.entity.Entity
import com.nitrous.tessellate.entity.ItemDropEntity
import com.nitrous.tessellate.math.Vec3
import com.nitrous.tessellate.world.BlockType
import com.nitrous.tessellate.world.Chunk
import com.nitrous.tessellate.world.NativeBufferPool
import com.nitrous.tessellate.world.ParallelChunkMesher
import com.nitrous.tessellate.world.World

/**
 * Snapshot returned by the headless false-render / world-probe path (TDD-035.9 §5).
 * No GPU surface, OpenGL context, or Android runtime is required.
 */
data class HeadlessProbeSnapshot(
    val totalTicks: Long,
    val chunkCount: Int,
    val entityCount: Int,
    val mergedDropCount: Int,
    val lastProbeChunkExists: Boolean,
    val lastProbeBlockType: BlockType,
    val lastProbeEntityFound: Boolean
)

/**
 * Pure-JVM headless simulation runner piggybacking `:core` logic without graphics.
 * Supports deterministic tick stepping and direct world queries:
 * - Does a chunk exist? ([hasChunk])
 * - What block is there? ([getBlock])
 * - Is an entity there? ([getEntitiesInRadius], [hasEntityAt])
 */
class HeadlessEngine(
    chunksX: Int = 2,
    chunksY: Int = 1,
    chunksZ: Int = 2,
    poolCapacity: Int = NativeBufferPool.DEFAULT_POOL_CAPACITY
) {
    val world: World = World(chunksX = chunksX, chunksY = chunksY, chunksZ = chunksZ)
    val bufferPool: NativeBufferPool = NativeBufferPool(capacity = poolCapacity, defaultBufferBytes = 4096)

    @Volatile
    var totalTicks: Long = 0L
        private set

    @Volatile
    var totalMergedDrops: Int = 0
        private set

    private val entityScratch = ArrayList<Entity>(32)

    @Volatile
    private var isShutdown: Boolean = false

    init {
        com.nitrous.tessellate.optimization.SoaBenchmarkRunner.defaultGcCountProvider = JvmGcCountProvider
    }

    fun stepTicks(count: Int, deltaTime: Float = 0.05f): Long {
        check(!isShutdown) { "HeadlessEngine is already shut down" }
        val safeCount = count.coerceAtLeast(0)
        for (i in 0 until safeCount) {
            world.tickEntities(deltaTime)
            val mergeResult = world.mergeNearbyItemDrops()
            totalMergedDrops += mergeResult.mergedCount
            totalTicks++
        }
        return totalTicks
    }

    /** World probe: does the chunk at `(cx, cy, cz)` exist and stay loaded? */
    fun hasChunk(cx: Int, cy: Int, cz: Int): Boolean = world.getChunk(cx, cy, cz) != null

    /** World probe: returns the loaded [Chunk] or `null` if missing. */
    fun getChunk(cx: Int, cy: Int, cz: Int): Chunk? = world.getChunk(cx, cy, cz)

    /** World probe: returns the [BlockType] at world block coordinates `(x, y, z)`. */
    fun getBlock(x: Int, y: Int, z: Int): BlockType = world.getBlock(x, y, z)

    /** Sets a block in the headless simulation world. */
    fun setBlock(x: Int, y: Int, z: Int, type: BlockType): Boolean = world.setBlock(x, y, z, type)

    /** Spawns an entity inside the headless simulation world. */
    fun spawnEntity(entity: Entity) {
        world.spawnEntity(entity)
    }

    /** Convenience helper to spawn an [ItemDropEntity] at `(x, y, z)`. */
    fun spawnItemDrop(x: Double, y: Double, z: Double): ItemDropEntity {
        val drop = ItemDropEntity(Vec3(x, y, z))
        world.spawnEntity(drop)
        return drop
    }

    /** World probe: returns all live entities within [radius] blocks of `(x, y, z)`. */
    fun getEntitiesInRadius(x: Double, y: Double, z: Double, radius: Double): List<Entity> {
        synchronized(entityScratch) {
            world.getEntitiesInRadius(x, y, z, radius, entityScratch)
            return entityScratch.toList()
        }
    }

    /** World probe: returns `true` when at least one active entity lies within [radius] of `(x, y, z)`. */
    fun hasEntityAt(x: Double, y: Double, z: Double, radius: Double = 1.5): Boolean {
        synchronized(entityScratch) {
            world.getEntitiesInRadius(x, y, z, radius, entityScratch)
            return entityScratch.isNotEmpty()
        }
    }

    /** Total live entity count currently tracked by the simulation world. */
    fun getEntityCount(): Int = world.activeEntityCount

    /**
     * Executes a single bounded CPU mesh check via [ParallelChunkMesher] (no GL upload)
     * to verify the false-render path stays healthy without any display surface.
     */
    fun verifyCpuMeshProbe(cx: Int = 0, cy: Int = 0, cz: Int = 0, timeoutMs: Long = 2000L): Int {
        val chunk = world.getChunk(cx, cy, cz) ?: return 0
        val mesher = ParallelChunkMesher()
        return try {
            mesher.submitDirtyChunk(chunk, world, { 0 }, forceRebuild = true)
            var out = mesher.pollCompletedMesh()
            val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(50L, 5000L)
            while (out == null && System.currentTimeMillis() < deadline) {
                Thread.sleep(5L)
                out = mesher.pollCompletedMesh()
            }
            out?.opaqueVertexFloatLength ?: 0
        } finally {
            mesher.shutdown()
        }
    }

    fun probeSnapshot(
        cx: Int = 0,
        cy: Int = 0,
        cz: Int = 0,
        bx: Int = 8,
        by: Int = 4,
        bz: Int = 8,
        ex: Double = 8.5,
        ey: Double = 6.0,
        ez: Double = 8.5,
        entityRadius: Double = 2.0
    ): HeadlessProbeSnapshot {
        return HeadlessProbeSnapshot(
            totalTicks = totalTicks,
            chunkCount = world.getLoadedChunkCount(),
            entityCount = getEntityCount(),
            mergedDropCount = totalMergedDrops,
            lastProbeChunkExists = hasChunk(cx, cy, cz),
            lastProbeBlockType = getBlock(bx, by, bz),
            lastProbeEntityFound = hasEntityAt(ex, ey, ez, entityRadius)
        )
    }

    fun shutdown() {
        if (isShutdown) return
        isShutdown = true
        bufferPool.release()
        world.destroy()
    }
}
