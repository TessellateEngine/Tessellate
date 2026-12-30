package com.nitrous.tessellate.save

import android.content.Context
import com.nitrous.tessellate.entity.Entity
import com.nitrous.tessellate.graphics.GraphicsBackend
import com.nitrous.tessellate.player.Player
import com.nitrous.tessellate.registry.AndroidRegistryBootstrap
import com.nitrous.tessellate.texture.TexturePipeline
import com.nitrous.tessellate.ui.WorldLoadStage
import com.nitrous.tessellate.world.Chunk
import com.nitrous.tessellate.world.ChunkMesh
import com.nitrous.tessellate.world.ChunkPos
import com.nitrous.tessellate.world.TypedValue
import com.nitrous.tessellate.world.World
import com.nitrous.tessellate.world.WorldSession
import com.nitrous.tessellate.worldgen.WorldGenColumnContext
import com.nitrous.tessellate.worldgen.WorldGenRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.coroutineContext
import kotlin.math.floor

class WorldLoadException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

sealed class WorldLoadTarget {
    abstract val displayName: String

    data class ExistingWorld(val saveData: WorldSaveData) : WorldLoadTarget() {
        override val displayName: String get() = saveData.worldName.ifBlank { saveData.folderName }
    }

    data class NewWorld(val session: WorldSession) : WorldLoadTarget() {
        override val displayName: String get() = session.name
    }
}

data class PreparedWorldMeshData(
    val chunk: Chunk,
    val mesh: ChunkMesh
)

data class PreparedWorldLoadResult(
    val generationId: Long,
    val world: World,
    val session: WorldSession,
    val saveManager: WorldSaveManager,
    val isNewWorld: Boolean,
    val createdFolderIfNew: Boolean,
    val worldDir: File,
    val initialSaveData: WorldSaveData?,
    val restoreSaveData: WorldSaveData?,
    val spawnX: Double,
    val spawnY: Double,
    val spawnZ: Double,
    val spawnYaw: Float,
    val spawnPitch: Float,
    val preparedMeshes: List<PreparedWorldMeshData>
)

private data class ReadChunkPayload(
    val pos: ChunkPos,
    val blocks: ByteArray?,
    val blockData: Map<Int, Map<String, TypedValue>>,
    val entities: List<Entity>,
    val columnContext: WorldGenColumnContext?
)

/**
 * Coordinates staged, cancellable off-thread world validation, chunk IO/decompression, and
 * CPU terrain + mesh geometry preparation. Never executes OpenGL calls on worker threads and
 * never mutates existing world files on disk during a failed load attempt.
 */
