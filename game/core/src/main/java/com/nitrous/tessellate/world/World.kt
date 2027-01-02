package com.nitrous.tessellate.world

import com.nitrous.tessellate.entity.Entity
import com.nitrous.tessellate.entity.ItemDropMerger
import com.nitrous.tessellate.registry.RegistryBootstrap
import com.nitrous.tessellate.worldgen.ResolvedWorldgenPipeline
import com.nitrous.tessellate.worldgen.WorldGenColumnContext
import com.nitrous.tessellate.worldgen.WorldGenRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.math.abs
import kotlin.math.floor

/**
 * Chunk-aligned 64-bit integer coordinates used as keys in the loaded chunk map.
 */
data class ChunkPos(
    val x: Long,
    val y: Long,
    val z: Long
) {
    constructor(x: Int, y: Int, z: Int) : this(x.toLong(), y.toLong(), z.toLong())
}

/**
 * Procedural voxel world container managing chunk storage, async chunk streaming, and entities.
 *
 * - Default and session constructors create an infinite streaming world (`isInfinite = true`,
 *   `renderDistance = 4`, `heightChunks = 40` for Y=-128..511) backed by a [HashMap]<[ChunkPos], [Chunk]>
 *   and coroutine streaming on [Dispatchers.Default].
 * - The bounded constructor `World(chunksX, chunksY, chunksZ)` creates a finite flat world for tests
 *   and diagnostic harnesses.
 */
