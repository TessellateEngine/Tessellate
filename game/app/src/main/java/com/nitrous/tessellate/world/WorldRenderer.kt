package com.nitrous.tessellate.world

import android.opengl.GLES30
import android.util.Log
import com.nitrous.tessellate.entity.Entity
import com.nitrous.tessellate.graphics.Frustum
import com.nitrous.tessellate.graphics.GlConstants
import com.nitrous.tessellate.graphics.GlesGraphicsBackend
import com.nitrous.tessellate.graphics.GraphicsBackend
import com.nitrous.tessellate.graphics.Shader
import com.nitrous.tessellate.math.Matrix4
import com.nitrous.tessellate.optimization.ConservativeOcclusionCuller
import com.nitrous.tessellate.optimization.HiZDepthPyramid
import com.nitrous.tessellate.optimization.OcclusionMode
import com.nitrous.tessellate.optimization.ScreenSpaceBounds
import com.nitrous.tessellate.player.Player
import com.nitrous.tessellate.texture.TexturePipeline
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

enum class ChunkRenderPass {
    OPAQUE,
    CUTOUT,
    TRANSPARENT
}

/**
 * Manages chunk GPU meshes, frustum culling, empty-chunk skipping, front-to-back opaque &
 * cutout passes, back-to-front transparent pass, block outline highlights, entity hitboxes,
 * safe GPU resource flushing, and 12-byte packed vertex rendering.
 */
