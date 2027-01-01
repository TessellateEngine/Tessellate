package com.nitrous.tessellate.world

import com.nitrous.tessellate.graphics.GlConstants
import com.nitrous.tessellate.graphics.GlesGraphicsBackend
import com.nitrous.tessellate.graphics.GraphicsBackend
import com.nitrous.tessellate.math.AABB
import com.nitrous.tessellate.optimization.BufferUploadMethod
import com.nitrous.tessellate.optimization.ChunkBufferUploadTracker
import com.nitrous.tessellate.texture.TexturePipeline
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer

/**
 * GPU buffer container for a 16x16x16 chunk routed through [GraphicsBackend].
 *
 * Architecture (TDD-022.1 / TDD-029):
 * - CPU geometry generation (greedy meshing + cross-models + raw [FloatArray] output) runs in
 *   `:core` via [ChunkGeometryBuilder] and [ParallelChunkMesher].
 * - Direct staging buffer pooling + 1/tick Flood GC runs in `:core` via [NativeBufferPool].
 * - [ChunkMesh] holds raw [FloatArray] / [ShortArray] payloads and delegates GPU buffer lifecycle
 *   and draw calls to [GraphicsBackend].
 */
class ChunkMesh(
    val chunk: Chunk,
    var graphicsBackend: GraphicsBackend = GlesGraphicsBackend()
) : PrebuiltChunkMesh {
    /** Bounded recycler receiving detached CPU arrays after synchronous GPU upload or release. */
    var arrayRecycler: ChunkMeshArrayRecycler = ChunkMeshArrayRecycler.shared

    /** World-space bounding box of this 16x16x16 chunk for frustum culling. */
    val worldBounds: AABB = AABB(
        minX = chunk.chunkX.toDouble() * Chunk.SIZE,
        minY = chunk.chunkY.toDouble() * Chunk.SIZE,
        minZ = chunk.chunkZ.toDouble() * Chunk.SIZE,
        maxX = (chunk.chunkX.toDouble() + 1.0) * Chunk.SIZE,
        maxY = (chunk.chunkY.toDouble() + 1.0) * Chunk.SIZE,
        maxZ = (chunk.chunkZ.toDouble() + 1.0) * Chunk.SIZE
    )

    val originX: Double get() = worldBounds.minX
    val originY: Double get() = worldBounds.minY
    val originZ: Double get() = worldBounds.minZ

    val centerX: Double get() = worldBounds.minX + 8.0
    val centerY: Double get() = worldBounds.minY + 8.0
    val centerZ: Double get() = worldBounds.minZ + 8.0

    @JvmField
    var sortDistSq: Double = 0.0

    // Pass 1: Opaque GPU handles
    var opaqueVaoId: Int = 0
        private set
    private var opaqueVboId: Int = 0
    private var opaqueEboId: Int = 0

    // Pass 2: Cutout GPU handles (leaves, glass, cross-models)
    var cutoutVaoId: Int = 0
        private set
    private var cutoutVboId: Int = 0
    private var cutoutEboId: Int = 0

    // Pass 3: Translucent GPU handles
    var translucentVaoId: Int = 0
        private set
    private var translucentVboId: Int = 0
    private var translucentEboId: Int = 0

    val transparentVaoId: Int
        get() = if (translucentVaoId != 0) translucentVaoId else cutoutVaoId

    val vaoId: Int
        get() = opaqueVaoId

    var opaqueIndexCount: Int = 0
        private set
    var cutoutIndexCount: Int = 0
        private set
    var translucentIndexCount: Int = 0
        private set
    val transparentIndexCount: Int
        get() = cutoutIndexCount + translucentIndexCount
    val indexCount: Int
        get() = opaqueIndexCount + cutoutIndexCount + translucentIndexCount

    var opaqueQuadCount: Int = 0
        private set
    var cutoutQuadCount: Int = 0
        private set
    var translucentQuadCount: Int = 0
        private set
    val transparentQuadCount: Int
        get() = cutoutQuadCount + translucentQuadCount
    val totalQuadCount: Int
        get() = opaqueQuadCount + cutoutQuadCount + translucentQuadCount

    var opaqueFacesCount: Int = 0
        private set
    var cutoutFacesCount: Int = 0
        private set
    var translucentFacesCount: Int = 0
        private set
    val transparentFacesCount: Int
        get() = cutoutFacesCount + translucentFacesCount
    val generatedFacesCount: Int
        get() = opaqueFacesCount + cutoutFacesCount + translucentFacesCount

    var culledFacesCount: Int = 0
        private set

    var rebuildCount: Int = 0
        private set

    // TDD-034b Section 2.1: gated OFF by default until benchmark confirmation
    @Volatile
    var subDataUploadEnabled: Boolean = false
        set(value) {
            field = value
            opaqueVboTracker.subDataEnabled = value
            opaqueEboTracker.subDataEnabled = value
            cutoutVboTracker.subDataEnabled = value
            cutoutEboTracker.subDataEnabled = value
            translucentVboTracker.subDataEnabled = value
            translucentEboTracker.subDataEnabled = value
        }

    private val opaqueVboTracker = ChunkBufferUploadTracker(subDataEnabled = false)
    private val opaqueEboTracker = ChunkBufferUploadTracker(subDataEnabled = false)
    private val cutoutVboTracker = ChunkBufferUploadTracker(subDataEnabled = false)
    private val cutoutEboTracker = ChunkBufferUploadTracker(subDataEnabled = false)
    private val translucentVboTracker = ChunkBufferUploadTracker(subDataEnabled = false)
    private val translucentEboTracker = ChunkBufferUploadTracker(subDataEnabled = false)

    val totalSubDataUploads: Long
        get() = opaqueVboTracker.subDataUploadCount + opaqueEboTracker.subDataUploadCount +
            cutoutVboTracker.subDataUploadCount + cutoutEboTracker.subDataUploadCount +
            translucentVboTracker.subDataUploadCount + translucentEboTracker.subDataUploadCount

    val totalBufferDataAllocs: Long
        get() = opaqueVboTracker.bufferDataAllocCount + opaqueEboTracker.bufferDataAllocCount +
            cutoutVboTracker.bufferDataAllocCount + cutoutEboTracker.bufferDataAllocCount +
            translucentVboTracker.bufferDataAllocCount + translucentEboTracker.bufferDataAllocCount

    @Volatile
    var hasPendingGpuUpload: Boolean = false
        private set

    // Raw FloatArray / ShortArray payloads received from :core builders/workers, trimmed on upload
    private var rawOpaqueVertices = ChunkGeometryBuilder.EMPTY_FLOAT_ARRAY
    private var rawOpaqueIndices = ChunkGeometryBuilder.EMPTY_SHORT_ARRAY
    private var opaqueVertexFloatLength: Int = 0
    private var opaqueIndexArrayLength: Int = 0

    private var rawCutoutVertices = ChunkGeometryBuilder.EMPTY_FLOAT_ARRAY
    private var rawCutoutIndices = ChunkGeometryBuilder.EMPTY_SHORT_ARRAY
    private var cutoutVertexFloatLength: Int = 0
    private var cutoutIndexArrayLength: Int = 0

    private var rawTransparentVertices = ChunkGeometryBuilder.EMPTY_FLOAT_ARRAY
    private var rawTransparentIndices = ChunkGeometryBuilder.EMPTY_SHORT_ARRAY
    private var transparentVertexFloatLength: Int = 0
    private var transparentIndexArrayLength: Int = 0

    @Volatile
    private var lastTexturePipeline: TexturePipeline? = null

    val hasOpaqueGpuBuffers: Boolean
        get() = opaqueVaoId != 0 || opaqueVboId != 0 || opaqueEboId != 0

    val hasCutoutGpuBuffers: Boolean
        get() = cutoutVaoId != 0 || cutoutVboId != 0 || cutoutEboId != 0

    val hasTranslucentGpuBuffers: Boolean
        get() = translucentVaoId != 0 || translucentVboId != 0 || translucentEboId != 0

    val hasTransparentGpuBuffers: Boolean
        get() = hasCutoutGpuBuffers || hasTranslucentGpuBuffers

    val hasAllocatedGpuBuffers: Boolean
        get() = hasOpaqueGpuBuffers || hasCutoutGpuBuffers || hasTranslucentGpuBuffers

    val hasTrimmedCpuArrays: Boolean
        get() = rawOpaqueVertices.isEmpty() &&
            rawOpaqueIndices.isEmpty() &&
            rawCutoutVertices.isEmpty() &&
            rawCutoutIndices.isEmpty() &&
            rawTransparentVertices.isEmpty() &&
            rawTransparentIndices.isEmpty()

    val isOpaqueReady: Boolean
        get() = opaqueVaoId != 0 && opaqueVboId != 0 && opaqueEboId != 0

    val isCutoutReady: Boolean
        get() = cutoutVaoId != 0 && cutoutVboId != 0 && cutoutEboId != 0

    val isTranslucentReady: Boolean
        get() = translucentVaoId != 0 && translucentVboId != 0 && translucentEboId != 0

    fun initGl() {
        if (chunk.isEmpty) return
        if (opaqueIndexCount > 0) initOpaqueGl()
        if (cutoutIndexCount > 0) initCutoutGl()
        if (translucentIndexCount > 0) initTranslucentGl()
    }

    private fun initOpaqueGl(): Boolean {
        if (isOpaqueReady) return true
        releaseOpaqueGl()
        val vao = graphicsBackend.createVertexArray()
        val vbo = graphicsBackend.createBuffer()
        val ebo = graphicsBackend.createBuffer()
        if (vao == 0 || vbo == 0 || ebo == 0) {
            android.util.Log.e(TAG, "Failed to create opaque VAO/VBO/EBO for chunk ${chunk.pos} (vao=$vao, vbo=$vbo, ebo=$ebo)")
            if (vao != 0) graphicsBackend.deleteVertexArray(vao)
            if (vbo != 0) graphicsBackend.deleteBuffer(vbo)
            if (ebo != 0) graphicsBackend.deleteBuffer(ebo)
            return false
        }
        opaqueVaoId = vao
        opaqueVboId = vbo
        opaqueEboId = ebo
        configureVao(vao, vbo, ebo)
        return true
    }

    private fun initCutoutGl(): Boolean {
        if (isCutoutReady) return true
        releaseCutoutGl()
        val vao = graphicsBackend.createVertexArray()
        val vbo = graphicsBackend.createBuffer()
        val ebo = graphicsBackend.createBuffer()
        if (vao == 0 || vbo == 0 || ebo == 0) {
            android.util.Log.e(TAG, "Failed to create cutout VAO/VBO/EBO for chunk ${chunk.pos} (vao=$vao, vbo=$vbo, ebo=$ebo)")
            if (vao != 0) graphicsBackend.deleteVertexArray(vao)
            if (vbo != 0) graphicsBackend.deleteBuffer(vbo)
            if (ebo != 0) graphicsBackend.deleteBuffer(ebo)
            return false
        }
        cutoutVaoId = vao
        cutoutVboId = vbo
        cutoutEboId = ebo
        configureVao(vao, vbo, ebo)
        return true
    }

    private fun initTranslucentGl(): Boolean {
        if (isTranslucentReady) return true
        releaseTranslucentGl()
        val vao = graphicsBackend.createVertexArray()
        val vbo = graphicsBackend.createBuffer()
        val ebo = graphicsBackend.createBuffer()
        if (vao == 0 || vbo == 0 || ebo == 0) {
            android.util.Log.e(TAG, "Failed to create translucent VAO/VBO/EBO for chunk ${chunk.pos} (vao=$vao, vbo=$vbo, ebo=$ebo)")
            if (vao != 0) graphicsBackend.deleteVertexArray(vao)
            if (vbo != 0) graphicsBackend.deleteBuffer(vbo)
            if (ebo != 0) graphicsBackend.deleteBuffer(ebo)
            return false
        }
        translucentVaoId = vao
        translucentVboId = vbo
        translucentEboId = ebo
        configureVao(vao, vbo, ebo)
        return true
    }

    private fun releaseOpaqueGl() {
        if (opaqueVaoId != 0) {
            graphicsBackend.deleteVertexArray(opaqueVaoId)
            opaqueVaoId = 0
        }
        if (opaqueVboId != 0) {
            graphicsBackend.deleteBuffer(opaqueVboId)
            opaqueVboId = 0
        }
        if (opaqueEboId != 0) {
            graphicsBackend.deleteBuffer(opaqueEboId)
            opaqueEboId = 0
        }
        opaqueVboTracker.reset()
        opaqueEboTracker.reset()
    }

    private fun releaseCutoutGl() {
        if (cutoutVaoId != 0) {
            graphicsBackend.deleteVertexArray(cutoutVaoId)
            cutoutVaoId = 0
        }
        if (cutoutVboId != 0) {
            graphicsBackend.deleteBuffer(cutoutVboId)
            cutoutVboId = 0
        }
        if (cutoutEboId != 0) {
            graphicsBackend.deleteBuffer(cutoutEboId)
            cutoutEboId = 0
        }
        cutoutVboTracker.reset()
        cutoutEboTracker.reset()
    }

    private fun releaseTranslucentGl() {
        if (translucentVaoId != 0) {
            graphicsBackend.deleteVertexArray(translucentVaoId)
            translucentVaoId = 0
        }
        if (translucentVboId != 0) {
            graphicsBackend.deleteBuffer(translucentVboId)
            translucentVboId = 0
        }
        if (translucentEboId != 0) {
            graphicsBackend.deleteBuffer(translucentEboId)
            translucentEboId = 0
        }
        translucentVboTracker.reset()
        translucentEboTracker.reset()
    }

    private fun configureVao(vao: Int, vbo: Int, ebo: Int) {
        graphicsBackend.bindVertexArray(vao)
        graphicsBackend.bindBuffer(GlConstants.GL_ARRAY_BUFFER, vbo)
        graphicsBackend.bindBuffer(GlConstants.GL_ELEMENT_ARRAY_BUFFER, ebo)

        // Single 12-byte packed uvec3 attribute (fed as 3 raw floats / 12 bytes)
        graphicsBackend.enableVertexAttribArray(0)
        graphicsBackend.vertexAttribIPointer(
            0,
            FLOATS_PER_VERTEX,
            GlConstants.GL_UNSIGNED_INT,
            VERTEX_STRIDE_BYTES,
            0
        )

        graphicsBackend.bindVertexArray(0)
        graphicsBackend.bindBuffer(GlConstants.GL_ARRAY_BUFFER, 0)
    }

    /**
     * Generates CPU-side geometry synchronously via `:core`'s [ChunkGeometryBuilder] and stores
     * the resulting raw [FloatArray] vertex buffers pending OpenGL upload.
     */
    fun generateMeshData(
        world: World,
        texturePipeline: TexturePipeline,
        leavesQualityMode: LeavesQualityMode = LeavesQualityMode.DEFAULT,
        smoothLightingConfig: SmoothLightingConfig = SmoothLightingConfig(),
        ambientOcclusionEnabled: Boolean = true,
        fpsEstimate: Int = 60
    ) {
        val builder = threadLocalGeometryBuilder.get() ?: ChunkGeometryBuilder()
        val output = builder.buildChunkGeometry(
            world = world,
            chunk = chunk,
            tileResolver = texturePipeline,
            leavesQualityMode = leavesQualityMode,
            smoothLightingConfig = smoothLightingConfig,
            ambientOcclusionEnabled = ambientOcclusionEnabled,
            fpsEstimate = fpsEstimate
        )
        applyMeshOutput(output, texturePipeline)
    }

    /**
     * Applies pre-computed raw [FloatArray] geometry emitted by `:core`'s [ParallelChunkMesher]
     * worker threads without performing geometry math on the GL thread.
     */
    fun applyMeshOutput(output: ChunkMeshOutput, texturePipeline: TexturePipeline? = null) {
        if (texturePipeline != null) {
            lastTexturePipeline = texturePipeline
        }
        val hadGeometry = opaqueIndexCount > 0 || cutoutIndexCount > 0 || translucentIndexCount > 0

        rawOpaqueVertices = output.opaqueVertices
        opaqueVertexFloatLength = output.opaqueVertexFloatLength
        rawOpaqueIndices = output.opaqueIndices
        opaqueIndexArrayLength = output.opaqueIndexLength
        opaqueIndexCount = output.opaqueIndexLength
        opaqueQuadCount = output.opaqueQuadCount
        opaqueFacesCount = output.opaqueFacesCount

        rawCutoutVertices = output.cutoutVertices
        cutoutVertexFloatLength = output.cutoutVertexFloatLength
        rawCutoutIndices = output.cutoutIndices
        cutoutIndexArrayLength = output.cutoutIndexLength
        cutoutIndexCount = output.cutoutIndexLength
        cutoutQuadCount = output.cutoutQuadCount
        cutoutFacesCount = output.cutoutFacesCount

        rawTransparentVertices = output.transparentVertices
        transparentVertexFloatLength = output.transparentVertexFloatLength
        rawTransparentIndices = output.transparentIndices
        transparentIndexArrayLength = output.transparentIndexLength
        translucentIndexCount = output.transparentIndexLength
        translucentQuadCount = output.transparentQuadCount
        translucentFacesCount = output.transparentFacesCount

        culledFacesCount = output.culledFacesCount
        rebuildCount++
        hasPendingGpuUpload = (opaqueIndexCount > 0 || cutoutIndexCount > 0 || translucentIndexCount > 0 || hadGeometry)
    }

    /**
     * Returns a snapshot of generated (u, v) atlas pairs from current CPU vertex [FloatArray] data.
     */
    fun getGeneratedUvs(transparentPass: Boolean): List<Pair<Float, Float>> {
        val pipeline = lastTexturePipeline
        val result = ArrayList<Pair<Float, Float>>()
        if (!transparentPass) {
            appendDecodedUvs(rawOpaqueVertices, opaqueVertexFloatLength, pipeline, result)
        } else {
            appendDecodedUvs(rawCutoutVertices, cutoutVertexFloatLength, pipeline, result)
            appendDecodedUvs(rawTransparentVertices, transparentVertexFloatLength, pipeline, result)
        }
        return result
    }

    private fun appendDecodedUvs(
        arr: FloatArray,
        floatLen: Int,
        pipeline: TexturePipeline?,
        out: MutableList<Pair<Float, Float>>
    ) {
        var i = 0
        while (i + 2 < floatLen) {
            val w1 = arr[i + 1].toRawBits()
            val w2 = arr[i + 2].toRawBits()
            val tileU = (w1 ushr 19) and 0x1F
            val tileV = (w1 ushr 24) and 0x1F
            val tileIdx = w2 and 0xFF
            if (pipeline != null) {
                val rect = pipeline.getAtlasUv(pipeline.getAtlasTileIdByIndex(tileIdx))
                val uNorm = tileU.toFloat().coerceIn(0f, 1f)
                val vNorm = tileV.toFloat().coerceIn(0f, 1f)
                val u = rect.uMin + (rect.uMax - rect.uMin) * uNorm
                val v = rect.vMin + (rect.vMax - rect.vMin) * vNorm
                out.add(Pair(u, v))
            } else {
                out.add(Pair(tileU.toFloat(), tileV.toFloat()))
            }
            i += FLOATS_PER_VERTEX
        }
    }

    /**
     * Returns a snapshot of decoded `(r, g, b)` vertex tint colors from current CPU vertex data.
     */
    fun getGeneratedVertexColors(transparentPass: Boolean = false): List<Triple<Float, Float, Float>> {
        val result = ArrayList<Triple<Float, Float, Float>>()
        if (!transparentPass) {
            appendDecodedColors(rawOpaqueVertices, opaqueVertexFloatLength, result)
        } else {
            appendDecodedColors(rawCutoutVertices, cutoutVertexFloatLength, result)
            appendDecodedColors(rawTransparentVertices, transparentVertexFloatLength, result)
        }
        return result
    }

    private fun appendDecodedColors(
        arr: FloatArray,
        floatLen: Int,
        out: MutableList<Triple<Float, Float, Float>>
    ) {
        var i = 0
        while (i + 2 < floatLen) {
            val w2 = arr[i + 2].toRawBits()
            out.add(ChunkGeometryBuilder.decodeVertexColor(w2))
            i += FLOATS_PER_VERTEX
        }
    }

    /**
     * Uploads raw [FloatArray] / [ShortArray] mesh buffers to OpenGL ES 3.2 VBO/EBOs.
     * `:core`'s [NativeBufferPool] owns DirectByteBuffer staging and 1/tick Flood GC lifecycle;
     * `:app` strictly binds buffers to OpenGL.
     */
    fun uploadCpuMeshToGpu(
        bufferPool: NativeBufferPool? = null,
        currentFrameIndex: Long = 0L
    ) {
        var allReady = true

        if (opaqueIndexCount > 0 && opaqueVertexFloatLength > 0) {
            if (initOpaqueGl() && isOpaqueReady) {
                uploadPassToGpu(
                    vboId = opaqueVboId,
                    eboId = opaqueEboId,
                    vertices = rawOpaqueVertices,
                    vertexFloatLength = opaqueVertexFloatLength,
                    indices = rawOpaqueIndices,
                    indexLength = opaqueIndexArrayLength,
                    vboTracker = opaqueVboTracker,
                    eboTracker = opaqueEboTracker,
                    bufferPool = bufferPool,
                    currentFrameIndex = currentFrameIndex
                )
            } else {
                allReady = false
            }
        } else if (hasOpaqueGpuBuffers) {
            releaseOpaqueGl()
        }

        if (cutoutIndexCount > 0 && cutoutVertexFloatLength > 0) {
            if (initCutoutGl() && isCutoutReady) {
                uploadPassToGpu(
                    vboId = cutoutVboId,
                    eboId = cutoutEboId,
                    vertices = rawCutoutVertices,
                    vertexFloatLength = cutoutVertexFloatLength,
                    indices = rawCutoutIndices,
                    indexLength = cutoutIndexArrayLength,
                    vboTracker = cutoutVboTracker,
                    eboTracker = cutoutEboTracker,
                    bufferPool = bufferPool,
                    currentFrameIndex = currentFrameIndex
                )
            } else {
                allReady = false
            }
        } else if (hasCutoutGpuBuffers) {
            releaseCutoutGl()
        }

        if (translucentIndexCount > 0 && transparentVertexFloatLength > 0) {
            if (initTranslucentGl() && isTranslucentReady) {
                uploadPassToGpu(
                    vboId = translucentVboId,
                    eboId = translucentEboId,
                    vertices = rawTransparentVertices,
                    vertexFloatLength = transparentVertexFloatLength,
                    indices = rawTransparentIndices,
                    indexLength = transparentIndexArrayLength,
                    vboTracker = translucentVboTracker,
                    eboTracker = translucentEboTracker,
                    bufferPool = bufferPool,
                    currentFrameIndex = currentFrameIndex
                )
            } else {
                allReady = false
            }
        } else if (hasTranslucentGpuBuffers) {
            releaseTranslucentGl()
        }

        if (allReady) {
            trimCpuArrays()
            hasPendingGpuUpload = false
        } else {
            hasPendingGpuUpload = true
        }
    }

    private fun trimCpuArrays() {
        val recycler = arrayRecycler
        val ov = rawOpaqueVertices
        val oi = rawOpaqueIndices
        rawOpaqueVertices = ChunkGeometryBuilder.EMPTY_FLOAT_ARRAY
        rawOpaqueIndices = ChunkGeometryBuilder.EMPTY_SHORT_ARRAY
        opaqueVertexFloatLength = 0
        opaqueIndexArrayLength = 0
        if (ov.isNotEmpty()) recycler.returnFloatArray(ov)
        if (oi.isNotEmpty()) recycler.returnShortArray(oi)

        val cv = rawCutoutVertices
        val ci = rawCutoutIndices
        rawCutoutVertices = ChunkGeometryBuilder.EMPTY_FLOAT_ARRAY
        rawCutoutIndices = ChunkGeometryBuilder.EMPTY_SHORT_ARRAY
        cutoutVertexFloatLength = 0
        cutoutIndexArrayLength = 0
        if (cv.isNotEmpty()) recycler.returnFloatArray(cv)
        if (ci.isNotEmpty()) recycler.returnShortArray(ci)

        val tv = rawTransparentVertices
        val ti = rawTransparentIndices
        rawTransparentVertices = ChunkGeometryBuilder.EMPTY_FLOAT_ARRAY
        rawTransparentIndices = ChunkGeometryBuilder.EMPTY_SHORT_ARRAY
        transparentVertexFloatLength = 0
        transparentIndexArrayLength = 0
        if (tv.isNotEmpty()) recycler.returnFloatArray(tv)
        if (ti.isNotEmpty()) recycler.returnShortArray(ti)
    }

    fun buildMesh(
        world: World,
        texturePipeline: TexturePipeline,
        bufferPool: NativeBufferPool? = null,
        currentFrameIndex: Long = 0L,
        leavesQualityMode: LeavesQualityMode = LeavesQualityMode.DEFAULT,
        smoothLightingConfig: SmoothLightingConfig = SmoothLightingConfig(),
        ambientOcclusionEnabled: Boolean = true,
        fpsEstimate: Int = 60
    ) {
        generateMeshData(
            world = world,
            texturePipeline = texturePipeline,
            leavesQualityMode = leavesQualityMode,
            smoothLightingConfig = smoothLightingConfig,
            ambientOcclusionEnabled = ambientOcclusionEnabled,
            fpsEstimate = fpsEstimate
        )
        uploadCpuMeshToGpu(bufferPool = bufferPool, currentFrameIndex = currentFrameIndex)
    }

    fun rebuildMesh(world: World, texturePipeline: TexturePipeline) {
        buildMesh(world, texturePipeline)
    }

    private fun uploadPassToGpu(
        vboId: Int,
        eboId: Int,
        vertices: FloatArray,
        vertexFloatLength: Int,
        indices: ShortArray,
        indexLength: Int,
        vboTracker: ChunkBufferUploadTracker,
        eboTracker: ChunkBufferUploadTracker,
        bufferPool: NativeBufferPool? = null,
        currentFrameIndex: Long = 0L
    ) {
        val uploadStartNs = if (bufferPool != null) System.nanoTime() else 0L
        val staging = threadLocalStaging.get()!!
        val vBytes = vertexFloatLength * 4
        val vDecision = vboTracker.decideUpload(vBytes)
        val pooledV = bufferPool?.borrowAndStageFloats(vertices, vertexFloatLength)
        if (pooledV != null) {
            try {
                uploadWithDecision(GlConstants.GL_ARRAY_BUFFER, vboId, pooledV, vDecision.method, vDecision.newCapacityBytes, vBytes)
            } finally {
                bufferPool.releaseBuffer(pooledV)
            }
        } else {
            val vBuf = staging.ensureVertexBuffer(vBytes)
            vBuf.clear()
            vBuf.put(vertices, 0, vertexFloatLength)
            vBuf.flip()
            uploadWithDecision(GlConstants.GL_ARRAY_BUFFER, vboId, vBuf, vDecision.method, vDecision.newCapacityBytes, vBytes)
        }

        val iBytes = indexLength * 2
        val iDecision = eboTracker.decideUpload(iBytes)
        val pooledI = bufferPool?.borrowAndStageShorts(indices, indexLength)
        if (pooledI != null) {
            try {
                uploadWithDecision(GlConstants.GL_ELEMENT_ARRAY_BUFFER, eboId, pooledI, iDecision.method, iDecision.newCapacityBytes, iBytes)
            } finally {
                bufferPool.releaseBuffer(pooledI)
            }
        } else {
            val iBuf = staging.ensureIndexBuffer(iBytes)
            iBuf.clear()
            iBuf.put(indices, 0, indexLength)
            iBuf.flip()
            uploadWithDecision(GlConstants.GL_ELEMENT_ARRAY_BUFFER, eboId, iBuf, iDecision.method, iDecision.newCapacityBytes, iBytes)
        }

        graphicsBackend.bindBuffer(GlConstants.GL_ARRAY_BUFFER, 0)
        graphicsBackend.bindBuffer(GlConstants.GL_ELEMENT_ARRAY_BUFFER, 0)
        if (bufferPool != null) {
            bufferPool.recordUploadLatency(System.nanoTime() - uploadStartNs)
        }
    }

    private fun uploadWithDecision(
        target: Int,
        handle: Int,
        data: java.nio.Buffer,
        method: BufferUploadMethod,
        capacityBytes: Int,
        uploadBytes: Int
    ) {
        graphicsBackend.bindBuffer(target, handle)
        if (!subDataUploadEnabled) {
            graphicsBackend.uploadBuffer(target, data, GlConstants.GL_STATIC_DRAW)
        } else if (method == BufferUploadMethod.BUFFER_SUB_DATA) {
            graphicsBackend.uploadBufferSubData(target, 0, data)
        } else if (capacityBytes > uploadBytes) {
            graphicsBackend.allocateBuffer(target, capacityBytes, GlConstants.GL_STATIC_DRAW)
            graphicsBackend.uploadBufferSubData(target, 0, data)
        } else {
            graphicsBackend.uploadBuffer(target, data, GlConstants.GL_STATIC_DRAW)
        }
    }

    fun renderOpaque() {
        if (opaqueIndexCount <= 0 || opaqueVaoId == 0) return
        graphicsBackend.bindVertexArray(opaqueVaoId)
        graphicsBackend.drawElements(GlConstants.GL_TRIANGLES, opaqueIndexCount, GlConstants.GL_UNSIGNED_SHORT, 0)
        graphicsBackend.bindVertexArray(0)
    }

    fun renderCutout() {
        if (cutoutIndexCount <= 0 || cutoutVaoId == 0) return
        graphicsBackend.bindVertexArray(cutoutVaoId)
        graphicsBackend.drawElements(GlConstants.GL_TRIANGLES, cutoutIndexCount, GlConstants.GL_UNSIGNED_SHORT, 0)
        graphicsBackend.bindVertexArray(0)
    }

    fun renderTranslucent() {
        if (translucentIndexCount <= 0 || translucentVaoId == 0) return
        graphicsBackend.bindVertexArray(translucentVaoId)
        graphicsBackend.drawElements(GlConstants.GL_TRIANGLES, translucentIndexCount, GlConstants.GL_UNSIGNED_SHORT, 0)
        graphicsBackend.bindVertexArray(0)
    }

    fun renderTransparent() {
        renderCutout()
        renderTranslucent()
    }

    fun render() {
        renderOpaque()
        renderCutout()
        renderTranslucent()
    }

    /**
     * Invalidates stale GPU handles after a GL context loss/recreation WITHOUT invoking `glDelete*`
     * on the new context. If CPU buffers were already trimmed after a prior upload, clears GPU index
     * counts and marks non-empty chunks dirty so buffers and VAOs recreate cleanly.
     */
    fun invalidateGlResources() {
        opaqueVaoId = 0
        opaqueVboId = 0
        opaqueEboId = 0
        cutoutVaoId = 0
        cutoutVboId = 0
        cutoutEboId = 0
        translucentVaoId = 0
        translucentVboId = 0
        translucentEboId = 0
        opaqueVboTracker.reset()
        opaqueEboTracker.reset()
        cutoutVboTracker.reset()
        cutoutEboTracker.reset()
        translucentVboTracker.reset()
        translucentEboTracker.reset()

        if (hasTrimmedCpuArrays && indexCount > 0) {
            opaqueIndexCount = 0
            cutoutIndexCount = 0
            translucentIndexCount = 0
            if (!chunk.isEmpty) {
                chunk.markDirty()
            }
        }
    }

    fun release() {
        releaseOpaqueGl()
        releaseCutoutGl()
        releaseTranslucentGl()
        trimCpuArrays()

        opaqueIndexCount = 0
        cutoutIndexCount = 0
        translucentIndexCount = 0
        opaqueQuadCount = 0
        cutoutQuadCount = 0
        translucentQuadCount = 0
        opaqueFacesCount = 0
        cutoutFacesCount = 0
        translucentFacesCount = 0
        hasPendingGpuUpload = false
    }

    private class StagingScratch {
        private var vertexByteBuf: ByteBuffer = ByteBuffer.allocateDirect(INITIAL_STAGING_V_BYTES).order(ByteOrder.nativeOrder())
        private var vertexFloatView: FloatBuffer = vertexByteBuf.asFloatBuffer()
        private var indexByteBuf: ByteBuffer = ByteBuffer.allocateDirect(INITIAL_STAGING_I_BYTES).order(ByteOrder.nativeOrder())
        private var indexShortView: ShortBuffer = indexByteBuf.asShortBuffer()

        fun ensureVertexBuffer(neededBytes: Int): FloatBuffer {
            if (vertexByteBuf.capacity() < neededBytes) {
                val nextCap = maxOf(neededBytes, vertexByteBuf.capacity() * 2)
                vertexByteBuf = ByteBuffer.allocateDirect(nextCap).order(ByteOrder.nativeOrder())
                vertexFloatView = vertexByteBuf.asFloatBuffer()
            }
            return vertexFloatView
        }

        fun ensureIndexBuffer(neededBytes: Int): ShortBuffer {
            if (indexByteBuf.capacity() < neededBytes) {
                val nextCap = maxOf(neededBytes, indexByteBuf.capacity() * 2)
                indexByteBuf = ByteBuffer.allocateDirect(nextCap).order(ByteOrder.nativeOrder())
                indexShortView = indexByteBuf.asShortBuffer()
            }
            return indexShortView
        }
    }

    companion object {
        private const val TAG = "Tessellate.ChunkMesh"
        const val FLOATS_PER_VERTEX = ChunkGeometryBuilder.FLOATS_PER_VERTEX
        const val VERTEX_STRIDE_BYTES = ChunkGeometryBuilder.VERTEX_STRIDE_BYTES // 12 bytes
        private const val INITIAL_STAGING_V_BYTES = 65_536
        private const val INITIAL_STAGING_I_BYTES = 32_768

        private val threadLocalStaging = ThreadLocal.withInitial { StagingScratch() }
        private val threadLocalGeometryBuilder = ThreadLocal.withInitial { ChunkGeometryBuilder() }

        fun shouldRenderFace(block: BlockType, neighbor: BlockType): Boolean {
            return ChunkGeometryBuilder.shouldRenderFace(block, neighbor)
        }
    }
}