class World private constructor(
    val session: WorldSession,
    val seed: Long,
    @Volatile
    var renderDistance: Int,
    val chunksX: Int,
    val chunksY: Int,
    val chunksZ: Int,
    val isInfinite: Boolean,
    val saveStorage: WorldChunkStorage? = null,
    private val initialCenterX: Double = 24.5,
    private val initialCenterZ: Double = 24.5,
    deferTerrainGeneration: Boolean = false,
    val minChunkY: Int = 0
) {
    /**
     * Creates an infinite procedural world configured by a player's [WorldSession] and optional save storage.
     * Defaults to the full 40-layer build envelope (`cy in -8..31`, world `Y in -128..511`, build limit `512`).
     */
    constructor(
        session: WorldSession,
        renderDistance: Int = 4,
        heightChunks: Int = WORLD_CHUNK_LAYERS,
        saveStorage: WorldChunkStorage? = null,
        initialCenterX: Double = 24.5,
        initialCenterZ: Double = 24.5,
        deferTerrainGeneration: Boolean = false,
        minChunkY: Int = if (heightChunks == WORLD_CHUNK_LAYERS) WORLD_MIN_CHUNK_Y else 0
    ) : this(
        session = session,
        seed = session.seed,
        renderDistance = renderDistance.coerceAtLeast(1),
        chunksX = 3,
        chunksY = heightChunks.coerceAtLeast(1),
        chunksZ = 3,
        isInfinite = true,
        saveStorage = saveStorage,
        initialCenterX = initialCenterX,
        initialCenterZ = initialCenterZ,
        deferTerrainGeneration = deferTerrainGeneration,
        minChunkY = minChunkY
    )

    /**
     * Creates a default survival infinite procedural world using the given terrain [seed].
     */
    constructor(
        seed: Long = 1337L,
        renderDistance: Int = 4,
        heightChunks: Int = WORLD_CHUNK_LAYERS,
        deferTerrainGeneration: Boolean = false,
        minChunkY: Int = if (heightChunks == WORLD_CHUNK_LAYERS) WORLD_MIN_CHUNK_Y else 0
    ) : this(
        session = WorldSession(
            name = WorldSession.DEFAULT_WORLD_NAME,
            gamemode = GameMode.SURVIVAL,
            worldType = WorldType.DEFAULT,
            seed = seed
        ),
        renderDistance = renderDistance,
        heightChunks = heightChunks,
        deferTerrainGeneration = deferTerrainGeneration,
        minChunkY = minChunkY
    )

    /**
     * Creates a finite, flat bounded world of `chunksX x chunksY x chunksZ` chunks.
     */
    constructor(
        chunksX: Int,
        chunksY: Int,
        chunksZ: Int
    ) : this(
        session = WorldSession(
            name = "Finite",
            gamemode = GameMode.SURVIVAL,
            worldType = WorldType.FLAT,
            seed = 1337L
        ),
        seed = 1337L,
        renderDistance = maxOf(chunksX, chunksZ),
        chunksX = chunksX,
        chunksY = chunksY,
        chunksZ = chunksZ,
        isInfinite = false,
        deferTerrainGeneration = false,
        minChunkY = 0
    )

    val sizeX: Int = chunksX * Chunk.SIZE
    val sizeY: Int = chunksY * Chunk.SIZE
    val sizeZ: Int = chunksZ * Chunk.SIZE
    val maxChunkY: Int = minChunkY + chunksY - 1
    val minY: Int = minChunkY * Chunk.SIZE
    val maxYExclusive: Int = minY + sizeY
    val maxPlaceableY: Int = maxYExclusive - 1

    private val chunkLock = Any()
    private val chunks = HashMap<ChunkPos, Chunk>()
    private val fastChunks = ChunkFastMap()
    private val prebuiltMeshes = ConcurrentHashMap<ChunkPos, PrebuiltChunkMesh>()
    private val vaporizedChunks = HashSet<ChunkPos>()

    val lightEngine = LightEngine()
    val lightQueue: LightEngine
        get() = lightEngine

    val tickScheduler = TickScheduler()

    /**
     * Immutable Atomic Lasagna mod pipeline resolved once per world creation (TDD-035c §2.4).
     * Never rebuilt per chunk.
     */
    @Volatile
    var worldgenPipeline: ResolvedWorldgenPipeline = ResolvedWorldgenPipeline.EMPTY

    @Volatile
    var fillWriteBudgetLimit: Int = WorldFillService.DEFAULT_TICK_WRITE_BUDGET

    private val fillBudgetLock = Any()
    private var usedFillWritesThisTick: Int = 0

    val remainingFillWriteBudget: Int
        get() = synchronized(fillBudgetLock) { (fillWriteBudgetLimit - usedFillWritesThisTick).coerceAtLeast(0) }

    fun resetFillWriteBudget() {
        synchronized(fillBudgetLock) { usedFillWritesThisTick = 0 }
    }

    fun tryConsumeFillBudget(count: Int): Boolean {
        if (count < 0) return false
        synchronized(fillBudgetLock) {
            if (usedFillWritesThisTick + count > fillWriteBudgetLimit) {
                return false
            }
            usedFillWritesThisTick += count
            return true
        }
    }

    @Volatile
    var onBlockChangedListener: ((Long, Long, Long, BlockType, BlockType) -> Unit)? = null

    @Volatile
    var onChunkLoadedListener: ((Long, Long) -> Unit)? = null

    @Volatile
    var onChunkGeneratedListener: ((Long, Long) -> Unit)? = null

    @Volatile
    var onChunkUnloadedListener: ((Long, Long) -> Unit)? = null

    @Volatile
    var dimensionId: String = "tessellate:overworld"

    private val streamExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        if (throwable !is CancellationException) {
            LOGGER.log(Level.WARNING, "World chunk streaming failed safely", throwable)
        }
    }
    private val streamScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + streamExceptionHandler)
    private val streamControlLock = Any()
    private val streamWindowScratchLock = Any()
    private var activeStreamJob: Job? = null
    private var lastStreamCenterCx: Long = Long.MIN_VALUE
    private var lastStreamCenterCz: Long = Long.MIN_VALUE

    // Pre-allocated scratch buffers for zero-allocation chunk window scanning
    private var missingColsCxScratch = LongArray(256)
    private var missingColsCzScratch = LongArray(256)
    private var missingColsDistSqScratch = DoubleArray(256)
    private val unloadedPositionsScratch = ArrayList<ChunkPos>()
    private val unloadedChunksListScratch = ArrayList<Chunk>()
    private val unloadedPosSetScratch = HashSet<ChunkPos>()

    @Volatile
    private var isStreamWindowUpToDate: Boolean = false

    val asyncGeneratedChunksCount = AtomicInteger(0)
    val chunkTopologyVersion = AtomicLong(0L)
    private val streamEpoch = AtomicLong(0L)

    @Volatile
    var lastChunkGenMs: Float = 0f
        private set

    @Volatile
    var lastChunkGenMicros: Long = 0L
        private set

    @Volatile
    var lastEntityTickMicros: Long = 0L
        private set

    private val loadedChunkCounter = java.util.concurrent.atomic.AtomicInteger(0)
    private val activeEntityCounter = java.util.concurrent.atomic.AtomicInteger(0)
    private val totalChunksGeneratedCounter = java.util.concurrent.atomic.AtomicLong(0L)

    val activeEntityCount: Int get() = activeEntityCounter.get()
    val totalChunksGenerated: Long get() = totalChunksGeneratedCounter.get()

    @Volatile
    var lastTickedEntitiesCount: Int = 0
        private set

    @Volatile
    var lastSleepingEntitiesCount: Int = 0
        private set

    @Volatile
    var isDestroyed: Boolean = false
        private set

    val entities = mutableListOf<Entity>()
    private val pendingSpawnEntities = mutableListOf<Entity>()
    private val entityTickScratch = ArrayList<Entity>()
    private val itemDropMerger = ItemDropMerger()
    private val entityLock = Any()
    private var isTickingEntities = false

    @Volatile
    private var terrainInitialized: Boolean = false
    private val terrainInitLock = Any()

    init {
        if (!deferTerrainGeneration) {
            ensureTerrainGenerated()
        }
    }

    @Volatile
    var terrainGenProgressCallback: ((completed: Int, total: Int) -> Unit)? = null

    /**
     * Ensures registries are initialized and initial terrain chunks exist. Safe and idempotent
     * when deferred startup completes under watchdog supervision.
     */
    fun ensureTerrainGenerated() {
        if (terrainInitialized || isDestroyed) return
        synchronized(terrainInitLock) {
            if (terrainInitialized || isDestroyed) return
            RegistryBootstrap.ensureInitialized()
            generateTerrain()
            terrainInitialized = true
        }
    }

    fun getChunk(cx: Long, cy: Long, cz: Long): Chunk? {
        if (cy !in minChunkY.toLong()..maxChunkY.toLong()) return null
        if (!isInfinite && (cx !in 0L until chunksX.toLong() || cz !in 0L until chunksZ.toLong())) {
            return null
        }
        return if (canPackChunkKey(cx, cy, cz)) {
            val key = packChunkKey(cx, cy, cz)
            synchronized(chunkLock) {
                fastChunks.get(key)
            }
        } else {
            val pos = ChunkPos(cx, cy, cz)
            synchronized(chunkLock) {
                chunks[pos]
            }
        }
    }

    fun getChunk(cx: Int, cy: Int, cz: Int): Chunk? = getChunk(cx.toLong(), cy.toLong(), cz.toLong())

    fun hasChunk(cx: Long, cy: Long, cz: Long): Boolean = getChunk(cx, cy, cz) != null

    fun hasChunk(cx: Int, cy: Int, cz: Int): Boolean = getChunk(cx.toLong(), cy.toLong(), cz.toLong()) != null

    /**
     * Returns true if at least one vertical sub-chunk in column ([cx], [cz]) is currently loaded.
     */
    fun isChunkColumnLoaded(cx: Long, cz: Long): Boolean {
        for (cy in minChunkY.toLong()..maxChunkY.toLong()) {
            if (getChunk(cx, cy, cz) != null) return true
        }
        return false
    }

    fun getLoadedChunkCount(): Int = loadedChunkCounter.get()

    fun getAllChunks(): List<Chunk> = synchronized(chunkLock) {
        chunks.values.toList()
    }

    /**
     * Copies all loaded chunks into [dest] under [chunkLock] without allocating a new List.
     */
    fun copyAllChunksTo(dest: MutableList<Chunk>) {
        dest.clear()
        synchronized(chunkLock) {
            for (c in chunks.values) {
                dest.add(c)
            }
        }
    }

    fun consumePrebuiltMesh(pos: ChunkPos): PrebuiltChunkMesh? {
        return prebuiltMeshes.remove(pos)
    }

    fun putPrebuiltMesh(pos: ChunkPos, mesh: PrebuiltChunkMesh) {
        if (!isDestroyed) {
            prebuiltMeshes[pos] = mesh
        }
    }

    fun stepLighting(
        maxNodes: Int = lightEngine.maxNodesPerFrame,
        budgetNs: Long = lightEngine.maxBudgetNs
    ): Int = lightEngine.step(this, maxNodes, budgetNs)

    fun isHorizontalInBounds(wx: Long, wz: Long): Boolean {
        return if (isInfinite) true else (wx in 0L until sizeX.toLong() && wz in 0L until sizeZ.toLong())
    }

    fun isHorizontalInBounds(wx: Int, wz: Int): Boolean = isHorizontalInBounds(wx.toLong(), wz.toLong())

    fun getBlock(wx: Long, wy: Long, wz: Long): BlockType {
        if (wy !in minY.toLong() until maxYExclusive.toLong()) return BlockType.AIR
        if (!isInfinite && (wx !in 0L until sizeX.toLong() || wz !in 0L until sizeZ.toLong())) {
            return BlockType.AIR
        }
        val cx = wx shr 4
        val cy = wy shr 4
        val cz = wz shr 4

        val chunk = getChunk(cx, cy, cz) ?: return BlockType.AIR
        val lx = (wx and 15L).toInt()
        val ly = (wy and 15L).toInt()
        val lz = (wz and 15L).toInt()
        return chunk.getBlock(lx, ly, lz)
    }

    fun getBlock(wx: Int, wy: Int, wz: Int): BlockType = getBlock(wx.toLong(), wy.toLong(), wz.toLong())

    fun getBlock(pos: BlockPos): BlockType = getBlock(pos.x, pos.y, pos.z)

    /**
     * Returns the authoritative gameplay light (`-16..+16`) at `(wx, wy, wz)`.
     */
    fun getIntendedLight(wx: Long, wy: Long, wz: Long): Byte {
        if (wy >= maxYExclusive.toLong()) return Chunk.MAX_LIGHT.toByte()
        if (wy < minY.toLong()) return Chunk.MIN_LIGHT.toByte()
        if (!isInfinite && (wx !in 0L until sizeX.toLong() || wz !in 0L until sizeZ.toLong())) {
            return Chunk.MAX_LIGHT.toByte()
        }
        val chunk = getChunk(wx shr 4, wy shr 4, wz shr 4) ?: return Chunk.DEFAULT_AMBIENT_LIGHT.toByte()
        return chunk.getIntendedLightUnchecked((wx and 15L).toInt(), (wy and 15L).toInt(), (wz and 15L).toInt()).toByte()
    }

    fun getIntendedLight(wx: Int, wy: Int, wz: Int): Byte = getIntendedLight(wx.toLong(), wy.toLong(), wz.toLong())

    /**
     * Returns the authoritative gameplay light (`-16..+16`) at [pos].
     */
    fun getIntendedLight(pos: BlockPos): Byte = getIntendedLight(pos.x, pos.y, pos.z)

    /**
     * Returns the visual rendered light (`-16..+16`) at `(wx, wy, wz)`.
     */
    fun getRenderedLight(wx: Long, wy: Long, wz: Long): Byte {
        if (wy >= maxYExclusive.toLong()) return Chunk.MAX_LIGHT.toByte()
        if (wy < minY.toLong()) return Chunk.MIN_LIGHT.toByte()
        if (!isInfinite && (wx !in 0L until sizeX.toLong() || wz !in 0L until sizeZ.toLong())) {
            return Chunk.MAX_LIGHT.toByte()
        }
        val chunk = getChunk(wx shr 4, wy shr 4, wz shr 4) ?: return Chunk.DEFAULT_AMBIENT_LIGHT.toByte()
        return chunk.getRenderedLightUnchecked((wx and 15L).toInt(), (wy and 15L).toInt(), (wz and 15L).toInt()).toByte()
    }

    fun getRenderedLight(wx: Int, wy: Int, wz: Int): Byte = getRenderedLight(wx.toLong(), wy.toLong(), wz.toLong())

    fun setBlock(wx: Long, wy: Long, wz: Long, type: BlockType): Boolean {
        if (isDestroyed) return false
        if (wy !in minY.toLong() until maxYExclusive.toLong()) return false
        if (!isInfinite && (wx !in 0L until sizeX.toLong() || wz !in 0L until sizeZ.toLong())) {
            return false
        }
        val cx = wx shr 4
        val cy = wy shr 4
        val cz = wz shr 4

        val lx = (wx and 15L).toInt()
        val ly = (wy and 15L).toInt()
        val lz = (wz and 15L).toInt()

        var createdChunk = false
        val targetChunk = synchronized(chunkLock) {
            val packed = canPackChunkKey(cx, cy, cz)
            val packedKey = if (packed) packChunkKey(cx, cy, cz) else 0L
            val existing = if (packed) {
                fastChunks.get(packedKey)
            } else {
                chunks[ChunkPos(cx, cy, cz)]
            }
            existing ?: if (isInfinite) {
                Chunk(cx, cy, cz).also { created ->
                    chunks[created.pos] = created
                    loadedChunkCounter.incrementAndGet()
                    totalChunksGeneratedCounter.incrementAndGet()
                    if (packed) {
                        fastChunks.put(packedKey, created)
                    }
                    chunkTopologyVersion.incrementAndGet()
                    createdChunk = true
                }
            } else {
                null
            }
        } ?: return false
        if (createdChunk) {
            onChunkLoadedListener?.invoke(cx, cz)
            onChunkGeneratedListener?.invoke(cx, cz)
        }

        val oldBlock = targetChunk.getBlock(lx, ly, lz)
        val changed = targetChunk.setBlock(lx, ly, lz, type)

        if (changed) {
            lightEngine.onBlockChanged(this, wx, wy, wz, oldBlock, type)
            onBlockChangedListener?.invoke(wx, wy, wz, oldBlock, type)

            if (lx == 0) getChunk(cx - 1L, cy, cz)?.markDirty()
            if (lx == Chunk.MASK) getChunk(cx + 1L, cy, cz)?.markDirty()

            if (ly == 0 && cy > minChunkY.toLong()) getChunk(cx, cy - 1L, cz)?.markDirty()
            if (ly == Chunk.MASK && cy < maxChunkY.toLong()) getChunk(cx, cy + 1L, cz)?.markDirty()

            if (lz == 0) getChunk(cx, cy, cz - 1L)?.markDirty()
            if (lz == Chunk.MASK) getChunk(cx, cy, cz + 1L)?.markDirty()
        }

        return changed
    }

    fun setBlock(wx: Int, wy: Int, wz: Int, type: BlockType): Boolean = setBlock(wx.toLong(), wy.toLong(), wz.toLong(), type)

    fun setBlock(pos: BlockPos, type: BlockType): Boolean = setBlock(pos.x, pos.y, pos.z, type)

    /**
     * Generates initial terrain:
     * - Infinite mode: populates the immediate spawn core (`cx in 0..2, cz in 0..2`) synchronously
     *   through the Atomic Lasagna pipeline (`WorldGenRegistry`) so spawn placement and surface queries
     *   work immediately, while outer rings stream asynchronously via [streamChunksAround].
     * - Finite legacy mode: populates the flat `tessellate:stone` plane across `chunksX x chunksY x chunksZ`.
     */
    fun generateTerrain() {
        lightEngine.clear()
        if (isInfinite) {
            generateInfiniteSpawnCore()
        } else {
            generateFiniteFlatTerrain()
        }
    }

    private fun generateInfiniteSpawnCore() {
        val genStartNs = System.nanoTime()
        synchronized(chunkLock) {
            chunks.clear()
            fastChunks.clear()
            loadedChunkCounter.set(0)
            vaporizedChunks.clear()
        }
        prebuiltMeshes.clear()
        lastStreamCenterCx = Long.MIN_VALUE
        lastStreamCenterCz = Long.MIN_VALUE
        isStreamWindowUpToDate = false

        val centerCx = floor(initialCenterX).toLong() shr 4
        val centerCz = floor(initialCenterZ).toLong() shr 4

        val progressCb = terrainGenProgressCallback
        val totalColumns = 9
        var completedColumns = 0
        for (cx in (centerCx - 1L)..(centerCx + 1L)) {
            for (cz in (centerCz - 1L)..(centerCz + 1L)) {
                val columnContext = if (session.worldType == WorldType.DEFAULT) {
                    WorldGenColumnContext(seed, cx, cz)
                } else {
                    null
                }
                for (cy in maxChunkY.toLong() downTo minChunkY.toLong()) {
                    val pos = ChunkPos(cx, cy, cz)
                    val (chunk, restoredEntities) = buildOrLoadChunk(pos, columnContext)
                    synchronized(chunkLock) {
                        if (chunks.put(chunk.pos, chunk) == null) {
                            loadedChunkCounter.incrementAndGet()
                            totalChunksGeneratedCounter.incrementAndGet()
                        }
                        if (canPackChunkKey(cx, cy, cz)) {
                            fastChunks.put(packChunkKey(cx, cy, cz), chunk)
                        }
                    }
                    lightEngine.runEagerWorldgenLighting(chunk, this)
                    for (entity in restoredEntities) {
                        spawnEntity(entity)
                    }
                }
                completedColumns++
                progressCb?.invoke(completedColumns, totalColumns)
            }
        }
        val elapsedNs = System.nanoTime() - genStartNs
        lastChunkGenMicros = elapsedNs / 1_000L
        lastChunkGenMs = elapsedNs / 1_000_000f
        chunkTopologyVersion.incrementAndGet()
    }

    /**
     * Inserts a CPU-prepared chunk into an offline/loading [World] and initializes its lighting.
     * Must only be called before the world is published to the active scene/renderer.
     */
    fun insertPreparedSpawnChunk(
        chunk: Chunk,
        restoredEntities: List<Entity> = emptyList()
    ) {
        if (isDestroyed) return
        synchronized(chunkLock) {
            if (chunks.put(chunk.pos, chunk) == null) {
                loadedChunkCounter.incrementAndGet()
                totalChunksGeneratedCounter.incrementAndGet()
            }
            if (canPackChunkKey(chunk.chunkX, chunk.chunkY, chunk.chunkZ)) {
                fastChunks.put(packChunkKey(chunk.chunkX, chunk.chunkY, chunk.chunkZ), chunk)
            }
        }
        lightEngine.runEagerWorldgenLighting(chunk, this)
        for (entity in restoredEntities) {
            spawnEntity(entity)
        }
    }

    fun markSpawnTerrainPrepared() {
        terrainInitialized = true
        chunkTopologyVersion.incrementAndGet()
    }

    private fun buildOrLoadChunk(
        pos: ChunkPos,
        columnContext: WorldGenColumnContext? = null
    ): Pair<Chunk, List<Entity>> {
        val chunk = Chunk(pos.x, pos.y, pos.z)
        val savedRecord = saveStorage?.loadChunkRecord(chunk.pos)
        if (savedRecord != null && savedRecord.first.size == Chunk.VOLUME) {
            System.arraycopy(savedRecord.first, 0, chunk.blocks, 0, Chunk.VOLUME)
            if (savedRecord.second.isNotEmpty()) {
                chunk.restoreBlockData(savedRecord.second)
            }
            chunk.recalculateEmpty()
            chunk.markDirty()
        } else {
            WorldGenRegistry.generateChunk(chunk, this, columnContext)
        }
        val restoredEntities = saveStorage?.loadEntities(chunk.pos).orEmpty()
        return chunk to restoredEntities
    }

    private fun generateFiniteFlatTerrain() {
        val air = BlockType.AIR
        val stone = BlockType.fromIdentifier("tessellate:stone") ?: BlockType.STONE
        val floorLayers = 7.coerceAtMost(sizeY - 1) // wy in 0..6 = tessellate:stone, wy >= 7 = air

        synchronized(chunkLock) {
            chunks.clear()
            fastChunks.clear()
            loadedChunkCounter.set(0)
            for (cx in 0 until chunksX) {
                for (cy in 0 until chunksY) {
                    for (cz in 0 until chunksZ) {
                        val c = Chunk(cx, cy, cz)
                        chunks[ChunkPos(cx, cy, cz)] = c
                        loadedChunkCounter.incrementAndGet()
                        totalChunksGeneratedCounter.incrementAndGet()
                        fastChunks.put(packChunkKey(cx.toLong(), cy.toLong(), cz.toLong()), c)
                    }
                }
            }
        }
        prebuiltMeshes.clear()

        for (wx in 0 until sizeX) {
            for (wz in 0 until sizeZ) {
                for (wy in 0 until sizeY) {
                    val block = if (wy < floorLayers) stone else air
                    setBlock(wx, wy, wz, block)
                }
            }
        }

        synchronized(chunkLock) {
            for (c in chunks.values) {
                c.recalculateEmpty()
                c.markDirty()
            }
            chunkTopologyVersion.incrementAndGet()
        }
        lightEngine.clear()
        val progressCb = terrainGenProgressCallback
        val totalColumns = chunksX * chunksZ
        var completedColumns = 0
        for (cx in 0 until chunksX) {
            for (cz in 0 until chunksZ) {
                for (cy in chunksY - 1 downTo 0) {
                    getChunk(cx, cy, cz)?.let { lightEngine.initializeChunkLighting(it, this) }
                }
                completedColumns++
                progressCb?.invoke(completedColumns, totalColumns)
            }
        }
    }

    /**
     * Synchronously ensures a single chunk column at `(cx, cz)` is generated or loaded from disk.
     */
    fun ensureChunkColumnLoadedSync(cx: Long, cz: Long) {
        if (!isInfinite) return
        val genStartNs = System.nanoTime()
        var columnContext: WorldGenColumnContext? = null
        for (cy in maxChunkY.toLong() downTo minChunkY.toLong()) {
            val pos = ChunkPos(cx, cy, cz)
            val isVaporized = synchronized(chunkLock) { vaporizedChunks.contains(pos) }
            if (!isVaporized && getChunk(cx, cy, cz) == null) {
                if (columnContext == null && session.worldType == WorldType.DEFAULT) {
                    columnContext = WorldGenColumnContext(seed, cx, cz)
                }
                val (chunk, restoredEntities) = buildOrLoadChunk(pos, columnContext)
                val inserted = synchronized(chunkLock) {
                    val alreadyLoaded = if (canPackChunkKey(cx, cy, cz)) {
                        fastChunks.get(packChunkKey(cx, cy, cz)) != null
                    } else {
                        chunks[pos] != null
                    }
                    if (!alreadyLoaded && !vaporizedChunks.contains(pos)) {
                        chunks[chunk.pos] = chunk
                        loadedChunkCounter.incrementAndGet()
                        totalChunksGeneratedCounter.incrementAndGet()
                        if (canPackChunkKey(cx, cy, cz)) {
                            fastChunks.put(packChunkKey(cx, cy, cz), chunk)
                        }
                        chunkTopologyVersion.incrementAndGet()
                        true
                    } else {
                        false
                    }
                }
                if (inserted) {
                    lightEngine.initializeChunkLighting(chunk, this)
                    for (entity in restoredEntities) {
                        spawnEntity(entity)
                    }
                }
            }
        }
        lastChunkGenMs = (System.nanoTime() - genStartNs) / 1_000_000f
    }

    fun ensureChunkColumnLoadedSync(cx: Int, cz: Int) =
        ensureChunkColumnLoadedSync(cx.toLong(), cz.toLong())

    /**
     * Safely updates [renderDistance] and immediately triggers chunk unloading/loading around the player.
     */
    fun updateRenderDistance(
        newDistance: Int,
        playerX: Double,
        playerZ: Double,
        meshPrebuilder: ChunkMeshPrebuilder? = null,
        ioDispatcher: CoroutineDispatcher = Dispatchers.Default
    ): Job? {
        val clamped = newDistance.coerceIn(1, 16)
        if (renderDistance != clamped) {
            renderDistance = clamped
        }
        isStreamWindowUpToDate = false
        return streamChunksAround(
            playerX = playerX,
            playerZ = playerZ,
            meshPrebuilder = meshPrebuilder,
            ioDispatcher = ioDispatcher,
            forceCheck = true
        )
    }

    /**
     * Safely removes a chunk at ([cx], [cy], [cz]), cleans up entities inside it, marks adjacent
     * loaded neighbor chunks dirty so boundary faces update, and increments [chunkTopologyVersion].
     */
    fun vaporizeChunkAt(cx: Long, cy: Long, cz: Long): Boolean {
        if (cy !in minChunkY.toLong()..maxChunkY.toLong()) return false
        if (!isInfinite && (cx !in 0L until chunksX.toLong() || cz !in 0L until chunksZ.toLong())) return false

        val pos = ChunkPos(cx, cy, cz)
        val removed = synchronized(chunkLock) {
            prebuiltMeshes.remove(pos)
            vaporizedChunks.add(pos)
            val existing = chunks.remove(pos)
            if (canPackChunkKey(cx, cy, cz)) {
                fastChunks.remove(packChunkKey(cx, cy, cz))
            }
            if (existing != null) {
                loadedChunkCounter.updateAndGet { (it - 1).coerceAtLeast(0) }
                chunkTopologyVersion.incrementAndGet()
                true
            } else {
                false
            }
        }

        synchronized(entityLock) {
            val entIter = entities.iterator()
            while (entIter.hasNext()) {
                val entity = entIter.next()
                if (chunkEntityPos(entity, minChunkY, maxChunkY) == pos) {
                    entity.isRemoved = true
                    if (!isTickingEntities) {
                        entIter.remove()
                        activeEntityCounter.updateAndGet { (it - 1).coerceAtLeast(0) }
                    }
                }
            }
            val pendIter = pendingSpawnEntities.iterator()
            while (pendIter.hasNext()) {
                val entity = pendIter.next()
                if (chunkEntityPos(entity, minChunkY, maxChunkY) == pos) {
                    entity.isRemoved = true
                    if (!isTickingEntities) pendIter.remove()
                }
            }
        }

        getChunk(cx - 1L, cy, cz)?.markDirty()
        getChunk(cx + 1L, cy, cz)?.markDirty()
        if (cy > minChunkY.toLong()) getChunk(cx, cy - 1L, cz)?.markDirty()
        if (cy < maxChunkY.toLong()) getChunk(cx, cy + 1L, cz)?.markDirty()
        getChunk(cx, cy, cz - 1L)?.markDirty()
        getChunk(cx, cy, cz + 1L)?.markDirty()

        if (removed && !isChunkColumnLoaded(cx, cz)) {
            onChunkUnloadedListener?.invoke(cx, cz)
        }
        return removed
    }

    fun vaporizeChunkAt(cx: Int, cy: Int, cz: Int): Boolean =
        vaporizeChunkAt(cx.toLong(), cy.toLong(), cz.toLong())

    /**
     * Streams chunks around `(playerX, playerZ)` within [renderDistance]:
     * unloads out-of-range chunks (saving non-empty chunks and their active entities asynchronously
     * on [Dispatchers.IO]) and loads or generates missing columns nearest-first on a background coroutine.
     */
    fun streamChunksAround(
        playerX: Double,
        playerZ: Double,
        meshPrebuilder: ChunkMeshPrebuilder? = null,
        ioDispatcher: CoroutineDispatcher = Dispatchers.Default,
        forceCheck: Boolean = false
    ): Job? {
        if (!isInfinite || isDestroyed) return null

        val centerCx = floor(playerX).toLong() shr 4
        val centerCz = floor(playerZ).toLong() shr 4
        val currentEpoch: Long
        synchronized(streamControlLock) {
            if (isDestroyed) return null
            if (!forceCheck && centerCx == lastStreamCenterCx && centerCz == lastStreamCenterCz) {
                val currentJob = activeStreamJob
                if (isStreamWindowUpToDate || (currentJob != null && currentJob.isActive)) {
                    return currentJob
                }
            }
            lastStreamCenterCx = centerCx
            lastStreamCenterCz = centerCz
            isStreamWindowUpToDate = false
            currentEpoch = streamEpoch.incrementAndGet()
            activeStreamJob?.cancel()
            activeStreamJob = null
        }

        // 1 & 2. Unload out-of-range chunks and collect missing columns using reusable scratch buffers
        val missingCount: Int
        val pendingColsCx: LongArray
        val pendingColsCz: LongArray

        synchronized(streamWindowScratchLock) {
            unloadedPositionsScratch.clear()
            unloadedChunksListScratch.clear()

            synchronized(chunkLock) {
                val iterator = chunks.entries.iterator()
                while (iterator.hasNext()) {
                    val entry = iterator.next()
                    val pos = entry.key
                    if (abs(pos.x - centerCx) > renderDistance || abs(pos.z - centerCz) > renderDistance) {
                        unloadedPositionsScratch.add(pos)
                        unloadedChunksListScratch.add(entry.value)
                        if (canPackChunkKey(pos.x, pos.y, pos.z)) {
                            fastChunks.remove(packChunkKey(pos.x, pos.y, pos.z))
                        }
                        iterator.remove()
                        loadedChunkCounter.updateAndGet { (it - 1).coerceAtLeast(0) }
                        prebuiltMeshes.remove(pos)
                    }
                }
                if (unloadedPositionsScratch.isNotEmpty()) {
                    chunkTopologyVersion.incrementAndGet()
                }
            }

            // Persist unloaded chunks and their active entities off the render thread
            if (unloadedPositionsScratch.isNotEmpty() && saveStorage != null && !isDestroyed) {
                unloadedPosSetScratch.clear()
                for (i in 0 until unloadedPositionsScratch.size) {
                    unloadedPosSetScratch.add(unloadedPositionsScratch[i])
                }
                val entitiesByChunk = HashMap<ChunkPos, MutableList<Entity>>()
                synchronized(entityLock) {
                    val entIter = entities.iterator()
                    while (entIter.hasNext()) {
                        val entity = entIter.next()
                        if (entity.isRemoved) continue
                        val ePos = chunkEntityPos(entity, minChunkY, maxChunkY)
                        if (unloadedPosSetScratch.contains(ePos)) {
                            entitiesByChunk.getOrPut(ePos) { ArrayList() }.add(entity)
                            if (!isTickingEntities) {
                                entIter.remove()
                                activeEntityCounter.updateAndGet { (it - 1).coerceAtLeast(0) }
                            }
                        }
                    }
                    val pendIter = pendingSpawnEntities.iterator()
                    while (pendIter.hasNext()) {
                        val entity = pendIter.next()
                        if (entity.isRemoved) continue
                        val ePos = chunkEntityPos(entity, minChunkY, maxChunkY)
                        if (unloadedPosSetScratch.contains(ePos)) {
                            entitiesByChunk.getOrPut(ePos) { ArrayList() }.add(entity)
                            if (!isTickingEntities) {
                                pendIter.remove()
                            }
                        }
                    }
                }

                for (i in 0 until unloadedPositionsScratch.size) {
                    val pos = unloadedPositionsScratch[i]
                    val chunk = unloadedChunksListScratch[i]
                    val chunkEntities = entitiesByChunk[pos].orEmpty()
                    saveStorage.saveChunkAndEntitiesAsync(chunk, chunkEntities)
                    for (j in 0 until chunkEntities.size) {
                        chunkEntities[j].isRemoved = true
                    }
                }
                unloadedPosSetScratch.clear()
            }
            val unloadedCols = if (onChunkUnloadedListener != null && unloadedPositionsScratch.isNotEmpty()) {
                val cols = HashSet<Long>()
                for (i in 0 until unloadedPositionsScratch.size) {
                    val pos = unloadedPositionsScratch[i]
                    val colKey = (pos.x shl 32) xor (pos.z and 0xFFFFFFFFL)
                    if (cols.add(colKey) && !isChunkColumnLoaded(pos.x, pos.z)) {
                        onChunkUnloadedListener?.invoke(pos.x, pos.z)
                    }
                }
                cols
            } else {
                null
            }
            @Suppress("UNUSED_VARIABLE")
            val ignoredUnloadedCols = unloadedCols
            unloadedPositionsScratch.clear()
            unloadedChunksListScratch.clear()

            // 2. Collect missing chunk columns sorted nearest-first to player into reusable primitive arrays
            val windowDiameter = renderDistance * 2 + 1
            val maxCols = windowDiameter * windowDiameter
            if (missingColsCxScratch.size < maxCols) {
                missingColsCxScratch = LongArray(maxCols)
                missingColsCzScratch = LongArray(maxCols)
                missingColsDistSqScratch = DoubleArray(maxCols)
            }

            var foundMissing = 0
            synchronized(chunkLock) {
                val hasVaporized = vaporizedChunks.isNotEmpty()
                for (cx in (centerCx - renderDistance)..(centerCx + renderDistance)) {
                    for (cz in (centerCz - renderDistance)..(centerCz + renderDistance)) {
                        var columnNeedsLoad = false
                        for (cy in minChunkY.toLong()..maxChunkY.toLong()) {
                            val packed = canPackChunkKey(cx, cy, cz)
                            val loaded = if (packed) {
                                fastChunks.get(packChunkKey(cx, cy, cz)) != null
                            } else {
                                chunks[ChunkPos(cx, cy, cz)] != null
                            }
                            if (!loaded) {
                                if (!hasVaporized || !vaporizedChunks.contains(ChunkPos(cx, cy, cz))) {
                                    columnNeedsLoad = true
                                    break
                                }
                            }
                        }
                        if (columnNeedsLoad) {
                            val dx = (cx - centerCx).toDouble()
                            val dz = (cz - centerCz).toDouble()
                            missingColsCxScratch[foundMissing] = cx
                            missingColsCzScratch[foundMissing] = cz
                            missingColsDistSqScratch[foundMissing] = dx * dx + dz * dz
                            foundMissing++
                        }
                    }
                }
            }

            if (foundMissing == 0) {
                synchronized(streamControlLock) {
                    if (streamEpoch.get() == currentEpoch) {
                        activeStreamJob?.cancel()
                        activeStreamJob = null
                        isStreamWindowUpToDate = true
                    }
                }
                return null
            }

            // In-place insertion sort on primitive arrays nearest-first (zero Pair/List boxing)
            for (i in 1 until foundMissing) {
                val keyCx = missingColsCxScratch[i]
                val keyCz = missingColsCzScratch[i]
                val keyDist = missingColsDistSqScratch[i]
                var j = i - 1
                while (j >= 0 && missingColsDistSqScratch[j] > keyDist) {
                    missingColsCxScratch[j + 1] = missingColsCxScratch[j]
                    missingColsCzScratch[j + 1] = missingColsCzScratch[j]
                    missingColsDistSqScratch[j + 1] = missingColsDistSqScratch[j]
                    j--
                }
                missingColsCxScratch[j + 1] = keyCx
                missingColsCzScratch[j + 1] = keyCz
                missingColsDistSqScratch[j + 1] = keyDist
            }

            missingCount = foundMissing
            pendingColsCx = missingColsCxScratch.copyOf(missingCount)
            pendingColsCz = missingColsCzScratch.copyOf(missingCount)
        }

        val job = streamScope.launch(ioDispatcher) {
            try {
                for (colIdx in 0 until missingCount) {
                    val cx = pendingColsCx[colIdx]
                    val cz = pendingColsCz[colIdx]
                    if (!isActive || isDestroyed || streamEpoch.get() != currentEpoch) break
                    kotlinx.coroutines.yield()
                    val (activeCenterX, activeCenterZ) = synchronized(streamControlLock) {
                        lastStreamCenterCx to lastStreamCenterCz
                    }
                    if (abs(cx - activeCenterX) > renderDistance ||
                        abs(cz - activeCenterZ) > renderDistance
                    ) {
                        continue
                    }

                    val colGenStartNs = System.nanoTime()
                    val builtColumn = ArrayList<Pair<ChunkPos, Pair<Chunk, List<Entity>>>>(chunksY)
                    val columnChunks = arrayOfNulls<Chunk>(chunksY)
                    var columnContext: WorldGenColumnContext? = null
                    for (cyInt in maxChunkY downTo minChunkY) {
                        if (!isActive || isDestroyed || streamEpoch.get() != currentEpoch) break
                        val cy = cyInt.toLong()
                        val pos = ChunkPos(cx, cy, cz)
                        val skip = synchronized(chunkLock) {
                            val loaded = if (canPackChunkKey(cx, cy, cz)) {
                                fastChunks.get(packChunkKey(cx, cy, cz)) != null
                            } else {
                                chunks[pos] != null
                            }
                            loaded || vaporizedChunks.contains(pos)
                        }
                        if (skip) continue
                        if (columnContext == null && session.worldType == WorldType.DEFAULT) {
                            columnContext = WorldGenColumnContext(seed, cx, cz)
                        }
                        val built = buildOrLoadChunk(pos, columnContext)
                        builtColumn.add(built.first.pos to built)
                        columnChunks[cyInt - minChunkY] = built.first
                    }
                    if (!isActive || isDestroyed || streamEpoch.get() != currentEpoch || builtColumn.isEmpty()) continue

                    // Initialize column lighting top-down BEFORE publishing chunks to GL/render readers
                    for ((_, built) in builtColumn) {
                        if (!isActive || isDestroyed || streamEpoch.get() != currentEpoch) break
                        lightEngine.runEagerWorldgenLighting(built.first, this@World) { lx, ly, lz ->
                            if (lx == cx && lz == cz && ly in minChunkY.toLong()..maxChunkY.toLong()) {
                                columnChunks[(ly - minChunkY.toLong()).toInt()]
                            } else {
                                getChunk(lx, ly, lz)
                            }
                        }
                    }
                    if (!isActive || isDestroyed || streamEpoch.get() != currentEpoch) continue

                    val insertedChunks = ArrayList<Pair<ChunkPos, Chunk>>(builtColumn.size)
                    val entitiesToSpawn = ArrayList<Entity>()
                    synchronized(chunkLock) {
                        val (curCx, curCz) = synchronized(streamControlLock) {
                            lastStreamCenterCx to lastStreamCenterCz
                        }
                        if (!isDestroyed &&
                            streamEpoch.get() == currentEpoch &&
                            abs(cx - curCx) <= renderDistance &&
                            abs(cz - curCz) <= renderDistance
                        ) {
                            for ((pos, built) in builtColumn) {
                                val (chunk, restoredEntities) = built
                                val alreadyLoaded = if (canPackChunkKey(pos.x, pos.y, pos.z)) {
                                    fastChunks.get(packChunkKey(pos.x, pos.y, pos.z)) != null
                                } else {
                                    chunks[pos] != null
                                }
                                if (!alreadyLoaded && !vaporizedChunks.contains(pos)) {
                                    chunks[pos] = chunk
                                    loadedChunkCounter.incrementAndGet()
                                    totalChunksGeneratedCounter.incrementAndGet()
                                    if (canPackChunkKey(pos.x, pos.y, pos.z)) {
                                        fastChunks.put(packChunkKey(pos.x, pos.y, pos.z), chunk)
                                    }
                                    insertedChunks.add(pos to chunk)
                                    asyncGeneratedChunksCount.incrementAndGet()
                                    if (restoredEntities.isNotEmpty()) {
                                        entitiesToSpawn.addAll(restoredEntities)
                                    }
                                }
                            }
                            if (insertedChunks.isNotEmpty()) {
                                chunkTopologyVersion.incrementAndGet()
                            }
                        }
                    }
                    if (insertedChunks.isEmpty()) continue
                    lastChunkGenMs = (System.nanoTime() - colGenStartNs) / 1_000_000f
                    onChunkLoadedListener?.invoke(cx, cz)
                    if (entitiesToSpawn.isEmpty()) {
                        onChunkGeneratedListener?.invoke(cx, cz)
                    }

                    for (entity in entitiesToSpawn) {
                        spawnEntity(entity)
                    }

                    // Mark adjacent loaded non-empty neighbor chunks dirty so cross-chunk faces update cleanly
                    for ((pos, _) in insertedChunks) {
                        val cy = pos.y
                        getChunk(cx - 1L, cy, cz)?.let { if (!it.isEmpty) it.markDirty() }
                        getChunk(cx + 1L, cy, cz)?.let { if (!it.isEmpty) it.markDirty() }
                        getChunk(cx, cy, cz - 1L)?.let { if (!it.isEmpty) it.markDirty() }
                        getChunk(cx, cy, cz + 1L)?.let { if (!it.isEmpty) it.markDirty() }
                    }

                    // Optional experimental off-thread CPU chunk mesh prebuilding (disabled by default via Debug Options)
                    if (meshPrebuilder != null && isActive && !isDestroyed && prebuiltMeshes.size < MAX_PREBUILT_MESHES) {
                        for ((pos, chunk) in insertedChunks) {
                            if (!isActive || isDestroyed || prebuiltMeshes.size >= MAX_PREBUILT_MESHES) break
                            if (!chunk.isEmpty) {
                                val epochBeforeBuild = chunk.meshDirtyEpoch
                                val prebuilt = meshPrebuilder.buildPrebuiltMesh(this@World, chunk)
                                if (!isDestroyed && chunk.meshDirtyEpoch == epochBeforeBuild) {
                                    prebuiltMeshes[pos] = prebuilt
                                }
                            } else {
                                chunk.needsMeshRebuild = false
                            }
                        }
                    }
                }
                synchronized(streamControlLock) {
                    if (isActive && !isDestroyed && streamEpoch.get() == currentEpoch) {
                        isStreamWindowUpToDate = true
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                LOGGER.log(Level.WARNING, "Background chunk streaming caught exception", t)
            }
        }
        synchronized(streamControlLock) {
            if (streamEpoch.get() == currentEpoch && !isDestroyed) {
                activeStreamJob = job
            } else {
                job.cancel()
            }
        }
        return job
    }

    fun shutdownStreaming() {
        synchronized(streamControlLock) {
            streamEpoch.incrementAndGet()
            activeStreamJob?.cancel()
            activeStreamJob = null
            isStreamWindowUpToDate = false
        }
        streamScope.cancel()
    }

    /**
     * Destroys this world session, cancelling background chunk streaming and releasing chunk/entity memory.
     */
    fun destroy() {
        isDestroyed = true
        shutdownStreaming()
        lightEngine.clear()
        clearEntities()
        synchronized(chunkLock) {
            chunks.clear()
            fastChunks.clear()
            loadedChunkCounter.set(0)
            chunkTopologyVersion.incrementAndGet()
        }
        prebuiltMeshes.clear()
        synchronized(streamControlLock) {
            lastStreamCenterCx = Long.MIN_VALUE
            lastStreamCenterCz = Long.MIN_VALUE
        }
    }

    fun getSurfaceHeight(wx: Long, wz: Long): Int {
        if (isInfinite) {
            val cx = wx shr 4
            val cz = wz shr 4
            ensureChunkColumnLoadedSync(cx, cz)
        }
        for (wy in maxPlaceableY.toLong() downTo minY.toLong()) {
            val block = getBlock(wx, wy, wz)
            if (block.isSolid || block.isTransparent) {
                return wy.toInt()
            }
        }
        return minY
    }

    fun getSurfaceHeight(wx: Int, wz: Int): Int = getSurfaceHeight(wx.toLong(), wz.toLong())

    /**
     * Raycasts through the voxel grid from an origin along a direction vector.
     * Returns the hit block and the face normal that was struck.
     */
    fun raycast(
        originX: Double, originY: Double, originZ: Double,
        dirX: Double, dirY: Double, dirZ: Double,
        maxDistance: Double = 25.0,
        previousHit: RaycastHit? = null
    ): RaycastHit? {
        if (dirX == 0.0 && dirY == 0.0 && dirZ == 0.0) return null

        var x = floor(originX).toLong()
        var y = floor(originY).toLong()
        var z = floor(originZ).toLong()

        val stepX = if (dirX > 0.0) 1L else if (dirX < 0.0) -1L else 0L
        val stepY = if (dirY > 0.0) 1L else if (dirY < 0.0) -1L else 0L
        val stepZ = if (dirZ > 0.0) 1L else if (dirZ < 0.0) -1L else 0L

        val tDeltaX = if (stepX != 0L) abs(1.0 / dirX) else Double.MAX_VALUE
        val tDeltaY = if (stepY != 0L) abs(1.0 / dirY) else Double.MAX_VALUE
        val tDeltaZ = if (stepZ != 0L) abs(1.0 / dirZ) else Double.MAX_VALUE

        var tMaxX = when {
            stepX > 0L -> (x + 1.0 - originX) * tDeltaX
            stepX < 0L -> (originX - x.toDouble()) * tDeltaX
            else -> Double.MAX_VALUE
        }
        var tMaxY = when {
            stepY > 0L -> (y + 1.0 - originY) * tDeltaY
            stepY < 0L -> (originY - y.toDouble()) * tDeltaY
            else -> Double.MAX_VALUE
        }
        var tMaxZ = when {
            stepZ > 0L -> (z + 1.0 - originZ) * tDeltaZ
            stepZ < 0L -> (originZ - z.toDouble()) * tDeltaZ
            else -> Double.MAX_VALUE
        }

        var hitFace = Direction.UP
        var distance = 0.0
        var cachedCx = Long.MIN_VALUE
        var cachedCy = Long.MIN_VALUE
        var cachedCz = Long.MIN_VALUE
        var cachedChunk: Chunk? = null

        while (distance <= maxDistance) {
            val block = if (y !in minY.toLong() until maxYExclusive.toLong() ||
                (!isInfinite && (x !in 0L until sizeX.toLong() || z !in 0L until sizeZ.toLong()))
            ) {
                BlockType.AIR
            } else {
                val cx = x shr 4
                val cy = y shr 4
                val cz = z shr 4
                if (cx != cachedCx || cy != cachedCy || cz != cachedCz) {
                    cachedCx = cx
                    cachedCy = cy
                    cachedCz = cz
                    cachedChunk = getChunk(cx, cy, cz)
                }
                cachedChunk?.getBlockUnchecked((x and 15L).toInt(), (y and 15L).toInt(), (z and 15L).toInt())
                    ?: BlockType.AIR
            }
            if (block.isSolid || block.isTransparent) {
                if (previousHit != null &&
                    previousHit.blockPos.x == x &&
                    previousHit.blockPos.y == y &&
                    previousHit.blockPos.z == z &&
                    previousHit.blockType == block &&
                    previousHit.face == hitFace
                ) {
                    return previousHit
                }
                return RaycastHit(
                    blockPos = BlockPos(x, y, z),
                    blockType = block,
                    face = hitFace,
                    distance = distance.toFloat()
                )
            }

            if (tMaxX < tMaxY) {
                if (tMaxX < tMaxZ) {
                    distance = tMaxX
                    x += stepX
                    tMaxX += tDeltaX
                    hitFace = if (stepX > 0L) Direction.WEST else Direction.EAST
                } else {
                    distance = tMaxZ
                    z += stepZ
                    tMaxZ += tDeltaZ
                    hitFace = if (stepZ > 0L) Direction.NORTH else Direction.SOUTH
                }
            } else {
                if (tMaxY < tMaxZ) {
                    distance = tMaxY
                    y += stepY
                    tMaxY += tDeltaY
                    hitFace = if (stepY > 0L) Direction.DOWN else Direction.UP
                } else {
                    distance = tMaxZ
                    z += stepZ
                    tMaxZ += tDeltaZ
                    hitFace = if (stepZ > 0L) Direction.NORTH else Direction.SOUTH
                }
            }
        }
        return null
    }

    /**
     * Registers an entity into the world safely across UI and GL threads. If called while
     * entities are ticking, queues the entity until the end of the current tick.
     */
    fun spawnEntity(entity: Entity) {
        synchronized(entityLock) {
            if (entity.isRemoved) return
            if (entities.any { it === entity } || pendingSpawnEntities.any { it === entity }) return

            if (isTickingEntities) {
                pendingSpawnEntities.add(entity)
            } else {
                entities.add(entity)
                activeEntityCounter.incrementAndGet()
            }
        }
    }

    /**
     * Marks an entity as removed and removes it from active world storage cleanly.
     */
    fun removeEntity(entity: Entity) {
        synchronized(entityLock) {
            entity.isRemoved = true
            if (!isTickingEntities) {
                val before = entities.size
                entities.removeAll { it === entity }
                val removed = before - entities.size
                if (removed > 0) {
                    activeEntityCounter.updateAndGet { (it - removed).coerceAtLeast(0) }
                }
                pendingSpawnEntities.removeAll { it === entity }
            }
        }
    }

    /**
     * Copies current active entities into [dest] under [entityLock] for safe zero-allocation iteration.
     */
    fun copyEntitiesTo(dest: MutableList<Entity>) {
        dest.clear()
        synchronized(entityLock) {
            for (i in 0 until entities.size) {
                dest.add(entities[i])
            }
        }
    }

    /**
     * Appends active non-removed entities within [radius] of `(centerX, centerY, centerZ)` into
     * caller-provided [dest] (clearing [dest] first) with zero list allocations.
     */
    fun getEntitiesInRadius(
        centerX: Double,
        centerY: Double,
        centerZ: Double,
        radius: Double,
        dest: MutableList<Entity>
    ): MutableList<Entity> {
        dest.clear()
        if (radius < 0.0 || !radius.isFinite()) return dest
        val radiusSq = radius * radius
        synchronized(entityLock) {
            for (i in 0 until entities.size) {
                val entity = entities[i]
                if (entity.isRemoved) continue
                val dx = entity.position.x - centerX
                val dy = entity.position.y - centerY
                val dz = entity.position.z - centerZ
                if ((dx * dx + dy * dy + dz * dz) <= radiusSq) {
                    dest.add(entity)
                }
            }
        }
        return dest
    }

    /**
     * Ticks active entities within [activeRadiusBlocks] of `(playerX, playerZ)` cleanly with
     * zero per-frame list allocations, putting distant entities to sleep until the player approaches.
     */
    fun tickEntities(
        deltaTime: Float,
        playerX: Double = Double.NaN,
        playerZ: Double = Double.NaN,
        activeRadiusBlocks: Double = DEFAULT_ENTITY_TICK_RADIUS_BLOCKS
    ) {
        val tickStartNs = System.nanoTime()
        val useDistanceCulling = playerX.isFinite() && playerZ.isFinite() && activeRadiusBlocks > 0.0
        val radiusSq = activeRadiusBlocks * activeRadiusBlocks
        var ticked = 0
        var sleeping = 0

        synchronized(entityLock) {
            isTickingEntities = true
            entityTickScratch.clear()
            for (i in 0 until entities.size) {
                entityTickScratch.add(entities[i])
            }
        }
        try {
            for (i in 0 until entityTickScratch.size) {
                val entity = entityTickScratch[i]
                if (entity.isRemoved) continue

                if (useDistanceCulling) {
                    val dx = entity.position.x - playerX
                    val dz = entity.position.z - playerZ
                    if ((dx * dx + dz * dz) > radiusSq) {
                        entity.isSleeping = true
                        sleeping++
                        continue
                    }
                }

                entity.isSleeping = false
                entity.tick(this, deltaTime)
                ticked++
            }
        } finally {
            entityTickScratch.clear()
            lastTickedEntitiesCount = ticked
            lastSleepingEntitiesCount = sleeping
            lastEntityTickMicros = (System.nanoTime() - tickStartNs) / 1_000L
            synchronized(entityLock) {
                isTickingEntities = false
                for (i in entities.size - 1 downTo 0) {
                    if (entities[i].isRemoved) {
                        entities.removeAt(i)
                        activeEntityCounter.updateAndGet { (it - 1).coerceAtLeast(0) }
                    }
                }
                if (pendingSpawnEntities.isNotEmpty()) {
                    for (i in 0 until pendingSpawnEntities.size) {
                        val pending = pendingSpawnEntities[i]
                        if (!pending.isRemoved) {
                            var duplicate = false
                            for (j in 0 until entities.size) {
                                if (entities[j] === pending) {
                                    duplicate = true
                                    break
                                }
                            }
                            if (!duplicate) {
                                entities.add(pending)
                                activeEntityCounter.incrementAndGet()
                            }
                        }
                    }
                    pendingSpawnEntities.clear()
                }
            }
        }
    }

    /**
     * Clears all tracked and pending entities from the world.
     */
    fun clearEntities() {
        synchronized(entityLock) {
            for (i in 0 until entities.size) {
                entities[i].isRemoved = true
            }
            for (i in 0 until pendingSpawnEntities.size) {
                pendingSpawnEntities[i].isRemoved = true
            }
            if (!isTickingEntities) {
                entities.clear()
                pendingSpawnEntities.clear()
                activeEntityCounter.set(0)
            }
        }
    }

    fun diagnosticsSnapshot(): com.nitrous.tessellate.telemetry.WorldChunkAndEntitySnapshot =
        com.nitrous.tessellate.telemetry.WorldChunkAndEntitySnapshot(
            loadedChunkCount = loadedChunkCounter.get(),
            lastChunkGenMicros = lastChunkGenMicros,
            totalChunksGenerated = totalChunksGeneratedCounter.get(),
            activeEntityCount = activeEntityCounter.get(),
            lastEntityTickMicros = lastEntityTickMicros,
            lastTickedEntities = lastTickedEntitiesCount
        )

    fun getPrebuiltMeshCount(): Int = prebuiltMeshes.size

    /**
     * Merges nearby identical active [com.nitrous.tessellate.entity.ItemDropEntity] drops within
     * 1.5 blocks using capped candidate checks in `:core`.
     */
    fun mergeNearbyItemDrops(minTickCount: Int = 0): ItemDropMerger.MergePassResult {
        return itemDropMerger.mergeNearby(this, minTickCount)
    }

    /**
     * Zero-allocation variant of [mergeNearbyItemDrops] for the per-tick simulation loop;
     * exposes counts via [ItemDropMerger.lastMergedCount] and [ItemDropMerger.lastCandidateChecks].
     */
    fun mergeNearbyItemDropsZeroAlloc(minTickCount: Int = 0): ItemDropMerger {
        itemDropMerger.mergeNearbyCounts(this, minTickCount)
        return itemDropMerger
    }

    companion object {
        private val LOGGER: Logger = Logger.getLogger(World::class.java.name)

        /** Build height & void bounds: -128..511 inclusive = 640 blocks = 40 exact chunk layers. */
        const val WORLD_MIN_Y: Int = -128
        const val WORLD_MAX_Y_EXCLUSIVE: Int = 512
        const val WORLD_MAX_PLACEABLE_Y: Int = 511
        const val WORLD_HEIGHT_BLOCKS: Int = WORLD_MAX_Y_EXCLUSIVE - WORLD_MIN_Y // 640
        const val WORLD_MIN_CHUNK_Y: Int = -8  // -128 shr 4
        const val WORLD_MAX_CHUNK_Y: Int = 31  // 511 shr 4
        const val WORLD_CHUNK_LAYERS: Int = WORLD_MAX_CHUNK_Y - WORLD_MIN_CHUNK_Y + 1 // 40
        const val VOID_DAMAGE_Y: Double = -129.0
        const val VOID_TELEPORT_Y: Double = -131.0

        /** Default distance culling radius for entity ticking: 4 chunks (64 blocks). */
        const val DEFAULT_ENTITY_TICK_RADIUS_BLOCKS: Double = (4 * Chunk.SIZE).toDouble()

        /** Upper bound on unconsumed off-thread CPU chunk meshes held in memory while paused/streaming. */
        const val MAX_PREBUILT_MESHES: Int = 48

        fun chunkEntityPos(entity: Entity, minChunkY: Int, maxChunkY: Int): ChunkPos {
            val cx = floor(entity.position.x).toLong() shr 4
            val cy = (floor(entity.position.y).toLong() shr 4).coerceIn(minChunkY.toLong(), maxChunkY.toLong())
            val cz = floor(entity.position.z).toLong() shr 4
            return ChunkPos(cx, cy, cz)
        }

        fun chunkEntityPos(entity: Entity, chunksY: Int): ChunkPos {
            val minCy = if (chunksY == WORLD_CHUNK_LAYERS) WORLD_MIN_CHUNK_Y else 0
            return chunkEntityPos(entity, minCy, minCy + chunksY.coerceAtLeast(1) - 1)
        }

        @Suppress("NOTHING_TO_INLINE")
        internal inline fun canPackChunkKey(cx: Long, cy: Long, cz: Long): Boolean {
            return cx in -0x8000000L..0x7FFFFFFL &&
                cz in -0x8000000L..0x7FFFFFFL &&
                cy in -128L..127L
        }

        @Suppress("NOTHING_TO_INLINE")
        internal inline fun packChunkKey(cx: Long, cy: Long, cz: Long): Long {
            // 28 bits signed cx (+-134M chunks), 28 bits signed cz, 8 bits signed cy (-128..127)
            return ((cx and 0xFFFFFFFL) shl 36) or
                ((cz and 0xFFFFFFFL) shl 8) or
                (cy and 0xFFL)
        }
    }
}

/**
 * Zero-allocation open-addressed primitive `Long -> Chunk` lookup table using backward-shift deletion.
 */
internal class ChunkFastMap(initialCapacity: Int = 1024) {
    private var capacity = initialCapacity.coerceAtLeast(16)
    private var mask = capacity - 1
    private var keys = LongArray(capacity)
    private var values = arrayOfNulls<Chunk>(capacity)
    private var count = 0

    private fun mix(key: Long): Int {
        var h = key * -7046029254386353131L
        h = h xor (h ushr 32)
        return h.toInt() and mask
    }

    fun get(key: Long): Chunk? {
        var slot = mix(key)
        var probes = 0
        while (probes < capacity) {
            val v = values[slot] ?: return null
            if (keys[slot] == key) return v
            slot = (slot + 1) and mask
            probes++
        }
        return null
    }

    fun put(key: Long, chunk: Chunk) {
        if ((count + 1) * 2 >= capacity) {
            rehash(capacity * 2)
        }
        var slot = mix(key)
        var probes = 0
        while (probes < capacity) {
            val existing = values[slot]
            if (existing == null) {
                keys[slot] = key
                values[slot] = chunk
                count++
                return
            }
            if (keys[slot] == key) {
                values[slot] = chunk
                return
            }
            slot = (slot + 1) and mask
            probes++
        }
        rehash(capacity * 2)
        val fallbackSlot = mix(key)
        keys[fallbackSlot] = key
        values[fallbackSlot] = chunk
        count++
    }

    fun remove(key: Long): Chunk? {
        var slot = mix(key)
        var probes = 0
        while (probes < capacity) {
            val existing = values[slot] ?: return null
            if (keys[slot] == key) {
                count--
                var hole = slot
                var next = (hole + 1) and mask
                var shifts = 0
                while (values[next] != null && shifts < capacity) {
                    val ideal = mix(keys[next])
                    val distFromIdealToNext = (next - ideal) and mask
                    val distFromIdealToHole = (hole - ideal) and mask
                    if (distFromIdealToHole < distFromIdealToNext) {
                        keys[hole] = keys[next]
                        values[hole] = values[next]
                        hole = next
                    }
                    next = (next + 1) and mask
                    shifts++
                }
                values[hole] = null
                keys[hole] = 0L
                return existing
            }
            slot = (slot + 1) and mask
            probes++
        }
        return null
    }

    fun clear() {
        values.fill(null)
        keys.fill(0L)
        count = 0
    }

    private fun rehash(newCapacity: Int) {
        val oldKeys = keys
        val oldValues = values
        capacity = newCapacity
        mask = capacity - 1
        keys = LongArray(capacity)
        values = arrayOfNulls(capacity)
        count = 0
        for (i in oldValues.indices) {
            val v = oldValues[i]
            if (v != null) {
                put(oldKeys[i], v)
            }
        }
    }
}

data class RaycastHit(
    val blockPos: BlockPos,
    val blockType: BlockType,
    val face: Direction,
    val distance: Float
)