class AsyncWorldLoader(
    private val context: Context,
    private val graphicsBackend: GraphicsBackend,
    private val texturePipeline: TexturePipeline,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val cpuDispatcher: CoroutineDispatcher = Dispatchers.Default
) {
    @Volatile
    internal var testWorkerBoundaryHook: ((WorldLoadStage) -> Unit)? = null

    suspend fun prepareWorldLoad(
        generationId: Long,
        target: WorldLoadTarget,
        renderDistance: Int,
        onStageProgress: (stage: WorldLoadStage, completedUnits: Int, totalUnits: Int) -> Unit
    ): PreparedWorldLoadResult {
        var tempWorld: World? = null
        try {
            return when (target) {
                is WorldLoadTarget.ExistingWorld -> prepareExistingWorld(
                    generationId = generationId,
                    requestedSaveData = target.saveData,
                    renderDistance = renderDistance,
                    onStageProgress = onStageProgress,
                    onWorldAllocated = { tempWorld = it }
                )
                is WorldLoadTarget.NewWorld -> prepareNewWorld(
                    generationId = generationId,
                    session = target.session,
                    renderDistance = renderDistance,
                    onStageProgress = onStageProgress,
                    onWorldAllocated = { tempWorld = it }
                )
            }
        } catch (ce: CancellationException) {
            tempWorld?.destroy()
            throw ce
        } catch (t: Throwable) {
            tempWorld?.destroy()
            throw t
        }
    }

    private suspend fun prepareExistingWorld(
        generationId: Long,
        requestedSaveData: WorldSaveData,
        renderDistance: Int,
        onStageProgress: (WorldLoadStage, Int, Int) -> Unit,
        onWorldAllocated: (World) -> Unit
    ): PreparedWorldLoadResult {
        // Stage 1: Validate world directory & metadata on IO worker without modifying any disk files
        val (worldDir, saveManager, validatedData) = withContext(ioDispatcher) {
            coroutineContext.ensureActive()
            onStageProgress(WorldLoadStage.VALIDATING_METADATA, 0, 0)
            testWorkerBoundaryHook?.invoke(WorldLoadStage.VALIDATING_METADATA)
            coroutineContext.ensureActive()

            val folderName = requestedSaveData.folderName.ifBlank { requestedSaveData.worldName }
            if (folderName.isBlank()) {
                throw WorldLoadException("World folder name is missing.")
            }
            val dir = WorldSaveManager.resolveExistingWorldFolder(context, folderName)
            if (!dir.exists() || !dir.isDirectory) {
                throw WorldLoadException("World folder '${dir.name}' was not found.")
            }
            val manager = WorldSaveManager(dir, ioDispatcher = ioDispatcher)
            manager.assertNotPreTrfSave()
            val parsed = WorldSaveManager.parseLevelDataWithSource(manager.levelFile)
                ?: throw WorldLoadException("World metadata (level.json and backup) is missing or corrupted.")
            if (!WorldSaveManager.isValidWorldSaveData(parsed.data)) {
                throw WorldLoadException("World metadata contains invalid player or world coordinates.")
            }
            val normalized = parsed.data.copy(folderName = dir.name)
            Triple(dir, manager, normalized)
        }

        val session = validatedData.toWorldSession()
        val heightChunks = World.WORLD_CHUNK_LAYERS
        val minChunkY = World.WORLD_MIN_CHUNK_Y.toLong()
        val maxChunkY = World.WORLD_MAX_CHUNK_Y.toLong()
        val centerCx = floor(validatedData.playerX).toLong() shr 4
        val centerCz = floor(validatedData.playerZ).toLong() shr 4
        val totalChunks = 9 * heightChunks

        // Stage 2: Read saved chunk records & entity data non-destructively on IO worker
        val chunkPayloads = withContext(ioDispatcher) {
            coroutineContext.ensureActive()
            onStageProgress(WorldLoadStage.LOADING_CHUNKS, 0, totalChunks)
            testWorkerBoundaryHook?.invoke(WorldLoadStage.LOADING_CHUNKS)

            val list = ArrayList<ReadChunkPayload>(totalChunks)
            var index = 0
            for (cx in (centerCx - 1L)..(centerCx + 1L)) {
                for (cz in (centerCz - 1L)..(centerCz + 1L)) {
                    val colCtx = if (session.worldType == com.nitrous.tessellate.world.WorldType.DEFAULT) {
                        WorldGenColumnContext(session.seed, cx, cz)
                    } else {
                        null
                    }
                    for (cy in maxChunkY downTo minChunkY) {
                        coroutineContext.ensureActive()
                        val pos = ChunkPos(cx, cy, cz)
                        val record = when (val outcome = saveManager.readChunkRecordNonDestructive(pos)) {
                            TmcfReadOutcome.Missing -> null
                            is TmcfReadOutcome.Valid -> outcome
                            is TmcfReadOutcome.Corrupt -> {
                                throw WorldLoadException("Corrupted chunk data at (${pos.x}, ${pos.y}, ${pos.z}): ${outcome.reason}")
                            }
                        }
                        val entities = saveManager.loadEntities(pos)
                        list.add(
                            ReadChunkPayload(
                                pos = pos,
                                blocks = record?.blocks,
                                blockData = record?.blockData.orEmpty(),
                                entities = entities,
                                columnContext = colCtx
                            )
                        )
                        index++
                        onStageProgress(WorldLoadStage.LOADING_CHUNKS, index, totalChunks)
                    }
                }
            }
            list
        }

        // Stage 3: Construct isolated CPU World, populate chunks/lighting, and generate CPU ChunkMesh arrays
        return withContext(cpuDispatcher) {
            coroutineContext.ensureActive()
            onStageProgress(WorldLoadStage.PREPARING_SPAWN_TERRAIN, 0, totalChunks)
            testWorkerBoundaryHook?.invoke(WorldLoadStage.PREPARING_SPAWN_TERRAIN)
            AndroidRegistryBootstrap.ensureInitialized()

            val loadedWorld = World(
                session = session,
                renderDistance = renderDistance.coerceIn(1, 16),
                saveStorage = saveManager,
                initialCenterX = validatedData.playerX,
                initialCenterZ = validatedData.playerZ,
                deferTerrainGeneration = true
            )
            onWorldAllocated(loadedWorld)

            var preparedCount = 0
            for (payload in chunkPayloads) {
                coroutineContext.ensureActive()
                val chunk = Chunk(payload.pos.x, payload.pos.y, payload.pos.z)
                if (payload.blocks != null && payload.blocks.size == Chunk.VOLUME) {
                    System.arraycopy(payload.blocks, 0, chunk.blocks, 0, Chunk.VOLUME)
                    if (payload.blockData.isNotEmpty()) {
                        chunk.restoreBlockData(payload.blockData)
                    }
                    chunk.recalculateEmpty()
                    chunk.markDirty()
                } else {
                    WorldGenRegistry.generateChunk(chunk, loadedWorld, payload.columnContext)
                }
                loadedWorld.insertPreparedSpawnChunk(chunk, payload.entities)
                preparedCount++
                onStageProgress(WorldLoadStage.PREPARING_SPAWN_TERRAIN, preparedCount, totalChunks)
            }
            loadedWorld.markSpawnTerrainPrepared()

            val meshes = ArrayList<PreparedWorldMeshData>()
            for (chunk in loadedWorld.getAllChunks()) {
                coroutineContext.ensureActive()
                if (!chunk.isEmpty) {
                    val mesh = ChunkMesh(chunk, graphicsBackend)
                    mesh.generateMeshData(loadedWorld, texturePipeline)
                    meshes.add(PreparedWorldMeshData(chunk, mesh))
                }
            }

            coroutineContext.ensureActive()
            PreparedWorldLoadResult(
                generationId = generationId,
                world = loadedWorld,
                session = session,
                saveManager = saveManager,
                isNewWorld = false,
                createdFolderIfNew = false,
                worldDir = worldDir,
                initialSaveData = null,
                restoreSaveData = validatedData,
                spawnX = validatedData.playerX,
                spawnY = validatedData.playerY,
                spawnZ = validatedData.playerZ,
                spawnYaw = validatedData.playerYaw,
                spawnPitch = validatedData.playerPitch,
                preparedMeshes = meshes
            )
        }
    }

    private suspend fun prepareNewWorld(
        generationId: Long,
        session: WorldSession,
        renderDistance: Int,
        onStageProgress: (WorldLoadStage, Int, Int) -> Unit,
        onWorldAllocated: (World) -> Unit
    ): PreparedWorldLoadResult {
        // Stage 1: Resolve unique folder name cleanly without writing anything to disk yet
        val (worldDir, existedBefore) = withContext(ioDispatcher) {
            coroutineContext.ensureActive()
            onStageProgress(WorldLoadStage.VALIDATING_METADATA, 0, 0)
            testWorkerBoundaryHook?.invoke(WorldLoadStage.VALIDATING_METADATA)
            coroutineContext.ensureActive()
            val dir = WorldSaveManager.resolveNewWorldFolder(context, session.name)
            Pair(dir, dir.exists())
        }
        val saveManager = WorldSaveManager(worldDir, ioDispatcher = ioDispatcher)
        val heightChunks = World.WORLD_CHUNK_LAYERS
        val minChunkY = World.WORLD_MIN_CHUNK_Y.toLong()
        val maxChunkY = World.WORLD_MAX_CHUNK_Y.toLong()
        val totalChunks = 9 * heightChunks

        // Stage 3: Build CPU terrain + spawn point + initial CPU mesh geometry off the GL thread
        return withContext(cpuDispatcher) {
            coroutineContext.ensureActive()
            onStageProgress(WorldLoadStage.PREPARING_SPAWN_TERRAIN, 0, totalChunks)
            testWorkerBoundaryHook?.invoke(WorldLoadStage.PREPARING_SPAWN_TERRAIN)
            AndroidRegistryBootstrap.ensureInitialized()

            val newWorld = World(
                session = session,
                renderDistance = renderDistance.coerceIn(1, 16),
                saveStorage = saveManager,
                deferTerrainGeneration = true
            )
            onWorldAllocated(newWorld)

            val centerCx = floor(24.5).toLong() shr 4
            val centerCz = floor(24.5).toLong() shr 4
            var preparedCount = 0
            for (cx in (centerCx - 1L)..(centerCx + 1L)) {
                for (cz in (centerCz - 1L)..(centerCz + 1L)) {
                    val colCtx = if (session.worldType == com.nitrous.tessellate.world.WorldType.DEFAULT) {
                        WorldGenColumnContext(session.seed, cx, cz)
                    } else {
                        null
                    }
                    for (cy in maxChunkY downTo minChunkY) {
                        coroutineContext.ensureActive()
                        val chunk = Chunk(cx, cy, cz)
                        WorldGenRegistry.generateChunk(chunk, newWorld, colCtx)
                        newWorld.insertPreparedSpawnChunk(chunk)
                        preparedCount++
                        onStageProgress(WorldLoadStage.PREPARING_SPAWN_TERRAIN, preparedCount, totalChunks)
                    }
                }
            }
            newWorld.markSpawnTerrainPrepared()

            // Determine clean surface spawn & initial WorldSaveData on CPU worker
            val tempPlayer = Player()
            if (session.gamemode == com.nitrous.tessellate.world.GameMode.CREATIVE) {
                tempPlayer.isInstaMine = true
            }
            tempPlayer.spawnAtSurface(newWorld, 24.5, 24.5)

            val meshes = ArrayList<PreparedWorldMeshData>()
            for (chunk in newWorld.getAllChunks()) {
                coroutineContext.ensureActive()
                if (!chunk.isEmpty) {
                    val mesh = ChunkMesh(chunk, graphicsBackend)
                    mesh.generateMeshData(newWorld, texturePipeline)
                    meshes.add(PreparedWorldMeshData(chunk, mesh))
                }
            }

            val initialSaveData = WorldSaveData(
                worldName = session.name,
                seed = session.seed,
                gamemode = session.gamemode,
                worldType = session.worldType,
                playerX = tempPlayer.posX,
                playerY = tempPlayer.posY,
                playerZ = tempPlayer.posZ,
                playerYaw = tempPlayer.yaw,
                playerPitch = tempPlayer.pitch,
                selectedSlot = 0,
                hotbar = emptyList(),
                folderName = worldDir.name,
                lastSavedEpochMs = System.currentTimeMillis(),
                attributeBases = tempPlayer.attributes.exportBaseValues()
            )

            coroutineContext.ensureActive()
            PreparedWorldLoadResult(
                generationId = generationId,
                world = newWorld,
                session = session,
                saveManager = saveManager,
                isNewWorld = true,
                createdFolderIfNew = !existedBefore,
                worldDir = worldDir,
                initialSaveData = initialSaveData,
                restoreSaveData = null,
                spawnX = tempPlayer.posX,
                spawnY = tempPlayer.posY,
                spawnZ = tempPlayer.posZ,
                spawnYaw = tempPlayer.yaw,
                spawnPitch = tempPlayer.pitch,
                preparedMeshes = meshes
            )
        }
    }
}