class WorldRenderer(
    initialWorld: World,
    private val graphicsBackend: GraphicsBackend = GlesGraphicsBackend()
) {
    @Volatile
    var world: World = initialWorld
        private set

    @Volatile
    var showHitboxes: Boolean = false

    @Volatile
    var occlusionCuller: ConservativeOcclusionCuller? = null

    @Volatile
    var occlusionCulledChunksCount: Int = 0
        private set

    @Volatile
    private var pendingGpuFlush: Boolean = false

    val gpuFlushCount = AtomicInteger(0)

    val nativeBufferPool = NativeBufferPool(
        onWarning = { msg -> Log.w("Tessellate.NativePool", msg) }
    )
    val parallelMesher = ParallelChunkMesher()
    val skyboxAndFogRenderer = SkyboxAndFogRenderer(graphicsBackend)
    val cloudSystem = CloudSystem(graphicsBackend)
    val lodRegenerationQueue = LodRegenerationQueue()
    val distantLodRenderer = DistantLodRenderer(graphicsBackend, lodRegenerationQueue)
    private val lodChunkScratch = ArrayList<Chunk>(64)
    private val loadedChunkPosScratch = HashSet<ChunkPos>(64)

    // TDD-035.6 Distant View runtime config
    @Volatile var distanceFogEnabled: Boolean = true
    @Volatile var distantViewEnabled: Boolean = true
    @Volatile var distantViewDistanceChunks: Int = 64
    @Volatile var layer2DistanceChunks: Int = 12
    @Volatile var layer3DistanceChunks: Int = 24
    @Volatile var farplaneMode: FarplaneMode = FarplaneMode.DYNAMIC
    @Volatile var layer2EntitiesEnabled: Boolean = false
    @Volatile var layer3EntityPolicy: Layer3EntityPolicy = Layer3EntityPolicy.NONE
    @Volatile var layer3Style: Layer3Style = Layer3Style.DOWNSAMPLED_TEXTURE
    @Volatile var leavesQualityMode: LeavesQualityMode = LeavesQualityMode.DEFAULT
        set(value) {
            field = value
            parallelMesher.leavesQualityMode = value
        }
    @Volatile var smoothLightingConfig: SmoothLightingConfig = SmoothLightingConfig()
        set(value) {
            field = value
            parallelMesher.smoothLightingConfig = value
        }
    @Volatile var ambientOcclusionEnabled: Boolean = true
        set(value) {
            field = value
            parallelMesher.ambientOcclusionEnabled = value
        }
    @Volatile var layer2LightSource: Layer2LightSource = Layer2LightSource.CHUNK_DATA
    @Volatile var fpsEstimate: Int = 60
        set(value) {
            field = value
            parallelMesher.fpsEstimate = value
        }
    @Volatile var lodBias: Float = 0.0f
    @Volatile var lodRotEnabled: Boolean = false
    @Volatile var timeOfDayNormalized: Float = 0.25f

    @Volatile
    var lastLayer1Count: Int = 0
        private set
    @Volatile
    var lastLayer2Count: Int = 0
        private set
    @Volatile
    var lastLayer3Count: Int = 0
        private set
    @Volatile
    var lastLayer2DrawCount: Int = 0
        private set
    @Volatile
    var lastLayer2LightModeApplied: Int = 1
        private set

    @Volatile
    var parallelMeshingEnabled: Boolean = false
        set(value) {
            field = value
            if (!value) {
                parallelMesher.clearPending()
            }
        }

    var useNativeMemoryPooling: Boolean
        get() = nativeBufferPool.isEnabled
        set(value) {
            nativeBufferPool.setEnabled(value)
        }

    // TDD-034b Section 2.1: gated OFF by default until benchmark confirmation
    @Volatile
    var subDataUploadEnabled: Boolean = false
        set(value) {
            field = value
            synchronized(meshSwapLock) {
                for (i in 0 until chunkMeshes.size) {
                    chunkMeshes[i].subDataUploadEnabled = value
                }
            }
        }

    private val meshSwapLock = Any()
    private val meshUpdateLock = Any()
    private val chunkMeshMap = LinkedHashMap<ChunkPos, ChunkMesh>()
    private val chunkMeshes = mutableListOf<ChunkMesh>()
    private val nonEmptyChunkMeshes = ArrayList<ChunkMesh>(128)
    private var nonEmptyListDirty: Boolean = true
    private val visibleChunkMeshes = mutableListOf<ChunkMesh>()
    private val renderVisibleScratch = mutableListOf<ChunkMesh>()
    private val pendingReleaseMeshes = mutableListOf<ChunkMesh>()
    private val pendingReleaseScratch = ArrayList<ChunkMesh>(32)
    private val dirtyQueueScratch = mutableListOf<ChunkMesh>()
    private var syncedWorldRef: World? = null
    private var syncedTopologyVersion: Long = -1L
    private val frustum = Frustum()
    private var opaqueShader: Shader? = null
    private var cutoutShader: Shader? = null
    private var transparentShader: Shader? = null
    private var highlightShader: Shader? = null
    private var highlightVaoId: Int = 0
    private var highlightVboId: Int = 0
    val isHighlightReady: Boolean
        get() = highlightVaoId != 0 && highlightVboId != 0 && (highlightShader?.programId ?: 0) != 0

    var shaderSourceLoader: ((String) -> String?)? = null

    var lastVertexShaderSource: String = CHUNK_VERTEX_SHADER_SOURCE
        private set
    var lastOpaqueFragmentShaderSource: String = OPAQUE_FRAGMENT_SHADER_SOURCE
        private set
    var lastCutoutFragmentShaderSource: String = CUTOUT_FRAGMENT_SHADER_SOURCE
        private set
    var lastTransparentFragmentShaderSource: String = TRANSPARENT_FRAGMENT_SHADER_SOURCE
        private set
    var lastFragmentShaderSource: String = OPAQUE_FRAGMENT_SHADER_SOURCE
        private set

    private val renderPassOrderScratch = ArrayList<ChunkRenderPass>(3)
    val lastRenderPassOrder: List<ChunkRenderPass>
        get() = renderPassOrderScratch

    private val modelMatrix = Matrix4.create()
    private val mvpMatrix = Matrix4.create()
    private val tileRectsScratch = FloatArray(TexturePipeline.MAX_ATLAS_TILES * 4)

    // Lazy low-res RGBA8-packed depth pyramid for ConservativeOcclusionCuller (allocated only when enabled)
    private var occlusionShader: Shader? = null
    private var occlusionFboId: Int = 0
    private var occlusionColorTexId: Int = 0
    private var occlusionDepthRboId: Int = 0
    private var occlusionPyramid: HiZDepthPyramid? = null
    private var occlusionReadBuffer: ByteBuffer? = null
    private var occlusionDepthFloats: FloatArray? = null
    private var occlusionPyramidValid: Boolean = false
    private var occlusionInitFailed: Boolean = false
    private val occlusionViewportScratch = IntArray(4)
    private val occlusionPrevFboScratch = IntArray(1)
    private val occlusionPrevClearColorScratch = FloatArray(4)

    var totalRenderedFaces: Int = 0
        private set
    var totalCulledFaces: Int = 0
        private set
    var visibleChunksCount: Int = 0
        private set
    var frustumCulledChunksCount: Int = 0
        private set
    var emptySkippedChunksCount: Int = 0
        private set
    @Volatile
    var lastFrameAtlasBindCount: Int = 0
        private set
    @Volatile
    var lastRenderedChunksCount: Int = 0
        private set

    fun getChunkMeshes(): List<ChunkMesh> = synchronized(meshSwapLock) { chunkMeshes.toList() }

    val loadedMeshCount: Int
        get() = synchronized(meshSwapLock) { chunkMeshes.size }

    val nonEmptyMeshCount: Int
        get() = synchronized(meshSwapLock) {
            if (nonEmptyListDirty) rebuildNonEmptyListLocked()
            nonEmptyChunkMeshes.size
        }

    private fun rebuildNonEmptyListLocked() {
        nonEmptyChunkMeshes.clear()
        for (i in 0 until chunkMeshes.size) {
            val m = chunkMeshes[i]
            if (!m.chunk.isEmpty || (m.rebuildCount > 0 && m.indexCount > 0)) {
                nonEmptyChunkMeshes.add(m)
            }
        }
        nonEmptyListDirty = false
    }

    /**
     * Thread-safe deferred request to flush and rebuild chunk GPU buffers at the next safe
     * GL-thread frame boundary, without destroying resources currently in use mid-draw.
     */
    fun requestSafeGpuFlush() {
        pendingGpuFlush = true
    }

    fun isGpuFlushPending(): Boolean = pendingGpuFlush

    fun processPendingGpuFlushIfSafe(
        texturePipeline: TexturePipeline? = null,
        isGlThread: Boolean = true
    ): Boolean {
        if (!pendingGpuFlush) return false
        pendingGpuFlush = false

        synchronized(meshSwapLock) {
            if (isGlThread) {
                for (mesh in pendingReleaseMeshes) {
                    mesh.release()
                }
                pendingReleaseMeshes.clear()
                for (mesh in chunkMeshes) {
                    mesh.release()
                    if (!mesh.chunk.isEmpty) {
                        mesh.chunk.markDirty()
                    }
                }
            } else {
                for (mesh in chunkMeshes) {
                    if (!mesh.chunk.isEmpty) {
                        mesh.chunk.markDirty()
                    }
                }
            }
        }
        if (isGlThread) {
            texturePipeline?.reloadAll()
        }
        gpuFlushCount.incrementAndGet()
        return true
    }

    init {
        syncWithWorld(initGlBuffers = false)
    }

    /**
     * Replaces the active [World] safely from any thread, deferring GPU buffer deletion
     * to the GL thread on the next [updateMeshes] or [release] call.
     */
    fun replaceWorld(newWorld: World) {
        synchronized(meshSwapLock) {
            pendingReleaseMeshes.addAll(chunkMeshes)
            chunkMeshMap.clear()
            chunkMeshes.clear()
            nonEmptyChunkMeshes.clear()
            nonEmptyListDirty = true
            visibleChunkMeshes.clear()
            syncedWorldRef = null
            syncedTopologyVersion = -1L
            world = newWorld
        }
        parallelMesher.clearPending()
        syncWithWorld(initGlBuffers = false)
    }

    fun syncWithWorld(initGlBuffers: Boolean = false) {
        val currentWorld = world
        val currentVersion = currentWorld.chunkTopologyVersion.get()
        if (!initGlBuffers && syncedWorldRef === currentWorld && syncedTopologyVersion == currentVersion) {
            return
        }

        val loadedChunks = ArrayList<Chunk>()
        currentWorld.copyAllChunksTo(loadedChunks)
        val activePositions = HashSet<ChunkPos>(loadedChunks.size * 2 + 1)

        synchronized(meshSwapLock) {
            if (world !== currentWorld) {
                return
            }
            var changed = false

            for (i in 0 until loadedChunks.size) {
                val c = loadedChunks[i]
                val pos = c.pos
                activePositions.add(pos)
                val existing = chunkMeshMap[pos]
                if (existing == null || existing.chunk !== c) {
                    existing?.let {
                        if (initGlBuffers) it.release() else pendingReleaseMeshes.add(it)
                    }
                    val prebuilt = currentWorld.consumePrebuiltMesh(pos) as? ChunkMesh
                    val mesh = if (prebuilt != null && prebuilt.chunk === c) {
                        prebuilt.also { it.graphicsBackend = graphicsBackend }
                    } else {
                        ChunkMesh(c, graphicsBackend)
                    }
                    if (initGlBuffers && mesh.indexCount > 0) {
                        mesh.initGl()
                    }
                    chunkMeshMap[pos] = mesh
                    changed = true
                }
            }

            val iterator = chunkMeshMap.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (!activePositions.contains(entry.key)) {
                    if (initGlBuffers) {
                        entry.value.release()
                    } else {
                        pendingReleaseMeshes.add(entry.value)
                    }
                    iterator.remove()
                    changed = true
                }
            }

            if (changed) {
                chunkMeshes.clear()
                chunkMeshes.addAll(chunkMeshMap.values)
                nonEmptyListDirty = true
            }
            syncedWorldRef = currentWorld
            syncedTopologyVersion = currentVersion
        }
    }

    fun initGl() {
        releaseWorldShadersAndHighlight()
        syncedWorldRef = null
        syncedTopologyVersion = -1L
        syncWithWorld(initGlBuffers = false)

        val vertexSource = CHUNK_VERTEX_SHADER_SOURCE
        val opaqueFragmentSource = shaderSourceLoader?.invoke("shaders/opaque.frag")
            ?.takeIf { it.isNotBlank() } ?: OPAQUE_FRAGMENT_SHADER_SOURCE
        val cutoutFragmentSource = shaderSourceLoader?.invoke("shaders/cutout.frag")
            ?.takeIf { it.isNotBlank() } ?: CUTOUT_FRAGMENT_SHADER_SOURCE
        val transparentFragmentSource = shaderSourceLoader?.invoke("shaders/transparent.frag")
            ?.takeIf { it.isNotBlank() } ?: TRANSPARENT_FRAGMENT_SHADER_SOURCE

        lastVertexShaderSource = vertexSource
        lastOpaqueFragmentShaderSource = opaqueFragmentSource
        lastCutoutFragmentShaderSource = cutoutFragmentSource
        lastTransparentFragmentShaderSource = transparentFragmentSource
        lastFragmentShaderSource = opaqueFragmentSource

        skyboxAndFogRenderer.initGl()
        cloudSystem.initGl()
        distantLodRenderer.initGl(skyboxAndFogRenderer.clipDistanceSupported)
        opaqueShader = Shader(vertexSource, opaqueFragmentSource, graphicsBackend).apply {
            compile()
        }
        cutoutShader = Shader(vertexSource, cutoutFragmentSource, graphicsBackend).apply {
            compile()
        }
        transparentShader = Shader(vertexSource, transparentFragmentSource, graphicsBackend).apply {
            compile()
        }

        initHighlightGl()

        synchronized(meshSwapLock) {
            for (i in 0 until chunkMeshes.size) {
                val mesh = chunkMeshes[i]
                if (mesh.indexCount > 0) {
                    mesh.initGl()
                }
            }
        }
    }

    private fun initHighlightGl() {
        val vao = graphicsBackend.createVertexArray()
        val vbo = graphicsBackend.createBuffer()
        if (vao == 0 || vbo == 0) {
            Log.e("Tessellate.WorldRenderer", "Highlight VAO/VBO creation failed (vao=$vao, vbo=$vbo)")
            if (vao != 0) graphicsBackend.deleteVertexArray(vao)
            if (vbo != 0) graphicsBackend.deleteBuffer(vbo)
            highlightVaoId = 0
            highlightVboId = 0
            return
        }

        highlightVaoId = vao
        highlightVboId = vbo

        val lines = floatArrayOf(
            0f, 0f, 0f,  1f, 0f, 0f,
            1f, 0f, 0f,  1f, 0f, 1f,
            1f, 0f, 1f,  0f, 0f, 1f,
            0f, 0f, 1f,  0f, 0f, 0f,
            0f, 1f, 0f,  1f, 1f, 0f,
            1f, 1f, 0f,  1f, 1f, 1f,
            1f, 1f, 1f,  0f, 1f, 1f,
            0f, 1f, 1f,  0f, 1f, 0f,
            0f, 0f, 0f,  0f, 1f, 0f,
            1f, 0f, 0f,  1f, 1f, 0f,
            1f, 0f, 1f,  1f, 1f, 1f,
            0f, 0f, 1f,  0f, 1f, 1f
        )

        val buffer = java.nio.ByteBuffer.allocateDirect(lines.size * 4)
            .order(java.nio.ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(lines)
                position(0)
            }

        graphicsBackend.bindVertexArray(highlightVaoId)
        graphicsBackend.bindBuffer(GlConstants.GL_ARRAY_BUFFER, highlightVboId)
        graphicsBackend.uploadBuffer(GlConstants.GL_ARRAY_BUFFER, buffer, GlConstants.GL_STATIC_DRAW)

        graphicsBackend.enableVertexAttribArray(0)
        graphicsBackend.vertexAttribPointer(0, 3, GlConstants.GL_FLOAT, false, 3 * 4, 0)

        graphicsBackend.bindVertexArray(0)
        graphicsBackend.bindBuffer(GlConstants.GL_ARRAY_BUFFER, 0)

        val highlightVs = """
            #version 310 es
            layout (location = 0) in vec3 aPosition;
            uniform mat4 uMVPMatrix;
            void main() {
                gl_Position = uMVPMatrix * vec4(aPosition, 1.0);
            }
        """.trimIndent()

        val highlightFs = """
            #version 310 es
            precision mediump float;
            uniform vec4 uColor;
            out vec4 fragColor;
            void main() {
                fragColor = uColor;
            }
        """.trimIndent()

        val compiled = Shader(highlightVs, highlightFs, graphicsBackend).apply {
            compile()
        }
        if (compiled.programId == 0) {
            Log.e("Tessellate.WorldRenderer", "Highlight shader compilation failed; cleaning up highlight VAO/VBO")
            compiled.release()
            graphicsBackend.deleteVertexArray(highlightVaoId)
            graphicsBackend.deleteBuffer(highlightVboId)
            highlightVaoId = 0
            highlightVboId = 0
            highlightShader = null
            return
        }
        highlightShader = compiled
    }

    /**
     * Syncs chunk meshes with dynamically streamed chunks and updates dirty/pending GPU meshes.
     * Uses allocation-free in-place insertion sorting near ([focusX], [focusZ]).
     */
    fun updateMeshes(
        texturePipeline: TexturePipeline,
        uploadToGpu: Boolean = true,
        focusX: Double = 0.0,
        focusZ: Double = 0.0,
        currentFrameIndex: Long = 0L
    ) {
        if (uploadToGpu) {
            processPendingGpuFlushIfSafe(texturePipeline, isGlThread = true)
            var releaseCount = 0
            synchronized(meshSwapLock) {
                if (pendingReleaseMeshes.isNotEmpty()) {
                    pendingReleaseScratch.clear()
                    pendingReleaseScratch.addAll(pendingReleaseMeshes)
                    pendingReleaseMeshes.clear()
                    releaseCount = pendingReleaseScratch.size
                }
            }
            if (releaseCount > 0) {
                for (i in 0 until releaseCount) {
                    pendingReleaseScratch[i].release()
                }
                pendingReleaseScratch.clear()
            }
        }

        val currentWorld = world
        val prevTopology = syncedTopologyVersion
        syncWithWorld(initGlBuffers = false)
        val topologyChanged = prevTopology != syncedTopologyVersion

        val maxCount = if (uploadToGpu) MAX_MESH_UPLOADS_PER_FRAME else Int.MAX_VALUE
        val startNs = if (uploadToGpu) System.nanoTime() else 0L
        var processed = 0
        var anyUpdated = false

        // Drain completed raw FloatArray meshes built by :core workers and upload them on the GL thread
        if (uploadToGpu) {
            while (processed < maxCount) {
                val elapsed = System.nanoTime() - startNs
                if (processed > 0 && elapsed >= MAX_MESH_BUDGET_NS) {
                    break
                }
                if (elapsed >= MAX_DRAIN_BUDGET_NS) {
                    break
                }
                val finishedOutput = parallelMesher.pollCompletedMesh() ?: break
                val finishedChunk = finishedOutput.chunk
                val pos = finishedChunk.pos
                val activeMesh = synchronized(meshSwapLock) { chunkMeshMap[pos] }
                if (!currentWorld.isDestroyed &&
                    activeMesh != null &&
                    activeMesh.chunk === finishedChunk &&
                    !finishedChunk.needsMeshRebuild &&
                    finishedChunk.meshDirtyEpoch == finishedOutput.dirtyEpoch
                ) {
                    activeMesh.applyMeshOutput(finishedOutput, texturePipeline)
                    if (activeMesh.hasPendingGpuUpload) {
                        activeMesh.uploadCpuMeshToGpu(nativeBufferPool, currentFrameIndex)
                    }
                    anyUpdated = true
                    processed++
                }
            }
        }

        if (currentWorld.isDestroyed) {
            return
        }

        synchronized(meshUpdateLock) {
            dirtyQueueScratch.clear()
            synchronized(meshSwapLock) {
                for (i in 0 until chunkMeshes.size) {
                    val mesh = chunkMeshes[i]
                    val prebuiltAvailable = mesh.rebuildCount == 0 && !mesh.chunk.isEmpty
                    if (mesh.chunk.needsMeshRebuild || (uploadToGpu && mesh.hasPendingGpuUpload) || prebuiltAvailable) {
                        val dx = mesh.centerX - focusX
                        val dz = mesh.centerZ - focusZ
                        mesh.sortDistSq = dx * dx + dz * dz
                        dirtyQueueScratch.add(mesh)
                    }
                }
            }

            if (dirtyQueueScratch.isEmpty() && !topologyChanged && !anyUpdated) {
                updateDistantLods(currentWorld, focusX, focusZ, uploadToGpu)
                return
            }

            if (uploadToGpu && dirtyQueueScratch.size > 1) {
                sortMeshesAscendingByDistSq(dirtyQueueScratch)
            }

            try {
                var submittedThisFrame = 0
                for (i in 0 until dirtyQueueScratch.size) {
                    if (currentWorld.isDestroyed || processed >= maxCount) break
                    val elapsed = System.nanoTime() - startNs
                    if (uploadToGpu && (processed > 0 || submittedThisFrame >= MAX_SUBMISSIONS_PER_FRAME) && elapsed >= MAX_MESH_BUDGET_NS) {
                        break
                    }

                    var mesh = dirtyQueueScratch[i]
                    val c = mesh.chunk
                    val pos = c.pos

                    val prebuilt = currentWorld.consumePrebuiltMesh(pos) as? ChunkMesh
                    if (prebuilt != null && prebuilt.chunk === c && prebuilt.rebuildCount > 0 && !c.needsMeshRebuild) {
                        prebuilt.graphicsBackend = graphicsBackend
                        synchronized(meshSwapLock) {
                            val currentInMap = chunkMeshMap[pos]
                            if (currentInMap === mesh) {
                                chunkMeshMap[pos] = prebuilt
                                val idx = chunkMeshes.indexOf(mesh)
                                if (idx >= 0) {
                                    chunkMeshes[idx] = prebuilt
                                }
                                if (uploadToGpu) {
                                    pendingReleaseMeshes.add(mesh)
                                }
                                mesh = prebuilt
                            }
                        }
                    }

                    if (c.needsMeshRebuild) {
                        if (uploadToGpu && parallelMeshingEnabled) {
                            parallelMesher.leavesQualityMode = leavesQualityMode
                            parallelMesher.smoothLightingConfig = smoothLightingConfig
                            parallelMesher.ambientOcclusionEnabled = ambientOcclusionEnabled
                            parallelMesher.fpsEstimate = fpsEstimate
                            if (parallelMesher.canAcceptJob() && submittedThisFrame < MAX_SUBMISSIONS_PER_FRAME) {
                                if (parallelMesher.submitDirtyChunk(
                                    chunk = c,
                                    world = currentWorld,
                                    tileResolver = texturePipeline,
                                    forceRebuild = (mesh.rebuildCount == 0)
                                )) {
                                    submittedThisFrame++
                                }
                            }
                        } else if (uploadToGpu) {
                            mesh.buildMesh(
                                world = currentWorld,
                                texturePipeline = texturePipeline,
                                bufferPool = nativeBufferPool,
                                currentFrameIndex = currentFrameIndex,
                                leavesQualityMode = leavesQualityMode,
                                smoothLightingConfig = smoothLightingConfig,
                                ambientOcclusionEnabled = ambientOcclusionEnabled,
                                fpsEstimate = fpsEstimate
                            )
                            anyUpdated = true
                            if (!c.isEmpty || mesh.generatedFacesCount > 0) {
                                processed++
                            }
                        } else {
                            mesh.generateMeshData(
                                world = currentWorld,
                                texturePipeline = texturePipeline,
                                leavesQualityMode = leavesQualityMode,
                                smoothLightingConfig = smoothLightingConfig,
                                ambientOcclusionEnabled = ambientOcclusionEnabled,
                                fpsEstimate = fpsEstimate
                            )
                            anyUpdated = true
                            if (!c.isEmpty || mesh.generatedFacesCount > 0) {
                                processed++
                            }
                        }
                    } else if (uploadToGpu && mesh.hasPendingGpuUpload) {
                        mesh.uploadCpuMeshToGpu(nativeBufferPool, currentFrameIndex)
                        anyUpdated = true
                        processed++
                    }
                }
            } finally {
                dirtyQueueScratch.clear()
            }
        }

        if (anyUpdated || topologyChanged) {
            var rendered = 0
            var culled = 0
            synchronized(meshSwapLock) {
                rebuildNonEmptyListLocked()
                for (i in 0 until nonEmptyChunkMeshes.size) {
                    val m = nonEmptyChunkMeshes[i]
                    rendered += m.generatedFacesCount
                    culled += m.culledFacesCount
                }
            }
            totalRenderedFaces = rendered
            totalCulledFaces = culled
        }

        updateDistantLods(currentWorld, focusX, focusZ, uploadToGpu)
    }

    private fun updateDistantLods(
        currentWorld: World,
        focusX: Double,
        focusZ: Double,
        uploadToGpu: Boolean
    ) {
        // Keep Layer 3 LOD cache synchronized with loaded chunks (bounded per update)
        if (!distantViewEnabled || currentWorld.isDestroyed) return
        lodChunkScratch.clear()
        synchronized(meshSwapLock) {
            for (i in 0 until chunkMeshes.size) {
                lodChunkScratch.add(chunkMeshes[i].chunk)
            }
        }
        val thresholds = DistantViewDistances.effectiveLayerThresholdsBlocks(
            renderDistanceChunks = currentWorld.renderDistance.coerceAtLeast(1),
            layer2DistanceChunks = layer2DistanceChunks,
            layer3DistanceChunks = layer3DistanceChunks,
            distantViewDistanceChunks = distantViewDistanceChunks,
            lodRotEnabled = lodRotEnabled
        )
        distantLodRenderer.updateFromWorld(
            world = currentWorld,
            loadedChunks = lodChunkScratch,
            focusX = focusX,
            focusZ = focusZ,
            layer2EndBlocks = thresholds.layer2EndBlocks,
            distantViewEndBlocks = thresholds.layer3EndBlocks,
            distantViewEnabled = distantViewEnabled,
            uploadToGpu = uploadToGpu
        )
        lodChunkScratch.clear()
    }

    /**
     * Extracts the 6 frustum planes from [viewProjectionMatrix], skips empty chunks early, and filters
     * [chunkMeshes] to only those whose world-space [ChunkMesh.worldBounds] intersects the frustum.
     */
    private fun updateVisibleChunks(
        viewProjectionMatrix: FloatArray,
        cameraX: Double = 0.0,
        cameraY: Double = 0.0,
        cameraZ: Double = 0.0,
        sortByDistance: Boolean = false,
        outList: MutableList<ChunkMesh> = visibleChunkMeshes
    ) {
        frustum.extractPlanes(viewProjectionMatrix)
        var totalChunks = 0
        var emptySkipped = 0
        var frustumCulled = 0

        synchronized(meshSwapLock) {
            outList.clear()
            totalChunks = chunkMeshes.size
            if (nonEmptyListDirty) {
                rebuildNonEmptyListLocked()
            }
            val candidateCount = nonEmptyChunkMeshes.size
            emptySkipped = (totalChunks - candidateCount).coerceAtLeast(0)
            for (i in 0 until candidateCount) {
                val mesh = nonEmptyChunkMeshes[i]
                // Skip chunks still gated by eager worldgen lighting or atomic structoid commits (TDD-035c)
                if (!mesh.chunk.isGenerationCompleteAndVisible) {
                    continue
                }
                // Skip cleanly rebuilt zero-index chunks before frustum tests
                if (mesh.chunk.isEmpty || (mesh.rebuildCount > 0 && mesh.indexCount <= 0)) {
                    emptySkipped++
                    continue
                }
                // TODO(TDD-035.4 #8): Frustum.intersectsAabbBatch kernel exists in :core + simd_jni.cpp,
                // intentionally unwired here behind SimdPath.BATCHED_FRUSTUM_TESTS pending a SoA copy
                // benchmark proving a win under meshSwapLock over this per-chunk loop.
                if (frustum.intersectsRelativeAabb(mesh.worldBounds, cameraX, cameraY, cameraZ)) {
                    if (sortByDistance) {
                        val dx = mesh.centerX - cameraX
                        val dy = mesh.centerY - cameraY
                        val dz = mesh.centerZ - cameraZ
                        mesh.sortDistSq = dx * dx + dy * dy + dz * dz
                    }
                    outList.add(mesh)
                } else {
                    frustumCulled++
                }
            }
        }

        if (sortByDistance && outList.size > 1) {
            sortMeshesAscendingByDistSq(outList)
        }

        visibleChunksCount = outList.size
        emptySkippedChunksCount = emptySkipped
        frustumCulledChunksCount = frustumCulled
    }

    /**
     * Computes and returns a snapshot list of frustum-visible chunk meshes for [viewProjectionMatrix],
     * sorted front-to-back relative to ([cameraX], [cameraY], [cameraZ]).
     */
    fun computeVisibleChunks(
        viewProjectionMatrix: FloatArray,
        cameraX: Double = 0.0,
        cameraY: Double = 0.0,
        cameraZ: Double = 0.0,
        sortFrontToBack: Boolean = true
    ): List<ChunkMesh> {
        updateVisibleChunks(
            viewProjectionMatrix = viewProjectionMatrix,
            cameraX = cameraX,
            cameraY = cameraY,
            cameraZ = cameraZ,
            sortByDistance = sortFrontToBack,
            outList = visibleChunkMeshes
        )
        return synchronized(meshSwapLock) { visibleChunkMeshes.toList() }
    }

    /**
     * Renders frustum-visible non-empty chunk meshes in strict Early-Z order:
     * - Pass 1 (Opaque): front-to-back with `opaque.frag` (`layout(early_fragment_tests) in;`, no `discard`).
     * - Pass 2 (Cutout): front-to-back with `cutout.frag` (alpha `discard` for leaves, glass, cross-models).
     * - Pass 3 (Transparent): back-to-front via reverse iteration with `transparent.frag` (alpha blending, depth mask off).
     */
    fun render(
        viewProjectionMatrix: FloatArray,
        texturePipeline: TexturePipeline,
        targetHit: RaycastHit?,
        cameraX: Double = 0.0,
        cameraY: Double = 0.0,
        cameraZ: Double = 0.0
    ) {
        lastFrameAtlasBindCount = 0
        lastRenderedChunksCount = 0
        renderPassOrderScratch.clear()
        updateVisibleChunks(
            viewProjectionMatrix = viewProjectionMatrix,
            cameraX = cameraX,
            cameraY = cameraY,
            cameraZ = cameraZ,
            sortByDistance = true,
            outList = renderVisibleScratch
        )
        val visibleChunks = renderVisibleScratch

        val oShader = opaqueShader ?: return
        val cShader = cutoutShader ?: return
        val tShader = transparentShader ?: return
        if (oShader.programId == 0 || cShader.programId == 0 || tShader.programId == 0) return
        val atlasHandle = texturePipeline.atlasTextureHandle
        if (atlasHandle == 0) return

        // Bind texture atlas strictly ONCE for all chunk geometry across all 3 render passes
        graphicsBackend.activeTexture(GLES30.GL_TEXTURE0)
        graphicsBackend.bindTexture(GLES30.GL_TEXTURE_2D, atlasHandle)
        lastFrameAtlasBindCount = 1
        texturePipeline.copyAtlasTileRects(tileRectsScratch)

        val maxLoadedRadius = (visibleChunks.maxOfOrNull {
            val dx = (it.originX - cameraX) / 16.0
            val dz = (it.originZ - cameraZ) / 16.0
            kotlin.math.sqrt(dx * dx + dz * dz).toInt()
        } ?: 4).coerceAtLeast(1)
        val effectiveHorizon = if (distantViewEnabled) {
            maxOf(maxLoadedRadius, distantLodRenderer.maxCachedChunkRadius)
        } else {
            maxLoadedRadius
        }
        val fogState = skyboxAndFogRenderer.updateState(
            timeOfDayNormalized = timeOfDayNormalized,
            fogEnabled = distanceFogEnabled,
            renderDistanceChunks = maxLoadedRadius,
            distantViewEnabled = distantViewEnabled,
            distantViewDistanceChunks = distantViewDistanceChunks,
            effectiveHorizonChunks = effectiveHorizon
        )
        val layerThresholds = DistantViewDistances.effectiveLayerThresholdsBlocks(
            renderDistanceChunks = world.renderDistance.coerceAtLeast(1),
            layer2DistanceChunks = layer2DistanceChunks,
            layer3DistanceChunks = layer3DistanceChunks,
            distantViewDistanceChunks = distantViewDistanceChunks,
            lodRotEnabled = lodRotEnabled
        )
        loadedChunkPosScratch.clear()
        if (distantViewEnabled) {
            synchronized(meshSwapLock) {
                for (i in 0 until chunkMeshes.size) {
                    loadedChunkPosScratch.add(chunkMeshes[i].chunk.pos)
                }
            }
        }
        var l1Count = 0
        var l2Count = 0
        var l3Count = 0
        var hasOpaqueDraw = false
        var hasCutoutDraw = false
        var hasTranslucentDraw = false
        for (i in 0 until visibleChunks.size) {
            val mesh = visibleChunks[i]
            if (mesh.opaqueIndexCount > 0) hasOpaqueDraw = true
            if (mesh.cutoutIndexCount > 0) hasCutoutDraw = true
            if (mesh.translucentIndexCount > 0) hasTranslucentDraw = true
            if (distantViewEnabled) {
                val dx = (mesh.originX + 8.0 - cameraX).toFloat()
                val dz = (mesh.originZ + 8.0 - cameraZ).toFloat()
                val dist = kotlin.math.sqrt(dx * dx + dz * dz)
                when (DistantViewDistances.classifyLayer(dist, layerThresholds, distantViewEnabled)) {
                    DistantViewLayer.LAYER_1_FULL -> l1Count++
                    DistantViewLayer.LAYER_2_STRIPPED -> l2Count++
                    DistantViewLayer.LAYER_3_LOD -> l3Count++
                    DistantViewLayer.BEYOND -> {}
                }
            } else {
                l1Count++
            }
        }
        lastLayer1Count = l1Count
        lastLayer2Count = l2Count
        lastLayer3Count = l3Count

        val culler = occlusionCuller
        val useOcclusion = culler != null && culler.enabled
        occlusionCulledChunksCount = 0
        if (useOcclusion) {
            culler.resetFrameStats()
            if (culler.mode == OcclusionMode.DEPTH_PRE_PASS) {
                captureOcclusionDepthPyramid(visibleChunks, viewProjectionMatrix, cameraX, cameraY, cameraZ, culler)
            }
        }
        val activePyramid = if (useOcclusion && occlusionPyramidValid) occlusionPyramid else null

        var renderedChunks = 0
        var occludedChunks = 0
        var l2Drawn = 0
        val activeL2LightMode = if (layer2LightSource == Layer2LightSource.CHUNK_DATA) 1 else 0
        lastLayer2LightModeApplied = activeL2LightMode

        // Pass 1: Opaque blocks front-to-back (Early-Z enabled, no discard, GL_BLEND disabled, depth writes on)
        renderPassOrderScratch.add(ChunkRenderPass.OPAQUE)
        if (hasOpaqueDraw) {
            oShader.bind()
            bindCommonChunkUniforms(oShader, viewProjectionMatrix, fogState, activeL2LightMode)
            graphicsBackend.setBlending(false)
            GLES30.glDepthMask(true)
            var lastIsLayer2 = 0
            for (i in 0 until visibleChunks.size) {
                val mesh = visibleChunks[i]
                if (mesh.opaqueIndexCount > 0) {
                    if (activePyramid != null && culler != null) {
                        val screenBounds = projectChunkBoundsToScreen(mesh, viewProjectionMatrix, cameraX, cameraY, cameraZ)
                        if (screenBounds != null && culler.shouldCullChunk(activePyramid, screenBounds, isTransparentOrCutoutPass = false)) {
                            occludedChunks++
                            continue
                        }
                    }
                    if (mesh.indexCount > 0) {
                        renderedChunks++
                    }
                    val isLayer2Int = if (distantViewEnabled) {
                        val dxL = (mesh.originX + 8.0 - cameraX).toFloat()
                        val dzL = (mesh.originZ + 8.0 - cameraZ).toFloat()
                        val isL2 = DistantViewDistances.classifyLayer(
                            kotlin.math.sqrt(dxL * dxL + dzL * dzL),
                            layerThresholds,
                            distantViewEnabled
                        ) == DistantViewLayer.LAYER_2_STRIPPED
                        if (isL2) 1 else 0
                    } else 0
                    if (isLayer2Int != 0) l2Drawn++
                    if (isLayer2Int != lastIsLayer2) {
                        oShader.setUniform1i("uIsLayer2", isLayer2Int)
                        lastIsLayer2 = isLayer2Int
                    }
                    oShader.setUniform3f(
                        "uChunkOrigin",
                        (mesh.originX - cameraX).toFloat(),
                        (mesh.originY - cameraY).toFloat(),
                        (mesh.originZ - cameraZ).toFloat()
                    )
                    mesh.renderOpaque()
                } else if (mesh.indexCount > 0) {
                    renderedChunks++
                }
            }
            oShader.unbind()
        } else {
            for (i in 0 until visibleChunks.size) {
                if (visibleChunks[i].indexCount > 0) renderedChunks++
            }
        }
        occlusionCulledChunksCount = occludedChunks
        lastRenderedChunksCount = renderedChunks
        lastLayer2DrawCount = l2Drawn

        if (useOcclusion && culler != null && culler.mode == OcclusionMode.HIERARCHY_FROM_EXISTING_DEPTH) {
            captureOcclusionDepthPyramid(visibleChunks, viewProjectionMatrix, cameraX, cameraY, cameraZ, culler)
        }

        // Pass 2: Cutout blocks (leaves, glass, cross-models) front-to-back (discard enabled, GL_BLEND disabled, depth writes on)
        renderPassOrderScratch.add(ChunkRenderPass.CUTOUT)
        if (hasCutoutDraw) {
            cShader.bind()
            bindCommonChunkUniforms(cShader, viewProjectionMatrix, fogState, activeL2LightMode)
            graphicsBackend.setBlending(false)
            GLES30.glDepthMask(true)
            var lastIsLayer2 = 0
            for (i in 0 until visibleChunks.size) {
                val mesh = visibleChunks[i]
                if (mesh.cutoutIndexCount > 0) {
                    val isLayer2Int = if (distantViewEnabled) {
                        val dxL = (mesh.originX + 8.0 - cameraX).toFloat()
                        val dzL = (mesh.originZ + 8.0 - cameraZ).toFloat()
                        val isL2 = DistantViewDistances.classifyLayer(
                            kotlin.math.sqrt(dxL * dxL + dzL * dzL),
                            layerThresholds,
                            distantViewEnabled
                        ) == DistantViewLayer.LAYER_2_STRIPPED
                        if (isL2) 1 else 0
                    } else 0
                    if (isLayer2Int != lastIsLayer2) {
                        cShader.setUniform1i("uIsLayer2", isLayer2Int)
                        lastIsLayer2 = isLayer2Int
                    }
                    cShader.setUniform3f(
                        "uChunkOrigin",
                        (mesh.originX - cameraX).toFloat(),
                        (mesh.originY - cameraY).toFloat(),
                        (mesh.originZ - cameraZ).toFloat()
                    )
                    mesh.renderCutout()
                }
            }
            cShader.unbind()
        }

        // Pass 2.5: Distant View Layer 3 voxel LODs (opaque horizon outside Layer 2 cutoff)
        if (distantViewEnabled) {
            val drawnLods = distantLodRenderer.render(
                viewProjectionMatrix = viewProjectionMatrix,
                cameraX = cameraX,
                cameraY = cameraY,
                cameraZ = cameraZ,
                fogState = fogState,
                layerThresholds = layerThresholds,
                distantViewEnabled = distantViewEnabled,
                distantViewDistanceChunks = distantViewDistanceChunks,
                loadedChunkPositions = loadedChunkPosScratch
            )
            if (drawnLods > lastLayer3Count) {
                lastLayer3Count = drawnLods
            }
        }

        // Pass 3: Translucent blocks back-to-front (reverse order of sorted array, GL_BLEND enabled, depth mask off)
        renderPassOrderScratch.add(ChunkRenderPass.TRANSPARENT)
        if (hasTranslucentDraw) {
            tShader.bind()
            bindCommonChunkUniforms(tShader, viewProjectionMatrix, fogState, activeL2LightMode)
            graphicsBackend.setBlending(true)
            GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
            GLES30.glDepthMask(false)
            var lastIsLayer2 = 0
            for (i in visibleChunks.size - 1 downTo 0) {
                val mesh = visibleChunks[i]
                if (mesh.translucentIndexCount > 0) {
                    val isLayer2Int = if (distantViewEnabled) {
                        val dxL = (mesh.originX + 8.0 - cameraX).toFloat()
                        val dzL = (mesh.originZ + 8.0 - cameraZ).toFloat()
                        val isL2 = DistantViewDistances.classifyLayer(
                            kotlin.math.sqrt(dxL * dxL + dzL * dzL),
                            layerThresholds,
                            distantViewEnabled
                        ) == DistantViewLayer.LAYER_2_STRIPPED
                        if (isL2) 1 else 0
                    } else 0
                    if (isLayer2Int != lastIsLayer2) {
                        tShader.setUniform1i("uIsLayer2", isLayer2Int)
                        lastIsLayer2 = isLayer2Int
                    }
                    tShader.setUniform3f(
                        "uChunkOrigin",
                        (mesh.originX - cameraX).toFloat(),
                        (mesh.originY - cameraY).toFloat(),
                        (mesh.originZ - cameraZ).toFloat()
                    )
                    mesh.renderTranslucent()
                }
            }
            GLES30.glDepthMask(true)
            tShader.unbind()
        }

        if (targetHit != null && highlightShader != null && highlightVaoId != 0) {
            renderBlockOutline(viewProjectionMatrix, targetHit.blockPos, cameraX, cameraY, cameraZ)
        }
    }

    private fun bindCommonChunkUniforms(
        shader: Shader,
        viewProjectionMatrix: FloatArray,
        fogState: SkyFogState = skyboxAndFogRenderer.lastState,
        layer2LightMode: Int = if (layer2LightSource == Layer2LightSource.CHUNK_DATA) 1 else 0
    ) {
        shader.setUniform1i("uTexture", 0)
        shader.setUniform4fv("uTileRects", TexturePipeline.MAX_ATLAS_TILES, tileRectsScratch)
        shader.setUniform3f("uSunDir", fogState.sunDirX, fogState.sunDirY, fogState.sunDirZ)
        shader.setUniform1i("uFogEnabled", if (fogState.fogEnabled) 1 else 0)
        shader.setUniform1f("uFogStart", fogState.fogStartBlocks)
        shader.setUniform1f("uFogEnd", fogState.fogEndBlocks)
        shader.setUniform3f("uFogColor", fogState.horizonR, fogState.horizonG, fogState.horizonB)
        shader.setUniform1f("uLodBias", lodBias)
        shader.setUniform1i("uLayer2LightMode", layer2LightMode)
        shader.setUniform1i("uIsLayer2", 0)
        shader.setUniformMatrix4fv("uMVPMatrix", viewProjectionMatrix)
    }

    private fun renderBlockOutline(
        viewProjMatrix: FloatArray,
        pos: BlockPos,
        cameraX: Double,
        cameraY: Double,
        cameraZ: Double
    ) {
        val inset = 0.003
        renderAabbOutline(
            viewProjMatrix = viewProjMatrix,
            minX = (pos.x - inset - cameraX).toFloat(),
            minY = (pos.y - inset - cameraY).toFloat(),
            minZ = (pos.z - inset - cameraZ).toFloat(),
            maxX = (pos.x + 1.0 + inset - cameraX).toFloat(),
            maxY = (pos.y + 1.0 + inset - cameraY).toFloat(),
            maxZ = (pos.z + 1.0 + inset - cameraZ).toFloat(),
            r = 1.0f,
            g = 0.9f,
            b = 0.2f,
            a = 0.85f,
            lineWidth = 4.0f
        )
    }

    /**
     * Renders wireframe AABB hitboxes for all active entities when [showHitboxes] is true.
     */
    fun renderHitboxes(
        viewProjMatrix: FloatArray,
        entities: List<Entity>,
        player: Player? = null,
        cameraX: Double = 0.0,
        cameraY: Double = 0.0,
        cameraZ: Double = 0.0
    ) {
        if (!showHitboxes) return
        if (highlightShader == null || highlightVaoId == 0) return

        for (i in 0 until entities.size) {
            val e = entities[i]
            if (e.isRemoved) continue
            val box = e.boundingBox
            renderAabbOutline(
                viewProjMatrix = viewProjMatrix,
                minX = (box.minX - cameraX).toFloat(),
                minY = (box.minY - cameraY).toFloat(),
                minZ = (box.minZ - cameraZ).toFloat(),
                maxX = (box.maxX - cameraX).toFloat(),
                maxY = (box.maxY - cameraY).toFloat(),
                maxZ = (box.maxZ - cameraZ).toFloat(),
                r = 0.15f,
                g = 0.95f,
                b = 1.0f,
                a = 0.95f,
                lineWidth = 3.0f
            )
        }
        if (player != null) {
            val box = player.boundingBox
            renderAabbOutline(
                viewProjMatrix = viewProjMatrix,
                minX = (box.minX - cameraX).toFloat(),
                minY = (box.minY - cameraY).toFloat(),
                minZ = (box.minZ - cameraZ).toFloat(),
                maxX = (box.maxX - cameraX).toFloat(),
                maxY = (box.maxY - cameraY).toFloat(),
                maxZ = (box.maxZ - cameraZ).toFloat(),
                r = 0.2f,
                g = 1.0f,
                b = 0.45f,
                a = 0.7f,
                lineWidth = 2.5f
            )
        }
    }

    private fun renderAabbOutline(
        viewProjMatrix: FloatArray,
        minX: Float,
        minY: Float,
        minZ: Float,
        maxX: Float,
        maxY: Float,
        maxZ: Float,
        r: Float,
        g: Float,
        b: Float,
        a: Float,
        lineWidth: Float
    ) {
        val shader = highlightShader ?: return
        if (shader.programId == 0 || highlightVaoId == 0) return

        val sx = (maxX - minX).coerceAtLeast(0.01f)
        val sy = (maxY - minY).coerceAtLeast(0.01f)
        val sz = (maxZ - minZ).coerceAtLeast(0.01f)

        Matrix4.setIdentity(modelMatrix)
        Matrix4.translate(modelMatrix, minX, minY, minZ)
        Matrix4.scale(modelMatrix, sx, sy, sz)
        Matrix4.multiply(mvpMatrix, viewProjMatrix, modelMatrix)

        GLES30.glLineWidth(lineWidth)
        shader.bind()
        shader.setUniformMatrix4fv("uMVPMatrix", mvpMatrix)
        shader.setUniform4f("uColor", r, g, b, a)

        graphicsBackend.bindVertexArray(highlightVaoId)
        graphicsBackend.drawArrays(GlConstants.GL_LINES, 0, 24)
        graphicsBackend.bindVertexArray(0)

        shader.unbind()
    }

    fun markAllChunksDirty() {
        synchronized(meshSwapLock) {
            for (i in 0 until chunkMeshes.size) {
                chunkMeshes[i].chunk.markDirty()
            }
        }
    }

    fun invalidateGlResources() {
        opaqueShader?.invalidate()
        opaqueShader = null
        cutoutShader?.invalidate()
        cutoutShader = null
        transparentShader?.invalidate()
        transparentShader = null
        highlightShader?.invalidate()
        highlightShader = null
        highlightVaoId = 0
        highlightVboId = 0

        occlusionShader?.invalidate()
        occlusionShader = null
        occlusionFboId = 0
        occlusionColorTexId = 0
        occlusionDepthRboId = 0
        occlusionPyramidValid = false
        occlusionInitFailed = false
        skyboxAndFogRenderer.invalidate()
        cloudSystem.invalidate()
        distantLodRenderer.invalidate()

        synchronized(meshSwapLock) {
            for (i in 0 until chunkMeshes.size) {
                chunkMeshes[i].invalidateGlResources()
            }
            pendingReleaseMeshes.clear()
        }
    }

    private fun releaseWorldShadersAndHighlight() {
        opaqueShader?.release()
        opaqueShader = null
        cutoutShader?.release()
        cutoutShader = null
        transparentShader?.release()
        transparentShader = null
        highlightShader?.release()
        highlightShader = null

        if (highlightVaoId != 0) {
            graphicsBackend.deleteVertexArray(highlightVaoId)
            highlightVaoId = 0
        }
        if (highlightVboId != 0) {
            graphicsBackend.deleteBuffer(highlightVboId)
            highlightVboId = 0
        }
        releaseOcclusionGlResources()
        skyboxAndFogRenderer.release()
        cloudSystem.release()
        distantLodRenderer.release()
    }

    private fun releaseOcclusionGlResources() {
        occlusionShader?.release()
        occlusionShader = null
        if (occlusionFboId != 0) {
            val arr = intArrayOf(occlusionFboId)
            GLES30.glDeleteFramebuffers(1, arr, 0)
            occlusionFboId = 0
        }
        if (occlusionColorTexId != 0) {
            graphicsBackend.deleteTexture(occlusionColorTexId)
            occlusionColorTexId = 0
        }
        if (occlusionDepthRboId != 0) {
            val arr = intArrayOf(occlusionDepthRboId)
            GLES30.glDeleteRenderbuffers(1, arr, 0)
            occlusionDepthRboId = 0
        }
        occlusionPyramidValid = false
        occlusionInitFailed = false
    }

    private fun ensureOcclusionResources(): Boolean {
        if (occlusionInitFailed) return false
        if (occlusionFboId != 0 && (occlusionShader?.programId ?: 0) != 0 && occlusionPyramid != null) {
            return true
        }
        return try {
            val shader = Shader(OCCLUSION_VERTEX_SHADER_SOURCE, OCCLUSION_FRAGMENT_SHADER_SOURCE, graphicsBackend).apply {
                compile()
            }
            if (shader.programId == 0) {
                occlusionInitFailed = true
                return false
            }
            val fboArr = IntArray(1)
            GLES30.glGenFramebuffers(1, fboArr, 0)
            val fbo = fboArr[0]

            val tex = graphicsBackend.createTexture()
            graphicsBackend.bindTexture(GLES30.GL_TEXTURE_2D, tex)
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D,
                0,
                GLES30.GL_RGBA,
                OCCLUSION_WIDTH,
                OCCLUSION_HEIGHT,
                0,
                GLES30.GL_RGBA,
                GLES30.GL_UNSIGNED_BYTE,
                null
            )
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

            val rboArr = IntArray(1)
            GLES30.glGenRenderbuffers(1, rboArr, 0)
            val rbo = rboArr[0]
            GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, rbo)
            GLES30.glRenderbufferStorage(GLES30.GL_RENDERBUFFER, GLES30.GL_DEPTH_COMPONENT16, OCCLUSION_WIDTH, OCCLUSION_HEIGHT)

            GLES30.glGetIntegerv(GLES30.GL_FRAMEBUFFER_BINDING, occlusionPrevFboScratch, 0)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0)
            GLES30.glFramebufferRenderbuffer(GLES30.GL_FRAMEBUFFER, GLES30.GL_DEPTH_ATTACHMENT, GLES30.GL_RENDERBUFFER, rbo)
            val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, occlusionPrevFboScratch[0])
            GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, 0)
            graphicsBackend.bindTexture(GLES30.GL_TEXTURE_2D, 0)

            if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                shader.release()
                GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
                graphicsBackend.deleteTexture(tex)
                GLES30.glDeleteRenderbuffers(1, intArrayOf(rbo), 0)
                occlusionInitFailed = true
                return false
            }

            occlusionShader = shader
            occlusionFboId = fbo
            occlusionColorTexId = tex
            occlusionDepthRboId = rbo
            occlusionPyramid = HiZDepthPyramid(OCCLUSION_WIDTH, OCCLUSION_HEIGHT)
            occlusionReadBuffer = ByteBuffer.allocateDirect(OCCLUSION_WIDTH * OCCLUSION_HEIGHT * 4)
                .order(ByteOrder.nativeOrder())
            occlusionDepthFloats = FloatArray(OCCLUSION_WIDTH * OCCLUSION_HEIGHT)
            true
        } catch (_: Throwable) {
            occlusionInitFailed = true
            false
        }
    }

    private fun captureOcclusionDepthPyramid(
        visibleChunks: List<ChunkMesh>,
        viewProjectionMatrix: FloatArray,
        cameraX: Double,
        cameraY: Double,
        cameraZ: Double,
        culler: ConservativeOcclusionCuller
    ) {
        if (visibleChunks.isEmpty()) {
            occlusionPyramidValid = false
            return
        }
        if (!ensureOcclusionResources()) {
            culler.fallbackToConservativeDepth("Occlusion depth FBO unavailable on current GL driver")
            occlusionPyramidValid = false
            return
        }
        val dShader = occlusionShader ?: return
        val readBuf = occlusionReadBuffer ?: return
        val depths = occlusionDepthFloats ?: return
        val pyramid = occlusionPyramid ?: return

        try {
            GLES30.glGetIntegerv(GLES30.GL_FRAMEBUFFER_BINDING, occlusionPrevFboScratch, 0)
            GLES30.glGetIntegerv(GLES30.GL_VIEWPORT, occlusionViewportScratch, 0)
            GLES30.glGetFloatv(GLES30.GL_COLOR_CLEAR_VALUE, occlusionPrevClearColorScratch, 0)

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, occlusionFboId)
            GLES30.glViewport(0, 0, OCCLUSION_WIDTH, OCCLUSION_HEIGHT)
            GLES30.glColorMask(true, true, true, true)
            GLES30.glDepthMask(true)
            graphicsBackend.setDepthTest(true)
            graphicsBackend.setBlending(false)
            GLES30.glClearColor(1.0f, 1.0f, 0.0f, 1.0f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)

            dShader.bind()
            dShader.setUniformMatrix4fv("uMVPMatrix", viewProjectionMatrix)
            for (i in 0 until visibleChunks.size) {
                val mesh = visibleChunks[i]
                if (mesh.opaqueIndexCount > 0) {
                    dShader.setUniform3f(
                        "uChunkOrigin",
                        (mesh.originX - cameraX).toFloat(),
                        (mesh.originY - cameraY).toFloat(),
                        (mesh.originZ - cameraZ).toFloat()
                    )
                    mesh.renderOpaque()
                }
            }
            dShader.unbind()

            readBuf.clear()
            GLES30.glReadPixels(
                0,
                0,
                OCCLUSION_WIDTH,
                OCCLUSION_HEIGHT,
                GLES30.GL_RGBA,
                GLES30.GL_UNSIGNED_BYTE,
                readBuf
            )
            readBuf.rewind()
            for (i in 0 until depths.size) {
                val r = readBuf.get().toInt() and 0xFF
                val g = readBuf.get().toInt() and 0xFF
                readBuf.get()
                readBuf.get()
                depths[i] = ((r shl 8) or g) / 65535.0f
            }
            pyramid.buildFromDepthBuffer(depths)
            occlusionPyramidValid = true

            GLES30.glClearColor(
                occlusionPrevClearColorScratch[0],
                occlusionPrevClearColorScratch[1],
                occlusionPrevClearColorScratch[2],
                occlusionPrevClearColorScratch[3]
            )
            GLES30.glViewport(
                occlusionViewportScratch[0],
                occlusionViewportScratch[1],
                occlusionViewportScratch[2],
                occlusionViewportScratch[3]
            )
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, occlusionPrevFboScratch[0])
        } catch (t: Throwable) {
            culler.fallbackToConservativeDepth("Occlusion readback failed: ${t.message ?: "GL error"}")
            occlusionPyramidValid = false
            try {
                GLES30.glViewport(
                    occlusionViewportScratch[0],
                    occlusionViewportScratch[1],
                    occlusionViewportScratch[2],
                    occlusionViewportScratch[3]
                )
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, occlusionPrevFboScratch[0])
            } catch (_: Throwable) {
            }
        }
    }

    private fun projectChunkBoundsToScreen(
        mesh: ChunkMesh,
        vp: FloatArray,
        cameraX: Double,
        cameraY: Double,
        cameraZ: Double
    ): ScreenSpaceBounds? {
        val b = mesh.worldBounds
        val minX = (b.minX - cameraX).toFloat()
        val maxX = (b.maxX - cameraX).toFloat()
        val minY = (b.minY - cameraY).toFloat()
        val maxY = (b.maxY - cameraY).toFloat()
        val minZ = (b.minZ - cameraZ).toFloat()
        val maxZ = (b.maxZ - cameraZ).toFloat()

        var sxMin = Float.POSITIVE_INFINITY
        var syMin = Float.POSITIVE_INFINITY
        var sxMax = Float.NEGATIVE_INFINITY
        var syMax = Float.NEGATIVE_INFINITY
        var zMin = Float.POSITIVE_INFINITY

        for (corner in 0..7) {
            val x = if ((corner and 1) == 0) minX else maxX
            val y = if ((corner and 2) == 0) minY else maxY
            val z = if ((corner and 4) == 0) minZ else maxZ
            val cw = vp[3] * x + vp[7] * y + vp[11] * z + vp[15]
            if (cw <= 0.001f) {
                return null // Straddles or lies behind near plane; never cull conservatively
            }
            val invW = 1.0f / cw
            val ndcX = (vp[0] * x + vp[4] * y + vp[8] * z + vp[12]) * invW
            val ndcY = (vp[1] * x + vp[5] * y + vp[9] * z + vp[13]) * invW
            val ndcZ = (vp[2] * x + vp[6] * y + vp[10] * z + vp[14]) * invW
            val sx = (ndcX * 0.5f + 0.5f) * OCCLUSION_WIDTH
            val sy = (ndcY * 0.5f + 0.5f) * OCCLUSION_HEIGHT
            val depth = (ndcZ * 0.5f + 0.5f).coerceIn(0.0f, 1.0f)
            if (sx < sxMin) sxMin = sx
            if (sx > sxMax) sxMax = sx
            if (sy < syMin) syMin = sy
            if (sy > syMax) syMax = sy
            if (depth < zMin) zMin = depth
        }

        return ScreenSpaceBounds(
            minX = sxMin.toInt(),
            minY = syMin.toInt(),
            maxX = sxMax.toInt(),
            maxY = syMax.toInt(),
            nearestDepth = zMin
        )
    }

    fun release() {
        releaseWorldShadersAndHighlight()
        parallelMesher.clearPending()

        val allToRelease = synchronized(meshSwapLock) {
            val combined = ArrayList<ChunkMesh>(chunkMeshes.size + pendingReleaseMeshes.size)
            combined.addAll(chunkMeshes)
            combined.addAll(pendingReleaseMeshes)
            chunkMeshes.clear()
            chunkMeshMap.clear()
            visibleChunkMeshes.clear()
            renderVisibleScratch.clear()
            pendingReleaseMeshes.clear()
            combined
        }
        for (mesh in allToRelease) {
            mesh.release()
        }
        syncedWorldRef = null
        syncedTopologyVersion = -1L
    }

    companion object {
        private const val MAX_MESH_UPLOADS_PER_FRAME = 6
        private const val MAX_SUBMISSIONS_PER_FRAME = 8
        private const val MAX_MESH_BUDGET_NS = 4_000_000L // 4ms
        private const val MAX_DRAIN_BUDGET_NS = 8_000_000L // 8ms

        val CHUNK_VERTEX_SHADER_SOURCE: String = """
            #version 310 es
            layout (location = 0) in uvec3 aPacked;

            uniform mat4 uMVPMatrix;
            uniform vec3 uChunkOrigin;
            uniform vec4 uTileRects[${TexturePipeline.MAX_ATLAS_TILES}];

            out vec2 vTileUv;
            out vec4 vTileRect;
            out float vShade;
            out float vLightBiased;
            out vec3 vNormal;
            out vec3 vColor;
            out float vFogDist;

            vec3 decodeNormal(uint idx) {
                if (idx == 0u) return vec3(0.0, 1.0, 0.0);
                if (idx == 1u) return vec3(0.0, -1.0, 0.0);
                if (idx == 2u) return vec3(0.0, 0.0, -1.0);
                if (idx == 3u) return vec3(0.0, 0.0, 1.0);
                if (idx == 4u) return vec3(-1.0, 0.0, 0.0);
                if (idx == 5u) return vec3(1.0, 0.0, 0.0);
                return vec3(0.0, 1.0, 0.0);
            }

            void main() {
                uint w0 = aPacked.x;
                uint w1 = aPacked.y;
                uint w2 = aPacked.z;

                float lx = float(w0 & 0x1FFFu) / 256.0;
                float ly = float((w0 >> 13u) & 0x1FFFu) / 256.0;
                float lz = float(w1 & 0x1FFFu) / 256.0;

                uint normIdx = (w0 >> 26u) & 0x7u;
                vNormal = decodeNormal(normIdx);

                vLightBiased = float((w1 >> 13u) & 0x3Fu);
                float uTile = float((w1 >> 19u) & 0x1Fu);
                float vTile = float((w1 >> 24u) & 0x1Fu);
                vTileUv = vec2(uTile, vTile);

                uint tileId = min(w2 & 0xFFu, ${TexturePipeline.MAX_ATLAS_TILES - 1}u);
                vTileRect = uTileRects[tileId];
                vShade = float((w2 >> 8u) & 0xFFu) / 255.0;

                float rCol = float((w2 >> 16u) & 0x1Fu) / 30.0;
                float gCol = float((w2 >> 21u) & 0x1Fu) / 30.0;
                float bCol = float(((w2 >> 26u) & 0xFu) | (((w2 >> 31u) & 0x1u) << 4u)) / 30.0;
                vColor = vec3(min(rCol, 1.0), min(gCol, 1.0), min(bCol, 1.0));

                vec3 worldPos = uChunkOrigin + vec3(lx, ly, lz);
                vFogDist = length(worldPos);
                gl_Position = uMVPMatrix * vec4(worldPos, 1.0);
            }
        """.trimIndent()

        val OPAQUE_FRAGMENT_SHADER_SOURCE: String = """
            #version 310 es
            layout(early_fragment_tests) in;
            precision highp float;

            in vec2 vTileUv;
            in vec4 vTileRect;
            in float vShade;
            in float vLightBiased;
            in vec3 vNormal;
            in vec3 vColor;
            in float vFogDist;

            uniform sampler2D uTexture;
            uniform vec3 uSunDir;
            uniform int uFogEnabled;
            uniform float uFogStart;
            uniform float uFogEnd;
            uniform vec3 uFogColor;
            uniform float uLodBias;
            uniform int uIsLayer2;
            uniform int uLayer2LightMode;

            out vec4 fragColor;

            void main() {
                vec2 tileSpan = vTileRect.zw - vTileRect.xy;
                vec2 halfTexel = vec2(0.5 / 128.0) / max(tileSpan, vec2(1e-5));
                vec2 wrappedUv = vTileUv - max(ceil(vTileUv) - 1.0, 0.0);
                vec2 atlasUv = mix(vTileRect.xy, vTileRect.zw, clamp(wrappedUv, halfTexel, 1.0 - halfTexel));
                float lodScale = exp2(uLodBias);
                vec2 dx = dFdx(vTileUv) * tileSpan * lodScale;
                vec2 dy = dFdy(vTileUv) * tileSpan * lodScale;

                vec4 texColor = textureGrad(uTexture, atlasUv, dx, dy);

                vec3 norm = normalize(vNormal);
                vec3 sun = normalize(uSunDir);
                float sunDiff = (uIsLayer2 != 0 && uLayer2LightMode == 1) ? 0.22 : (max(dot(norm, sun), 0.0) * 0.45);
                float ambient = 0.55;
                float voxelLight = clamp(vLightBiased / 32.0, 0.0, 1.0);

                float totalLight = (ambient + sunDiff) * vShade * voxelLight;
                vec3 tintedTexRgb = texColor.rgb * vColor;
                vec3 litColor = tintedTexRgb * totalLight;
                if (uFogEnabled != 0) {
                    float fogFactor = clamp((vFogDist - uFogStart) / max(1.0, uFogEnd - uFogStart), 0.0, 1.0);
                    litColor = mix(litColor, uFogColor, fogFactor);
                }

                fragColor = vec4(litColor, 1.0);
            }
        """.trimIndent()

        val CUTOUT_FRAGMENT_SHADER_SOURCE: String = """
            #version 310 es
            precision highp float;

            in vec2 vTileUv;
            in vec4 vTileRect;
            in float vShade;
            in float vLightBiased;
            in vec3 vNormal;
            in vec3 vColor;
            in float vFogDist;

            uniform sampler2D uTexture;
            uniform vec3 uSunDir;
            uniform int uFogEnabled;
            uniform float uFogStart;
            uniform float uFogEnd;
            uniform vec3 uFogColor;
            uniform float uLodBias;
            uniform int uIsLayer2;
            uniform int uLayer2LightMode;

            out vec4 fragColor;

            void main() {
                vec2 tileSpan = vTileRect.zw - vTileRect.xy;
                vec2 halfTexel = vec2(0.5 / 128.0) / max(tileSpan, vec2(1e-5));
                vec2 wrappedUv = vTileUv - max(ceil(vTileUv) - 1.0, 0.0);
                vec2 atlasUv = mix(vTileRect.xy, vTileRect.zw, clamp(wrappedUv, halfTexel, 1.0 - halfTexel));
                float lodScale = exp2(uLodBias);
                vec2 dx = dFdx(vTileUv) * tileSpan * lodScale;
                vec2 dy = dFdy(vTileUv) * tileSpan * lodScale;

                vec4 texColor = textureGrad(uTexture, atlasUv, dx, dy);
                if (texColor.a < 0.01) {
                    discard;
                }

                vec3 norm = normalize(vNormal);
                vec3 sun = normalize(uSunDir);
                float sunDiff = (uIsLayer2 != 0 && uLayer2LightMode == 1) ? 0.22 : (max(dot(norm, sun), 0.0) * 0.45);
                float ambient = 0.55;
                float voxelLight = clamp(vLightBiased / 32.0, 0.0, 1.0);

                float totalLight = (ambient + sunDiff) * vShade * voxelLight;
                vec3 tintedTexRgb = texColor.rgb * vColor;
                vec3 litColor = tintedTexRgb * totalLight;
                if (uFogEnabled != 0) {
                    float fogFactor = clamp((vFogDist - uFogStart) / max(1.0, uFogEnd - uFogStart), 0.0, 1.0);
                    litColor = mix(litColor, uFogColor, fogFactor);
                }

                fragColor = vec4(litColor, 1.0);
            }
        """.trimIndent()

        val TRANSPARENT_FRAGMENT_SHADER_SOURCE: String = """
            #version 310 es
            precision highp float;

            in vec2 vTileUv;
            in vec4 vTileRect;
            in float vShade;
            in float vLightBiased;
            in vec3 vNormal;
            in vec3 vColor;
            in float vFogDist;

            uniform sampler2D uTexture;
            uniform vec3 uSunDir;
            uniform int uFogEnabled;
            uniform float uFogStart;
            uniform float uFogEnd;
            uniform vec3 uFogColor;
            uniform float uLodBias;
            uniform int uIsLayer2;
            uniform int uLayer2LightMode;

            out vec4 fragColor;

            void main() {
                vec2 tileSpan = vTileRect.zw - vTileRect.xy;
                vec2 halfTexel = vec2(0.5 / 128.0) / max(tileSpan, vec2(1e-5));
                vec2 wrappedUv = vTileUv - max(ceil(vTileUv) - 1.0, 0.0);
                vec2 atlasUv = mix(vTileRect.xy, vTileRect.zw, clamp(wrappedUv, halfTexel, 1.0 - halfTexel));
                float lodScale = exp2(uLodBias);
                vec2 dx = dFdx(vTileUv) * tileSpan * lodScale;
                vec2 dy = dFdy(vTileUv) * tileSpan * lodScale;

                vec4 texColor = textureGrad(uTexture, atlasUv, dx, dy);

                vec3 norm = normalize(vNormal);
                vec3 sun = normalize(uSunDir);
                float sunDiff = (uIsLayer2 != 0 && uLayer2LightMode == 1) ? 0.22 : (max(dot(norm, sun), 0.0) * 0.45);
                float ambient = 0.55;
                float voxelLight = clamp(vLightBiased / 32.0, 0.0, 1.0);

                float totalLight = (ambient + sunDiff) * vShade * voxelLight;
                vec3 tintedTexRgb = texColor.rgb * vColor;
                vec3 litColor = tintedTexRgb * totalLight;
                if (uFogEnabled != 0) {
                    float fogFactor = clamp((vFogDist - uFogStart) / max(1.0, uFogEnd - uFogStart), 0.0, 1.0);
                    litColor = mix(litColor, uFogColor, fogFactor);
                }

                fragColor = vec4(litColor, texColor.a);
            }
        """.trimIndent()

        const val OCCLUSION_WIDTH = 64
        const val OCCLUSION_HEIGHT = 36

        val OCCLUSION_VERTEX_SHADER_SOURCE: String = """
            #version 310 es
            layout(location = 0) in uvec3 aPacked;

            uniform mat4 uMVPMatrix;
            uniform vec3 uChunkOrigin;

            out float vDepth;

            void main() {
                uint w0 = aPacked.x;
                uint w1 = aPacked.y;
                float lx = float(w0 & 0x1FFFu) / 256.0;
                float ly = float((w0 >> 13u) & 0x1FFFu) / 256.0;
                float lz = float(w1 & 0x1FFFu) / 256.0;
                vec4 clip = uMVPMatrix * vec4(uChunkOrigin + vec3(lx, ly, lz), 1.0);
                gl_Position = clip;
                vDepth = (clip.z / max(clip.w, 0.0001)) * 0.5 + 0.5;
            }
        """.trimIndent()

        val OCCLUSION_FRAGMENT_SHADER_SOURCE: String = """
            #version 310 es
            precision highp float;

            in float vDepth;
            out vec4 fragColor;

            void main() {
                float d = clamp(vDepth, 0.0, 1.0);
                float packed = floor(d * 65535.0 + 0.5);
                float hi = floor(packed / 256.0);
                float lo = packed - hi * 256.0;
                fragColor = vec4(hi / 255.0, lo / 255.0, 0.0, 1.0);
            }
        """.trimIndent()

        val CHUNK_FRAGMENT_SHADER_SOURCE: String
            get() = OPAQUE_FRAGMENT_SHADER_SOURCE

        /**
         * Allocation-free in-place sort ascending by [ChunkMesh.sortDistSq]:
         * insertion sort for small lists (<= 32), in-place Heapsort for larger lists.
         */
        internal fun sortMeshesAscendingByDistSq(list: MutableList<ChunkMesh>) {
            val n = list.size
            if (n <= 1) return
            if (n <= 32) {
                for (i in 1 until n) {
                    val key = list[i]
                    val keyDist = key.sortDistSq
                    var j = i - 1
                    while (j >= 0 && list[j].sortDistSq > keyDist) {
                        list[j + 1] = list[j]
                        j--
                    }
                    list[j + 1] = key
                }
                return
            }

            // Build max-heap in place (zero allocations)
            for (start in (n ushr 1) - 1 downTo 0) {
                siftDownMaxHeap(list, start, n)
            }
            // Extract max elements into descending tail indices to produce ascending order
            for (end in n - 1 downTo 1) {
                val maxElem = list[0]
                list[0] = list[end]
                list[end] = maxElem
                siftDownMaxHeap(list, 0, end)
            }
        }

        private fun siftDownMaxHeap(list: MutableList<ChunkMesh>, rootIndex: Int, heapSize: Int) {
            var root = rootIndex
            val rootElem = list[root]
            val rootDist = rootElem.sortDistSq
            var steps = 0
            while (steps < heapSize) {
                steps++
                val left = (root shl 1) + 1
                if (left >= heapSize) break
                var largestChild = left
                var largestDist = list[left].sortDistSq
                val right = left + 1
                if (right < heapSize) {
                    val rightDist = list[right].sortDistSq
                    if (rightDist > largestDist) {
                        largestChild = right
                        largestDist = rightDist
                    }
                }
                if (rootDist >= largestDist) break
                list[root] = list[largestChild]
                root = largestChild
            }
            list[root] = rootElem
        }
    }
}
