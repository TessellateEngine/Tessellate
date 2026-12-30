// Total tests in this file: 17
package com.nitrous.tessellate

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.entity.EntityRenderer
import com.nitrous.tessellate.graphics.Camera3D
import com.nitrous.tessellate.graphics.GlConstants
import com.nitrous.tessellate.graphics.GlStateSnapshot
import com.nitrous.tessellate.graphics.GraphicsBackend
import com.nitrous.tessellate.graphics.PanoramaCapture
import com.nitrous.tessellate.graphics.PanoramaCaptureResult
import com.nitrous.tessellate.graphics.PanoramaFace
import com.nitrous.tessellate.graphics.PanoramaStepOutcome
import com.nitrous.tessellate.graphics.TessellateSurfaceView
import com.nitrous.tessellate.registry.AndroidRegistryBootstrap
import com.nitrous.tessellate.scene.VoxelMesh
import com.nitrous.tessellate.settings.SystemSettingsActions
import com.nitrous.tessellate.texture.AstcAssetParser
import com.nitrous.tessellate.texture.AstcParseResult
import com.nitrous.tessellate.texture.TextureConstants
import com.nitrous.tessellate.texture.TexturePipeline
import com.nitrous.tessellate.ui.UiBatchRenderer
import com.nitrous.tessellate.world.AtlasTileResolver
import com.nitrous.tessellate.world.BlockType
import com.nitrous.tessellate.world.Chunk
import com.nitrous.tessellate.world.ChunkGeometryBuilder
import com.nitrous.tessellate.world.ChunkMesh
import com.nitrous.tessellate.world.ChunkMeshOutput
import com.nitrous.tessellate.world.NativeBufferPool
import com.nitrous.tessellate.world.ParallelChunkMesher
import com.nitrous.tessellate.world.TypedValue
import com.nitrous.tessellate.world.World
import com.nitrous.tessellate.world.WorldRenderer
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import java.util.IdentityHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import com.nitrous.tessellate.karmi.dom.KarmiJsonObject as JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// --- Merged from Tdd032AstcPipelineTest.kt (5 tests) ---
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd032AstcPipelineTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    private class AstcMockBackend(
        var extensions: String? = "GL_OES_EGL_image GL_KHR_texture_compression_astc_ldr",
        var failCompressedUpload: Boolean = false
    ) : GraphicsBackend {
        var nextHandle = 200
        val activeTextures = LinkedHashSet<Int>()
        val deletedTextures = mutableListOf<Int>()
        val compressedUploads = mutableListOf<String>()
        val uncompressedUploads = mutableListOf<String>()

        override fun initialize() {}
        override fun clear(r: Float, g: Float, b: Float, a: Float) {}
        override fun createVertexArray(): Int = nextHandle++
        override fun bindVertexArray(handle: Int) {}
        override fun deleteVertexArray(handle: Int) {}
        override fun createBuffer(): Int = nextHandle++
        override fun bindBuffer(target: Int, handle: Int) {}
        override fun allocateBuffer(target: Int, sizeBytes: Int, usage: Int) {}
        override fun uploadBuffer(target: Int, data: Buffer, usage: Int) {}
        override fun uploadBufferSubData(target: Int, offsetBytes: Int, data: Buffer) {}
        override fun deleteBuffer(handle: Int) {}
        override fun enableVertexAttribArray(index: Int) {}
        override fun vertexAttribPointer(index: Int, size: Int, type: Int, normalized: Boolean, stride: Int, offset: Int) {}
        override fun vertexAttribIPointer(index: Int, size: Int, type: Int, stride: Int, offset: Int) {}
        override fun vertexAttribDivisor(index: Int, divisor: Int) {}
        override fun drawArrays(mode: Int, first: Int, count: Int) {}
        override fun drawElements(mode: Int, count: Int, type: Int, offset: Int) {}
        override fun drawElementsInstanced(mode: Int, count: Int, type: Int, offset: Int, instanceCount: Int) {}
        override fun createProgram(vertexSource: String, fragmentSource: String): Int = nextHandle++
        override fun deleteProgram(program: Int) {}
        override fun useProgram(program: Int) {}
        override fun getUniformLocation(program: Int, name: String): Int = 1
        override fun setUniform1i(location: Int, value: Int) {}
        override fun setUniform1f(location: Int, value: Float) {}
        override fun setUniform3f(location: Int, x: Float, y: Float, z: Float) {}
        override fun setUniform4f(location: Int, x: Float, y: Float, z: Float, w: Float) {}
        override fun setUniform4fv(location: Int, count: Int, values: FloatArray, offset: Int) {}
        override fun setUniformMatrix4(location: Int, matrix: FloatArray) {}

        override fun createTexture(): Int {
            val id = nextHandle++
            activeTextures.add(id)
            return id
        }

        override fun deleteTexture(handle: Int) {
            deletedTextures.add(handle)
            activeTextures.remove(handle)
        }

        override fun activeTexture(textureUnit: Int) {}
        override fun bindTexture(target: Int, handle: Int) {}
        override fun setTextureParameteri(target: Int, pname: Int, param: Int) {}

        override fun uploadTexture2D(
            target: Int,
            level: Int,
            internalFormat: Int,
            width: Int,
            height: Int,
            border: Int,
            format: Int,
            type: Int,
            pixels: Buffer?
        ) {
            uncompressedUploads.add("${width}x${height}")
        }

        override fun uploadTextureSubImage2D(
            target: Int,
            level: Int,
            xOffset: Int,
            yOffset: Int,
            width: Int,
            height: Int,
            format: Int,
            type: Int,
            pixels: Buffer
        ) {}

        override fun queryExtensions(): String? = extensions

        override fun compressedTexImage2D(
            target: Int,
            level: Int,
            internalFormat: Int,
            width: Int,
            height: Int,
            border: Int,
            data: Buffer
        ): Boolean {
            if (failCompressedUpload) return false
            compressedUploads.add("0x${Integer.toHexString(internalFormat)}:${width}x${height}:${data.remaining()}")
            return true
        }

        override fun setDepthTest(enabled: Boolean) {}
        override fun setDepthFunc(func: Int) {}
        override fun setCullFace(enabled: Boolean) {}
        override fun setFrontFace(mode: Int) {}
        override fun setCullFaceMode(mode: Int) {}
        override fun setBlending(enabled: Boolean) {}
    }

    @Test
    fun `generated astc assets exist, have valid 16-byte headers, and source PNGs + atlas remain intact`() {
        for (id in TextureConstants.ASTC_CANDIDATE_IDS) {
            val pngBytes = context.assets.open(TextureConstants.getAssetPath(id)).use { it.readBytes() }
            assertTrue("Source PNG for $id must remain present", pngBytes.isNotEmpty())

            val astcBytes = context.assets.open(TextureConstants.getAstcAssetPath(id)).use { it.readBytes() }
            val parsed = AstcAssetParser.parse(astcBytes)
            assertTrue("Expected valid generated .astc asset for $id, got $parsed", parsed is AstcParseResult.Success)
            val tex = (parsed as AstcParseResult.Success).texture
            assertEquals(4, tex.blockWidth)
            assertEquals(4, tex.blockHeight)
            assertEquals(0x93B0, tex.glInternalFormat)
            assertTrue(tex.width > 0 && tex.height > 0)
        }

        // World block atlas tiles must NOT be ASTC candidates
        for (id in TextureConstants.ALL_PROTOTYPE_IDS + TextureConstants.ALL_BLOCK_IDS) {
            assertFalse("Block/atlas tile $id must remain PNG-only", TextureConstants.isAstcCandidate(id))
        }
    }

    @Test
    fun `astc-capable device uploads compressed texture directly without uncompressed upload`() {
        val backend = AstcMockBackend(extensions = "GL_EXT_foo GL_KHR_texture_compression_astc_ldr")
        val pipeline = TexturePipeline(context, backend)
        pipeline.initGl()
        assertTrue(pipeline.isAstcSupported)

        backend.compressedUploads.clear()
        backend.uncompressedUploads.clear()

        assertTrue(pipeline.loadTexture(TextureConstants.UI_GUI_WIDGETS, TextureConstants.getAssetPath(TextureConstants.UI_GUI_WIDGETS)))
        assertEquals(1, backend.compressedUploads.size)
        assertEquals(0, backend.uncompressedUploads.size)
        assertTrue(pipeline.getDiagnostic(TextureConstants.UI_GUI_WIDGETS).message.contains("ASTC_4x4"))
        assertNotEquals(0, pipeline.getTextureHandle(TextureConstants.UI_GUI_WIDGETS))

        // Atlas stays uncompressed PNG
        assertTrue(pipeline.loadTexture(TextureConstants.PROTO_GRASS, TextureConstants.getAssetPath(TextureConstants.PROTO_GRASS)))
        assertEquals(1, backend.compressedUploads.size)
        assertEquals(1, backend.uncompressedUploads.size)
    }

    @Test
    fun `unsupported device and safe mode override fall back transparently to PNG`() {
        // 1. Device without GL_KHR_texture_compression_astc_ldr
        val unsupportedBackend = AstcMockBackend(extensions = "GL_OES_EGL_image GL_EXT_texture_filter_anisotropic")
        val pipelineUnsupported = TexturePipeline(context, unsupportedBackend)
        pipelineUnsupported.initGl()
        assertFalse(pipelineUnsupported.isAstcSupported)

        unsupportedBackend.compressedUploads.clear()
        unsupportedBackend.uncompressedUploads.clear()
        assertTrue(pipelineUnsupported.loadTexture(TextureConstants.UI_GUI_INVENTORY, TextureConstants.getAssetPath(TextureConstants.UI_GUI_INVENTORY)))
        assertEquals(0, unsupportedBackend.compressedUploads.size)
        assertEquals(1, unsupportedBackend.uncompressedUploads.size)
        assertTrue(pipelineUnsupported.getDiagnostic(TextureConstants.UI_GUI_INVENTORY).message.contains("ARGB_8888"))

        // 2. Device supports ASTC, but Safe Mode disables ASTC
        val supportedBackend = AstcMockBackend(extensions = "GL_KHR_texture_compression_astc_ldr")
        val pipelineSafeMode = TexturePipeline(context, supportedBackend).apply {
            allowAstcTextures = false
        }
        pipelineSafeMode.initGl()
        assertTrue(pipelineSafeMode.isAstcSupported)

        supportedBackend.compressedUploads.clear()
        supportedBackend.uncompressedUploads.clear()
        assertTrue(pipelineSafeMode.loadTexture(TextureConstants.UI_GUI_WIDGETS, TextureConstants.getAssetPath(TextureConstants.UI_GUI_WIDGETS)))
        assertEquals(0, supportedBackend.compressedUploads.size)
        assertEquals(1, supportedBackend.uncompressedUploads.size)
    }

    @Test
    fun `missing, corrupt, and failed compressed upload clean up partial GL handle and fall back to PNG`() {
        // 1. Missing .astc file
        val missingBackend = AstcMockBackend()
        val missingPipeline = TexturePipeline(context, missingBackend) { path ->
            if (path.endsWith(".astc")) throw IOException("Simulated missing .astc")
            context.assets.open(path)
        }
        missingPipeline.initGl()
        missingBackend.compressedUploads.clear()
        missingBackend.uncompressedUploads.clear()
        assertTrue(missingPipeline.loadTexture(TextureConstants.UI_GUI_WIDGETS, TextureConstants.getAssetPath(TextureConstants.UI_GUI_WIDGETS)))
        assertEquals(0, missingBackend.compressedUploads.size)
        assertEquals(1, missingBackend.uncompressedUploads.size)

        // 2. Corrupt .astc file
        val corruptBackend = AstcMockBackend()
        val corruptPipeline = TexturePipeline(context, corruptBackend) { path ->
            if (path.endsWith(".astc")) ByteArrayInputStream(byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x04))
            else context.assets.open(path)
        }
        corruptPipeline.initGl()
        corruptBackend.compressedUploads.clear()
        corruptBackend.uncompressedUploads.clear()
        assertTrue(corruptPipeline.loadTexture(TextureConstants.UI_GUI_WIDGETS, TextureConstants.getAssetPath(TextureConstants.UI_GUI_WIDGETS)))
        assertEquals(0, corruptBackend.compressedUploads.size)
        assertEquals(1, corruptBackend.uncompressedUploads.size)

        // 3. GPU compressed upload failure -> MUST delete incomplete texture handle before falling back to PNG
        val uploadFailBackend = AstcMockBackend(failCompressedUpload = true)
        val uploadFailPipeline = TexturePipeline(context, uploadFailBackend)
        uploadFailPipeline.initGl()
        uploadFailBackend.deletedTextures.clear()
        uploadFailBackend.uncompressedUploads.clear()
        val activeBefore = uploadFailBackend.activeTextures.size

        assertTrue(uploadFailPipeline.loadTexture(TextureConstants.UI_GUI_WIDGETS, TextureConstants.getAssetPath(TextureConstants.UI_GUI_WIDGETS)))
        assertEquals("Failed compressed texture handle must be deleted before PNG fallback", 1, uploadFailBackend.deletedTextures.size)
        assertEquals("PNG fallback must be uploaded once", 1, uploadFailBackend.uncompressedUploads.size)
        assertEquals("Exactly one active texture handle should exist for the loaded PNG", activeBefore + 1, uploadFailBackend.activeTextures.size)
    }

    @Test
    fun `astc parser rejects invalid magic, truncated header, unsupported footprint, and truncated payload`() {
        assertTrue(AstcAssetParser.parse(byteArrayOf(1, 2, 3)).let { it is AstcParseResult.Invalid })
        val badMagic = ByteArray(32).apply { this[0] = 0x7F }
        assertTrue(AstcAssetParser.parse(badMagic) is AstcParseResult.Invalid)
        val badBlock = ByteArray(32).apply {
            this[0] = AstcAssetParser.ASTC_MAGIC_0
            this[1] = AstcAssetParser.ASTC_MAGIC_1
            this[2] = AstcAssetParser.ASTC_MAGIC_2
            this[3] = AstcAssetParser.ASTC_MAGIC_3
            this[4] = 7; this[5] = 7; this[6] = 1
            this[7] = 16; this[10] = 16; this[13] = 1
        }
        assertTrue(AstcAssetParser.parse(badBlock) is AstcParseResult.Invalid)
        val truncatedPayload = ByteArray(20).apply {
            this[0] = AstcAssetParser.ASTC_MAGIC_0
            this[1] = AstcAssetParser.ASTC_MAGIC_1
            this[2] = AstcAssetParser.ASTC_MAGIC_2
            this[3] = AstcAssetParser.ASTC_MAGIC_3
            this[4] = 4; this[5] = 4; this[6] = 1
            this[7] = 8; this[10] = 8; this[13] = 1 // needs 2x2x16 = 64 payload bytes, only has 4
        }
        assertTrue(AstcAssetParser.parse(truncatedPayload) is AstcParseResult.Invalid)
    }
}

// --- Merged from Tdd032MesherAllocationTest.kt (4 tests) ---
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd032MesherAllocationTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AndroidRegistryBootstrap.initialize(context)
    }

    private class CapturingUploadBackend : GraphicsBackend {
        private var nextHandle = 10
        private var boundVbo = 0
        private var boundEbo = 0

        val uploadedVertexFloats = mutableMapOf<Int, FloatArray>()
        val uploadedIndexShorts = mutableMapOf<Int, ShortArray>()

        override fun initialize() {}
        override fun clear(r: Float, g: Float, b: Float, a: Float) {}
        override fun createVertexArray(): Int = nextHandle++
        override fun bindVertexArray(handle: Int) {}
        override fun deleteVertexArray(handle: Int) {}
        override fun createBuffer(): Int = nextHandle++

        override fun bindBuffer(target: Int, handle: Int) {
            if (target == GlConstants.GL_ARRAY_BUFFER) boundVbo = handle
            if (target == GlConstants.GL_ELEMENT_ARRAY_BUFFER) boundEbo = handle
        }

        override fun allocateBuffer(target: Int, sizeBytes: Int, usage: Int) {}

        override fun uploadBuffer(target: Int, data: Buffer, usage: Int) {
            when (target) {
                GlConstants.GL_ARRAY_BUFFER -> {
                    val out = when (data) {
                        is FloatBuffer -> {
                            val dup = data.duplicate()
                            FloatArray(dup.remaining()).also { dup.get(it) }
                        }
                        is ByteBuffer -> {
                            val dup = data.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
                            FloatArray(dup.remaining()).also { dup.get(it) }
                        }
                        else -> FloatArray(0)
                    }
                    uploadedVertexFloats[boundVbo] = out
                }
                GlConstants.GL_ELEMENT_ARRAY_BUFFER -> {
                    val out = when (data) {
                        is ShortBuffer -> {
                            val dup = data.duplicate()
                            ShortArray(dup.remaining()).also { dup.get(it) }
                        }
                        is ByteBuffer -> {
                            val dup = data.duplicate().order(ByteOrder.nativeOrder()).asShortBuffer()
                            ShortArray(dup.remaining()).also { dup.get(it) }
                        }
                        else -> ShortArray(0)
                    }
                    uploadedIndexShorts[boundEbo] = out
                }
            }
        }

        override fun uploadBufferSubData(target: Int, offsetBytes: Int, data: Buffer) {}
        override fun deleteBuffer(handle: Int) {}
        override fun enableVertexAttribArray(index: Int) {}
        override fun vertexAttribPointer(index: Int, size: Int, type: Int, normalized: Boolean, stride: Int, offset: Int) {}
        override fun vertexAttribIPointer(index: Int, size: Int, type: Int, stride: Int, offset: Int) {}
        override fun vertexAttribDivisor(index: Int, divisor: Int) {}
        override fun drawArrays(mode: Int, first: Int, count: Int) {}
        override fun drawElements(mode: Int, count: Int, type: Int, offset: Int) {}
        override fun drawElementsInstanced(mode: Int, count: Int, type: Int, offset: Int, instanceCount: Int) {}
        override fun createProgram(vertexSource: String, fragmentSource: String): Int = nextHandle++
        override fun deleteProgram(program: Int) {}
        override fun useProgram(program: Int) {}
        override fun getUniformLocation(program: Int, name: String): Int = 1
        override fun setUniform1i(location: Int, value: Int) {}
        override fun setUniform1f(location: Int, value: Float) {}
        override fun setUniform3f(location: Int, x: Float, y: Float, z: Float) {}
        override fun setUniform4f(location: Int, x: Float, y: Float, z: Float, w: Float) {}
        override fun setUniform4fv(location: Int, count: Int, values: FloatArray, offset: Int) {}
        override fun setUniformMatrix4(location: Int, matrix: FloatArray) {}
        override fun createTexture(): Int = nextHandle++
        override fun deleteTexture(handle: Int) {}
        override fun activeTexture(textureUnit: Int) {}
        override fun bindTexture(target: Int, handle: Int) {}
        override fun setTextureParameteri(target: Int, pname: Int, param: Int) {}
        override fun uploadTexture2D(
            target: Int,
            level: Int,
            internalFormat: Int,
            width: Int,
            height: Int,
            border: Int,
            format: Int,
            type: Int,
            pixels: Buffer?
        ) {}
        override fun uploadTextureSubImage2D(
            target: Int,
            level: Int,
            xOffset: Int,
            yOffset: Int,
            width: Int,
            height: Int,
            format: Int,
            type: Int,
            pixels: Buffer
        ) {}
        override fun setDepthTest(enabled: Boolean) {}
        override fun setDepthFunc(func: Int) {}
        override fun setCullFace(enabled: Boolean) {}
        override fun setFrontFace(mode: Int) {}
        override fun setCullFaceMode(mode: Int) {}
        override fun setBlending(enabled: Boolean) {}
    }

    private fun deterministicTileResolver(): AtlasTileResolver {
        return AtlasTileResolver { texId -> (texId.hashCode() and 0x7F).coerceAtLeast(1) }
    }

    @Test
    fun `empty snapshotBlockData uses canonical emptyMap fast path and tracks updates accurately`() {
        val chunk = Chunk(0, 0, 0)
        assertSame(emptyMap<Int, Map<String, TypedValue>>(), chunk.snapshotBlockData())

        chunk.setBlock(1, 2, 3, BlockType.STONE)
        assertSame(emptyMap<Int, Map<String, TypedValue>>(), chunk.snapshotBlockData())

        chunk.setBlockData(1, 2, 3, "devpaint", TypedValue.BooleanValue(true))
        val snap = chunk.snapshotBlockData()
        assertEquals(1, snap.size)
        assertEquals(TypedValue.BooleanValue(true), snap[chunk.getBlockIndex(1, 2, 3)]?.get("devpaint"))

        // Replacing block clears metadata and restores empty fast path
        chunk.setBlock(1, 2, 3, BlockType.DIRT)
        assertSame(emptyMap<Int, Map<String, TypedValue>>(), chunk.snapshotBlockData())

        // Explicit restore & clear via fill
        chunk.restoreBlockData(mapOf(42 to mapOf("tag" to TypedValue.IntValue(7))))
        assertEquals(TypedValue.IntValue(7), chunk.snapshotBlockData()[42]?.get("tag"))
        chunk.fill(BlockType.STONE)
        assertSame(emptyMap<Int, Map<String, TypedValue>>(), chunk.snapshotBlockData())
    }

    @Test
    fun `valid count zero, trailing unused capacity, and exact capacity are honored without reading garbage`() {
        val world = World(chunksX = 1, chunksY = 1, chunksZ = 1)
        val chunk = world.getChunk(0, 0, 0)!!
        chunk.fill(BlockType.AIR)
        chunk.setBlock(4, 4, 4, BlockType.STONE)
        chunk.recalculateEmpty()

        val pipeline = TexturePipeline(context)
        val built = ChunkGeometryBuilder().buildChunkGeometry(world, chunk, pipeline)

        // 1 isolated cube (6 faces = 6 quads = 72 floats, 36 indices):
        // backing arrays retain initial capacity while valid length matches exact geometry counts.
        assertEquals(72, built.opaqueVertexFloatLength)
        assertEquals(36, built.opaqueIndexLength)
        assertTrue(built.opaqueVertices.size > built.opaqueVertexFloatLength)
        assertTrue(built.opaqueIndices.size > built.opaqueIndexLength)
        assertEquals(0, built.cutoutVertexFloatLength)
        assertEquals(0, built.cutoutIndexLength)
        assertSame(ChunkGeometryBuilder.EMPTY_FLOAT_ARRAY, built.cutoutVertices)
        assertSame(ChunkGeometryBuilder.EMPTY_SHORT_ARRAY, built.cutoutIndices)
        assertEquals(0, built.transparentVertexFloatLength)
        assertEquals(0, built.transparentIndexLength)

        // Inject sentinel values into unused trailing capacity and confirm GPU upload stops at valid length.
        val paddedVerts = FloatArray(built.opaqueVertexFloatLength + 24) { Float.fromBits(0x3F123456) }
        System.arraycopy(built.opaqueVertices, 0, paddedVerts, 0, built.opaqueVertexFloatLength)
        val paddedInds = ShortArray(built.opaqueIndexLength + 12) { 9999.toShort() }
        System.arraycopy(built.opaqueIndices, 0, paddedInds, 0, built.opaqueIndexLength)

        val paddedOutput = ChunkMeshOutput(
            chunk = chunk,
            opaqueVertices = paddedVerts,
            opaqueVertexFloatLength = built.opaqueVertexFloatLength,
            opaqueIndices = paddedInds,
            opaqueIndexLength = built.opaqueIndexLength,
            opaqueQuadCount = built.opaqueQuadCount,
            opaqueFacesCount = built.opaqueFacesCount,
            transparentVertices = ChunkGeometryBuilder.EMPTY_FLOAT_ARRAY,
            transparentVertexFloatLength = 0,
            transparentIndices = ChunkGeometryBuilder.EMPTY_SHORT_ARRAY,
            transparentIndexLength = 0,
            transparentQuadCount = 0,
            transparentFacesCount = 0,
            culledFacesCount = built.culledFacesCount
        )

        val backendPadded = CapturingUploadBackend()
        val meshPadded = ChunkMesh(chunk, backendPadded)
        meshPadded.applyMeshOutput(paddedOutput, pipeline)
        assertEquals(built.opaqueVertexFloatLength / 3, meshPadded.getGeneratedUvs(false).size)
        assertEquals(built.opaqueVertexFloatLength / 3, meshPadded.getGeneratedVertexColors(false).size)
        meshPadded.uploadCpuMeshToGpu(bufferPool = NativeBufferPool(capacity = 8, defaultBufferBytes = 4096))

        val uploadedVertsPadded = backendPadded.uploadedVertexFloats.values.single()
        val uploadedIndsPadded = backendPadded.uploadedIndexShorts.values.single()
        assertEquals(built.opaqueVertexFloatLength, uploadedVertsPadded.size)
        assertEquals(built.opaqueIndexLength, uploadedIndsPadded.size)

        // Exact-capacity arrays upload identically.
        val exactVerts = built.opaqueVertices.copyOf(built.opaqueVertexFloatLength)
        val exactInds = built.opaqueIndices.copyOf(built.opaqueIndexLength)
        val exactOutput = ChunkMeshOutput(
            chunk = chunk,
            opaqueVertices = exactVerts,
            opaqueVertexFloatLength = exactVerts.size,
            opaqueIndices = exactInds,
            opaqueIndexLength = exactInds.size,
            opaqueQuadCount = built.opaqueQuadCount,
            opaqueFacesCount = built.opaqueFacesCount,
            transparentVertices = ChunkGeometryBuilder.EMPTY_FLOAT_ARRAY,
            transparentVertexFloatLength = 0,
            transparentIndices = ChunkGeometryBuilder.EMPTY_SHORT_ARRAY,
            transparentIndexLength = 0,
            transparentQuadCount = 0,
            transparentFacesCount = 0,
            culledFacesCount = built.culledFacesCount
        )
        val backendExact = CapturingUploadBackend()
        val meshExact = ChunkMesh(chunk, backendExact)
        meshExact.applyMeshOutput(exactOutput, pipeline)
        meshExact.uploadCpuMeshToGpu(bufferPool = NativeBufferPool(capacity = 8, defaultBufferBytes = 4096))

        assertArrayEquals(
            exactVerts.map { it.toRawBits() }.toIntArray(),
            uploadedVertsPadded.map { it.toRawBits() }.toIntArray()
        )
        assertArrayEquals(exactInds, uploadedIndsPadded)
    }

    @Test
    fun `repeated and mixed block IDs including unknown byte IDs produce deterministic geometry`() {
        val world = World(chunksX = 1, chunksY = 1, chunksZ = 1)
        val chunk = world.getChunk(0, 0, 0)!!
        chunk.fill(BlockType.AIR)

        // Mixed opaque (stone, dirt, grass), cutout (leaves, torch), unknown ID (99 -> AIR), and devpaint
        for (x in 0..3) {
            chunk.setBlock(x, 1, 1, BlockType.STONE)
            chunk.setBlock(x, 2, 1, BlockType.STONE)
            chunk.setBlock(x, 1, 2, BlockType.DIRT)
            chunk.setBlock(x, 2, 2, BlockType.GRASS)
        }
        chunk.setBlock(6, 2, 6, BlockType.LEAVES)
        chunk.setBlock(8, 2, 8, BlockType.TORCH)
        chunk.setBlockData(0, 1, 1, "devpaint", TypedValue.BooleanValue(true))
        // Inject unknown byte ID 99 directly to verify fallback to AIR inside traversal cache
        chunk.blocks[chunk.getBlockIndex(10, 2, 10)] = 99.toByte()
        chunk.recalculateEmpty()

        val resolver = deterministicTileResolver()
        val builderA = ChunkGeometryBuilder()
        val first = builderA.buildChunkGeometry(world, chunk, resolver)
        val snapshotOpaqueVerts = first.opaqueVertices.copyOf(first.opaqueVertexFloatLength)
        val snapshotOpaqueInds = first.opaqueIndices.copyOf(first.opaqueIndexLength)
        val snapshotCutoutVerts = first.cutoutVertices.copyOf(first.cutoutVertexFloatLength)
        val snapshotCutoutInds = first.cutoutIndices.copyOf(first.cutoutIndexLength)

        // Second build using same builder instance (proves no stale cache & no array overwrite aliasing)
        val second = builderA.buildChunkGeometry(world, chunk, resolver)
        val third = ChunkGeometryBuilder().buildChunkGeometry(world, chunk, resolver)

        assertNotSame(first.opaqueVertices, second.opaqueVertices)
        assertNotSame(first.opaqueIndices, second.opaqueIndices)
        assertNotSame(first.cutoutVertices, second.cutoutVertices)
        assertNotSame(first.cutoutIndices, second.cutoutIndices)

        for (candidate in listOf(second, third)) {
            assertEquals(first.opaqueVertexFloatLength, candidate.opaqueVertexFloatLength)
            assertEquals(first.opaqueIndexLength, candidate.opaqueIndexLength)
            assertEquals(first.cutoutVertexFloatLength, candidate.cutoutVertexFloatLength)
            assertEquals(first.cutoutIndexLength, candidate.cutoutIndexLength)
            assertEquals(first.culledFacesCount, candidate.culledFacesCount)
            assertArrayEquals(
                snapshotOpaqueVerts.map { it.toRawBits() }.toIntArray(),
                candidate.opaqueVertices.copyOf(candidate.opaqueVertexFloatLength).map { it.toRawBits() }.toIntArray()
            )
            assertArrayEquals(snapshotOpaqueInds, candidate.opaqueIndices.copyOf(candidate.opaqueIndexLength))
            assertArrayEquals(
                snapshotCutoutVerts.map { it.toRawBits() }.toIntArray(),
                candidate.cutoutVertices.copyOf(candidate.cutoutVertexFloatLength).map { it.toRawBits() }.toIntArray()
            )
            assertArrayEquals(snapshotCutoutInds, candidate.cutoutIndices.copyOf(candidate.cutoutIndexLength))
        }
    }

    @Test
    fun `parallel meshing isolates backing buffers across sequential worker builds without aliasing`() {
        val world = World(chunksX = 12, chunksY = 1, chunksZ = 1)
        val chunks = (0 until 12).map { idx ->
            world.getChunk(idx, 0, 0)!!.apply {
                fill(BlockType.AIR)
                val type = when (idx % 3) {
                    0 -> BlockType.STONE
                    1 -> BlockType.GRASS
                    else -> BlockType.COBBLESTONE
                }
                setBlock(2, 2, 2, type)
                setBlock(4, 2, 4, BlockType.TORCH)
                recalculateEmpty()
                markDirty()
            }
        }

        val resolver = deterministicTileResolver()
        val baselineByPos = chunks.associate { c ->
            c.pos to ChunkGeometryBuilder().buildChunkGeometry(world, c, resolver)
        }

        val mesher = ParallelChunkMesher(workerThreadCount = 2, inFlightBudget = 24)
        try {
            val submitted = chunks.count { mesher.submitDirtyChunk(it, world, resolver, forceRebuild = true) }
            assertEquals(chunks.size, submitted)

            val collected = mutableListOf<ChunkMeshOutput>()
            val deadline = System.currentTimeMillis() + 5_000L
            while (collected.size < chunks.size && System.currentTimeMillis() < deadline) {
                val out = mesher.pollCompletedMesh()
                if (out != null) {
                    collected.add(out)
                } else {
                    Thread.sleep(5)
                }
            }
            assertEquals(chunks.size, collected.size)

            val seenOpaqueArrays = IdentityHashMap<FloatArray, Boolean>()
            for (out in collected) {
                assertTrue(
                    "Opaque vertex buffer must not be shared/aliased across ChunkMeshOutputs",
                    seenOpaqueArrays.put(out.opaqueVertices, true) == null
                )
                val ref = baselineByPos.getValue(out.chunk.pos)
                assertEquals(ref.opaqueVertexFloatLength, out.opaqueVertexFloatLength)
                assertEquals(ref.opaqueIndexLength, out.opaqueIndexLength)
                assertEquals(ref.cutoutVertexFloatLength, out.cutoutVertexFloatLength)
                assertEquals(ref.cutoutIndexLength, out.cutoutIndexLength)
                assertArrayEquals(
                    ref.opaqueVertices.copyOf(ref.opaqueVertexFloatLength).map { it.toRawBits() }.toIntArray(),
                    out.opaqueVertices.copyOf(out.opaqueVertexFloatLength).map { it.toRawBits() }.toIntArray()
                )
                assertArrayEquals(
                    ref.cutoutVertices.copyOf(ref.cutoutVertexFloatLength).map { it.toRawBits() }.toIntArray(),
                    out.cutoutVertices.copyOf(out.cutoutVertexFloatLength).map { it.toRawBits() }.toIntArray()
                )
            }
            assertFalse(collected.isEmpty())
        } finally {
            mesher.shutdown()
        }
    }
}

// --- Merged from Tdd032PanoramaCaptureTest.kt (5 tests) ---
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd032PanoramaCaptureTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class SoftwarePanoramaBackend : GraphicsBackend {
        var nextHandle = 100
        val activeFbos = LinkedHashSet<Int>()
        val activeRbos = LinkedHashSet<Int>()
        val activeTextures = LinkedHashSet<Int>()

        var drawFbo = 42
        var readFbo = 42
        var boundRbo = 99
        var vpX = 13
        var vpY = 27
        var vpW = 1920
        var vpH = 1080
        var activeTexUnit = GlConstants.GL_TEXTURE0 + 3
        val boundTex2d = HashMap<Int, Int>().apply {
            put(GlConstants.GL_TEXTURE0, 11)
            put(GlConstants.GL_TEXTURE0 + 3, 22)
        }
        var stateDepthTest = true
        var stateDepthFunc = GlConstants.GL_LEQUAL
        var stateDepthMask = false
        var stateBlending = false
        var stateCullFace = true
        var stateCullFaceMode = GlConstants.GL_BACK
        var stateFrontFace = 0x0900 // GL_CW non-default to test restoration
        var stateScissorTest = true
        var scissorX = 5
        var scissorY = 6
        var scissorW = 320
        var scissorH = 240
        var clearR = 0.1f
        var clearG = 0.2f
        var clearB = 0.3f
        var clearA = 0.4f
        var packAlign = 1

        var maxRenderTargetSize = 4096
        var failNextGlStateCapture = false

        // Track software RGBA pixels for current bound FBO
        private var framebufferPixels: ByteArray = ByteArray(0)
        private var fbWidth = 0
        private var fbHeight = 0

        override fun initialize() {}

        override fun clear(r: Float, g: Float, b: Float, a: Float) {
            clearR = r; clearG = g; clearB = b; clearA = a
            if (drawFbo != 0 && vpW > 0 && vpH > 0) {
                if (fbWidth != vpW || fbHeight != vpH) {
                    fbWidth = vpW
                    fbHeight = vpH
                    framebufferPixels = ByteArray(fbWidth * fbHeight * 4)
                }
                val rb = (r * 255f).toInt().coerceIn(0, 255).toByte()
                val gb = (g * 255f).toInt().coerceIn(0, 255).toByte()
                val bb = (b * 255f).toInt().coerceIn(0, 255).toByte()
                val ab = (a * 255f).toInt().coerceIn(0, 255).toByte()
                var i = 0
                while (i < framebufferPixels.size) {
                    framebufferPixels[i] = rb
                    framebufferPixels[i + 1] = gb
                    framebufferPixels[i + 2] = bb
                    framebufferPixels[i + 3] = ab
                    i += 4
                }
            }
        }

        fun paintWorldPoint(
            camera: Camera3D,
            worldX: Double,
            worldY: Double,
            worldZ: Double,
            r: Int,
            g: Int,
            b: Int,
            radiusPx: Int = 28
        ) {
            val relX = (worldX - camera.eyeX).toFloat()
            val relY = (worldY - camera.eyeY).toFloat()
            val relZ = (worldZ - camera.eyeZ).toFloat()
            val vp = FloatArray(16)
            camera.copyViewProjectionMatrix(vp)

            val clipX = vp[0] * relX + vp[4] * relY + vp[8] * relZ + vp[12]
            val clipY = vp[1] * relX + vp[5] * relY + vp[9] * relZ + vp[13]
            val clipZ = vp[2] * relX + vp[6] * relY + vp[10] * relZ + vp[14]
            val clipW = vp[3] * relX + vp[7] * relY + vp[11] * relZ + vp[15]
            if (clipW <= 0.001f) return

            val ndcX = clipX / clipW
            val ndcY = clipY / clipW
            val ndcZ = clipZ / clipW
            if (ndcX < -1.04f || ndcX > 1.04f || ndcY < -1.04f || ndcY > 1.04f || ndcZ < -1f || ndcZ > 1f) return

            // GL window coordinates: y=0 at bottom (ndcY = -1), y=fbHeight-1 at top (ndcY = +1)
            val centerPx = ((ndcX * 0.5f + 0.5f) * fbWidth).toInt().coerceIn(0, fbWidth - 1)
            val centerPy = ((ndcY * 0.5f + 0.5f) * fbHeight).toInt().coerceIn(0, fbHeight - 1)

            val minX = (centerPx - radiusPx).coerceAtLeast(0)
            val maxX = (centerPx + radiusPx).coerceAtMost(fbWidth - 1)
            val minY = (centerPy - radiusPx).coerceAtLeast(0)
            val maxY = (centerPy + radiusPx).coerceAtMost(fbHeight - 1)

            for (py in minY..maxY) {
                for (px in minX..maxX) {
                    val idx = (py * fbWidth + px) * 4
                    framebufferPixels[idx] = r.toByte()
                    framebufferPixels[idx + 1] = g.toByte()
                    framebufferPixels[idx + 2] = b.toByte()
                    framebufferPixels[idx + 3] = 0xFF.toByte()
                }
            }
        }

        override fun createVertexArray(): Int = ++nextHandle
        override fun bindVertexArray(handle: Int) {}
        override fun deleteVertexArray(handle: Int) {}
        override fun createBuffer(): Int = ++nextHandle
        override fun bindBuffer(target: Int, handle: Int) {}
        override fun allocateBuffer(target: Int, sizeBytes: Int, usage: Int) {}
        override fun uploadBuffer(target: Int, data: Buffer, usage: Int) {}
        override fun uploadBufferSubData(target: Int, offsetBytes: Int, data: Buffer) {}
        override fun deleteBuffer(handle: Int) {}
        override fun enableVertexAttribArray(index: Int) {}
        override fun vertexAttribPointer(index: Int, size: Int, type: Int, normalized: Boolean, stride: Int, offset: Int) {}
        override fun vertexAttribIPointer(index: Int, size: Int, type: Int, stride: Int, offset: Int) {}
        override fun vertexAttribDivisor(index: Int, divisor: Int) {}
        override fun drawArrays(mode: Int, first: Int, count: Int) {}
        override fun drawElements(mode: Int, count: Int, type: Int, offset: Int) {}
        override fun drawElementsInstanced(mode: Int, count: Int, type: Int, offset: Int, instanceCount: Int) {}
        override fun createProgram(vertexSource: String, fragmentSource: String): Int = ++nextHandle
        override fun deleteProgram(program: Int) {}
        override fun useProgram(program: Int) {}
        override fun getUniformLocation(program: Int, name: String): Int = 1
        override fun setUniform1i(location: Int, value: Int) {}
        override fun setUniform1f(location: Int, value: Float) {}
        override fun setUniform3f(location: Int, x: Float, y: Float, z: Float) {}
        override fun setUniform4f(location: Int, x: Float, y: Float, z: Float, w: Float) {}
        override fun setUniform4fv(location: Int, count: Int, values: FloatArray, offset: Int) {}
        override fun setUniformMatrix4(location: Int, matrix: FloatArray) {}

        override fun createTexture(): Int = (++nextHandle).also { activeTextures.add(it) }
        override fun deleteTexture(handle: Int) { activeTextures.remove(handle) }
        override fun activeTexture(textureUnit: Int) { activeTexUnit = textureUnit }
        override fun bindTexture(target: Int, handle: Int) { boundTex2d[activeTexUnit] = handle }
        override fun setTextureParameteri(target: Int, pname: Int, param: Int) {}
        override fun uploadTexture2D(target: Int, level: Int, internalFormat: Int, width: Int, height: Int, border: Int, format: Int, type: Int, pixels: Buffer?) {}
        override fun uploadTextureSubImage2D(target: Int, level: Int, xOffset: Int, yOffset: Int, width: Int, height: Int, format: Int, type: Int, pixels: Buffer) {}

        override fun setDepthTest(enabled: Boolean) { stateDepthTest = enabled }
        override fun setDepthFunc(func: Int) { stateDepthFunc = func }
        override fun setDepthMask(enabled: Boolean) { stateDepthMask = enabled }
        override fun setCullFace(enabled: Boolean) { stateCullFace = enabled }
        override fun setFrontFace(mode: Int) { stateFrontFace = mode }
        override fun setCullFaceMode(mode: Int) { stateCullFaceMode = mode }
        override fun setBlending(enabled: Boolean) { stateBlending = enabled }
        override fun setScissorTest(enabled: Boolean) { stateScissorTest = enabled }
        override fun setClearColor(r: Float, g: Float, b: Float, a: Float) {
            clearR = r; clearG = g; clearB = b; clearA = a
        }
        override fun setViewport(x: Int, y: Int, width: Int, height: Int) {
            vpX = x; vpY = y; vpW = width; vpH = height
        }

        override fun createFramebuffer(): Int = (++nextHandle).also { activeFbos.add(it) }
        override fun deleteFramebuffer(handle: Int) { activeFbos.remove(handle) }
        override fun bindFramebuffer(target: Int, handle: Int) {
            when (target) {
                GlConstants.GL_FRAMEBUFFER -> { drawFbo = handle; readFbo = handle }
                GlConstants.GL_DRAW_FRAMEBUFFER -> drawFbo = handle
                GlConstants.GL_READ_FRAMEBUFFER -> readFbo = handle
            }
        }
        override fun framebufferTexture2D(target: Int, attachment: Int, texTarget: Int, texture: Int, level: Int) {}
        override fun createRenderbuffer(): Int = (++nextHandle).also { activeRbos.add(it) }
        override fun deleteRenderbuffer(handle: Int) { activeRbos.remove(handle) }
        override fun bindRenderbuffer(target: Int, handle: Int) { boundRbo = handle }
        override fun renderbufferStorage(target: Int, internalFormat: Int, width: Int, height: Int) {}
        override fun framebufferRenderbuffer(target: Int, attachment: Int, renderbufferTarget: Int, renderbuffer: Int) {}
        override fun checkFramebufferStatus(target: Int): Int = GlConstants.GL_FRAMEBUFFER_COMPLETE
        override fun queryMaxRenderTargetSize(): Int = maxRenderTargetSize

        override fun readPixelsRgba(x: Int, y: Int, width: Int, height: Int, pixels: ByteBuffer) {
            packAlign = 4
            assertEquals(width, fbWidth)
            assertEquals(height, fbHeight)
            val dup = pixels.duplicate()
            dup.position(0)
            dup.put(framebufferPixels, 0, width * height * 4)
        }

        override fun captureGlState(): GlStateSnapshot {
            if (failNextGlStateCapture) {
                failNextGlStateCapture = false
                throw IllegalStateException("Induced GL state snapshot failure")
            }
            return GlStateSnapshot(
                drawFramebuffer = drawFbo,
                readFramebuffer = readFbo,
                renderbuffer = boundRbo,
                viewportX = vpX,
                viewportY = vpY,
                viewportWidth = vpW,
                viewportHeight = vpH,
                activeTextureUnit = activeTexUnit,
                boundTexture2dOnActiveUnit = boundTex2d[activeTexUnit] ?: 0,
                boundTexture2dOnUnit0 = boundTex2d[GlConstants.GL_TEXTURE0] ?: 0,
                depthTestEnabled = stateDepthTest,
                depthFunc = stateDepthFunc,
                depthWriteMask = stateDepthMask,
                blendEnabled = stateBlending,
                blendSrcRgb = GlConstants.GL_SRC_ALPHA,
                blendDstRgb = GlConstants.GL_ONE_MINUS_SRC_ALPHA,
                blendSrcAlpha = GlConstants.GL_SRC_ALPHA,
                blendDstAlpha = GlConstants.GL_ONE_MINUS_SRC_ALPHA,
                cullFaceEnabled = stateCullFace,
                cullFaceMode = stateCullFaceMode,
                frontFace = stateFrontFace,
                scissorTestEnabled = stateScissorTest,
                scissorX = scissorX,
                scissorY = scissorY,
                scissorWidth = scissorW,
                scissorHeight = scissorH,
                clearColorR = clearR,
                clearColorG = clearG,
                clearColorB = clearB,
                clearColorA = clearA,
                packAlignment = packAlign
            )
        }

        override fun restoreGlState(snapshot: GlStateSnapshot) {
            drawFbo = snapshot.drawFramebuffer
            readFbo = snapshot.readFramebuffer
            boundRbo = snapshot.renderbuffer
            vpX = snapshot.viewportX
            vpY = snapshot.viewportY
            vpW = snapshot.viewportWidth
            vpH = snapshot.viewportHeight
            boundTex2d[GlConstants.GL_TEXTURE0] = snapshot.boundTexture2dOnUnit0
            activeTexUnit = snapshot.activeTextureUnit
            boundTex2d[activeTexUnit] = snapshot.boundTexture2dOnActiveUnit
            stateDepthTest = snapshot.depthTestEnabled
            stateDepthFunc = snapshot.depthFunc
            stateDepthMask = snapshot.depthWriteMask
            stateBlending = snapshot.blendEnabled
            stateCullFace = snapshot.cullFaceEnabled
            stateCullFaceMode = snapshot.cullFaceMode
            stateFrontFace = snapshot.frontFace
            stateScissorTest = snapshot.scissorTestEnabled
            scissorX = snapshot.scissorX
            scissorY = snapshot.scissorY
            scissorW = snapshot.scissorWidth
            scissorH = snapshot.scissorHeight
            clearR = snapshot.clearColorR
            clearG = snapshot.clearColorG
            clearB = snapshot.clearColorB
            clearA = snapshot.clearColorA
            packAlign = snapshot.packAlignment
        }
    }

    private fun driveUntilComplete(
        capture: PanoramaCapture,
        camera: Camera3D,
        latch: CountDownLatch
    ) {
        val deadline = System.currentTimeMillis() + 30_000L
        while (capture.isCaptureInProgress && System.currentTimeMillis() < deadline) {
            val outcome = capture.stepGlCapture(camera)
            if (outcome is PanoramaStepOutcome.Failed) break
            if (outcome is PanoramaStepOutcome.Packaging) {
                Thread.sleep(5)
            }
        }
        assertTrue("Panorama ZIP completion callback timed out", latch.await(30, TimeUnit.SECONDS))
    }

    @Test
    fun `six-face orientation markers prove Y+ Y- correctness, adjacency, and upright PNG orientation`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val backend = SoftwarePanoramaBackend()
        val outDir = tempFolder.newFolder("panoramas_orientation")

        val camera = Camera3D(fovDegrees = 72f, nearPlane = 0.1f, farPlane = 250f).apply {
            updateProjection(16f / 9f)
            setFirstPersonView(12.5, 64.0, -33.25, playerPitch = 14f, playerYaw = -55f)
        }
        val initialGl = backend.captureGlState()
        val initialCam = camera.captureSnapshot()

        val capture = PanoramaCapture(
            context = context,
            backend = backend,
            ioDispatcher = Dispatchers.IO,
            outputDirProvider = { outDir },
            rendererInfoProvider = { mapOf("renderer" to "TestGPU") }
        )

        val latch = CountDownLatch(1)
        var capturedResult: Result<PanoramaCaptureResult>? = null

        val queued = capture.requestCapture(
            resolution = PanoramaCapture.RES_1080,
            camera = camera,
            rendererScene = {
                // Center axis markers around camera origin
                val ox = camera.eyeX
                val oy = camera.eyeY
                val oz = camera.eyeZ
                // 6 Cardinal direction markers
                backend.paintWorldPoint(camera, ox + 5.0, oy, oz, 255, 0, 0)       // X+ RED
                backend.paintWorldPoint(camera, ox - 5.0, oy, oz, 0, 255, 0)       // X- GREEN
                backend.paintWorldPoint(camera, ox, oy + 5.0, oz, 255, 255, 0)     // Y+ YELLOW
                backend.paintWorldPoint(camera, ox, oy - 5.0, oz, 0, 0, 255)       // Y- BLUE
                backend.paintWorldPoint(camera, ox, oy, oz + 5.0, 255, 0, 255)     // Z+ MAGENTA
                backend.paintWorldPoint(camera, ox, oy, oz - 5.0, 0, 255, 255)     // Z- CYAN

                // Asymmetric top-left marker in Z- face (west = -X, up = +Y, front = -Z)
                backend.paintWorldPoint(camera, ox - 2.0, oy + 2.5, oz - 5.0, 255, 128, 0) // ORANGE

                // Shared corner seam marker in (+X, +Y, -Z) octant (visible in top-right of Z-, top-left of X+, bottom-right of Y+)
                backend.paintWorldPoint(camera, ox + 4.2, oy + 4.2, oz - 4.2, 255, 255, 255, radiusPx = 45) // WHITE

                // Shared corner seam marker in (-X, -Y, -Z) octant (visible in bottom-left of Z-, bottom-right of X-, top-left of Y-)
                backend.paintWorldPoint(camera, ox - 4.2, oy - 4.2, oz - 4.2, 200, 200, 200, radiusPx = 45) // SILVER
            },
            onComplete = { res ->
                capturedResult = res
                latch.countDown()
            }
        )
        assertTrue(queued)
        driveUntilComplete(capture, camera, latch)

        val result = capturedResult!!.getOrThrow()
        assertEquals(6, result.faceFileNames.size)
        assertTrue(result.faceFileNames.contains("panorama_y_pos.png"))
        assertTrue(result.zipFile.exists())

        // Verify GL state and camera state were completely restored
        assertEquals(initialGl, backend.captureGlState())
        assertTrue(backend.activeFbos.isEmpty())
        assertTrue(backend.activeRbos.isEmpty())
        assertEquals(initialCam.fovDegrees, camera.fovDegrees, 0.001f)
        assertEquals(initialCam.eyeX, camera.eyeX, 0.0001)
        assertEquals(initialCam.eyeY, camera.eyeY, 0.0001)
        assertEquals(initialCam.eyeZ, camera.eyeZ, 0.0001)
        assertTrue(initialCam.viewProjectionMatrix.contentEquals(camera.viewProjectionMatrix))

        // Inspect ZIP contents & decoded PNG images
        val entries = LinkedHashMap<String, ByteArray>()
        ZipFile(result.zipFile).use { zip ->
            val e = zip.entries()
            while (e.hasMoreElements()) {
                val entry = e.nextElement()
                zip.getInputStream(entry).use { input ->
                    entries[entry.name] = input.readBytes()
                }
            }
        }
        assertEquals(7, entries.size)
        assertTrue(entries.containsKey(PanoramaCapture.METADATA_FILE_NAME))

        val metadata = JSONObject(entries[PanoramaCapture.METADATA_FILE_NAME]!!.toString(Charsets.UTF_8))
        assertEquals(1080, metadata.getInt("resolution"))
        assertEquals(90.0, metadata.getDouble("fovDegrees"), 0.001)
        assertEquals(1.0, metadata.getDouble("aspectRatio"), 0.001)
        assertEquals(12.5, metadata.getJSONObject("captureOrigin").getDouble("x"), 0.001)
        assertEquals(64.0, metadata.getJSONObject("captureOrigin").getDouble("y"), 0.001)
        assertEquals(-33.25, metadata.getJSONObject("captureOrigin").getDouble("z"), 0.001)

        fun decodeFace(name: String): android.graphics.Bitmap {
            val bytes = entries[name] ?: error("Missing $name in ZIP")
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)!!
        }

        val expectedCenters = mapOf(
            "panorama_x_pos.png" to Color.rgb(255, 0, 0),
            "panorama_x_neg.png" to Color.rgb(0, 255, 0),
            "panorama_y_pos.png" to Color.rgb(255, 255, 0),
            "panorama_y_neg.png" to Color.rgb(0, 0, 255),
            "panorama_z_pos.png" to Color.rgb(255, 0, 255),
            "panorama_z_neg.png" to Color.rgb(0, 255, 255)
        )

        for ((fileName, expectedColor) in expectedCenters) {
            val bmp = decodeFace(fileName)
            assertEquals("Width mismatch on $fileName", 1080, bmp.width)
            assertEquals("Height mismatch on $fileName", 1080, bmp.height)
            assertEquals("Center marker color mismatch on $fileName", expectedColor, bmp.getPixel(540, 540))
            if (fileName == "panorama_z_neg.png") {
                // Verify orange asymmetric marker (-X, +Y, -Z) lands in top-left quadrant (py < 540, px < 540)
                val expectedX = ((-2.0 / 5.0) * 0.5 + 0.5) * 1080.0
                val expectedY = 1080.0 - ((2.5 / 5.0) * 0.5 + 0.5) * 1080.0
                assertTrue(expectedX < 540.0 && expectedY < 540.0)
                assertEquals(
                    "Asymmetric marker must land in TOP-LEFT of PNG (no vertical/mirror flip)",
                    Color.rgb(255, 128, 0),
                    bmp.getPixel(expectedX.toInt(), expectedY.toInt())
                )
                assertTrue(hasColorInQuadrant(bmp, Color.WHITE, topHalf = true, leftHalf = false))
                assertTrue(hasColorInQuadrant(bmp, Color.rgb(200, 200, 200), topHalf = false, leftHalf = true))
            }
            if (fileName == "panorama_x_pos.png") {
                assertTrue(hasColorInQuadrant(bmp, Color.WHITE, topHalf = true, leftHalf = true))
            }
            if (fileName == "panorama_x_neg.png") {
                assertTrue(hasColorInQuadrant(bmp, Color.rgb(200, 200, 200), topHalf = false, leftHalf = false))
            }
            if (fileName == "panorama_y_pos.png") {
                assertTrue(hasColorInQuadrant(bmp, Color.WHITE, topHalf = false, leftHalf = false))
            }
            if (fileName == "panorama_y_neg.png") {
                assertTrue(hasColorInQuadrant(bmp, Color.rgb(200, 200, 200), topHalf = true, leftHalf = true))
            }
            bmp.recycle()
        }
    }

    private fun hasColorInQuadrant(
        bmp: android.graphics.Bitmap,
        targetColor: Int,
        topHalf: Boolean,
        leftHalf: Boolean
    ): Boolean {
        val xStart = if (leftHalf) 0 else bmp.width / 2
        val xEnd = if (leftHalf) bmp.width / 2 else bmp.width
        val yStart = if (topHalf) 0 else bmp.height / 2
        val yEnd = if (topHalf) bmp.height / 2 else bmp.height
        val targetR = Color.red(targetColor)
        val targetG = Color.green(targetColor)
        val targetB = Color.blue(targetColor)
        var y = yStart
        while (y < yEnd) {
            var x = xStart
            while (x < xEnd) {
                val p = bmp.getPixel(x, y)
                if (abs(Color.red(p) - targetR) <= 2 &&
                    abs(Color.green(p) - targetG) <= 2 &&
                    abs(Color.blue(p) - targetB) <= 2
                ) {
                    return true
                }
                x += 8
            }
            y += 8
        }
        return false
    }

    @Test
    fun `2048 resolution produces valid 2048x2048 faces and Share ZIP intent uses FileProvider`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val backend = SoftwarePanoramaBackend()
        val panoramasDir = File(context.filesDir, "panoramas").apply { mkdirs() }
        val camera = Camera3D()
        val capture = PanoramaCapture(
            context = context,
            backend = backend,
            ioDispatcher = Dispatchers.IO,
            outputDirProvider = { panoramasDir }
        )

        val latch = CountDownLatch(1)
        var captured: PanoramaCaptureResult? = null
        capture.requestCapture(
            resolution = PanoramaCapture.RES_2048,
            camera = camera,
            rendererScene = { },
            onComplete = { res ->
                captured = res.getOrNull()
                latch.countDown()
            }
        )
        driveUntilComplete(capture, camera, latch)

        val res = captured!!
        assertEquals(2048, res.resolution)
        ZipFile(res.zipFile).use { zip ->
            val yPlus = zip.getEntry("panorama_y_pos.png")
            assertNotNull(yPlus)
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            zip.getInputStream(yPlus).use { BitmapFactory.decodeStream(it, null, opts) }
            assertEquals(2048, opts.outWidth)
            assertEquals(2048, opts.outHeight)
        }

        var launchedIntent: Intent? = null
        val shareRes = SystemSettingsActions.sharePanoramaZip(context, res.zipFile) { intent ->
            launchedIntent = intent
            true
        }
        assertTrue(shareRes.success)
        assertNotNull(launchedIntent)
    }

    @Test
    fun `induced mid-capture failure restores all GL and camera states and frees temporary resources`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val backend = SoftwarePanoramaBackend()
        val outDir = tempFolder.newFolder("panoramas_fail")
        val camera = Camera3D(fovDegrees = 82f).apply {
            updateProjection(4f / 3f)
            setFirstPersonView(-10.0, 20.0, 30.0, 12f, 95f)
        }
        val initialGl = backend.captureGlState()
        val initialCam = camera.captureSnapshot()

        val capture = PanoramaCapture(
            context = context,
            backend = backend,
            ioDispatcher = Dispatchers.IO,
            outputDirProvider = { outDir }
        )
        val latch = CountDownLatch(1)
        var failureResult: Result<PanoramaCaptureResult>? = null

        capture.requestCapture(
            resolution = PanoramaCapture.RES_1080,
            camera = camera,
            rendererScene = { face ->
                if (face == PanoramaFace.Y_POS) {
                    throw RuntimeException("Induced GPU render failure on Y+")
                }
            },
            onComplete = { res ->
                failureResult = res
                latch.countDown()
            }
        )

        val deadline = System.currentTimeMillis() + 10_000L
        while (capture.isCaptureInProgress && System.currentTimeMillis() < deadline) {
            capture.stepGlCapture(camera)
        }
        assertTrue(latch.await(10, TimeUnit.SECONDS))
        assertTrue(failureResult!!.isFailure)
        assertFalse(capture.isCaptureInProgress)

        assertEquals(initialGl, backend.captureGlState())
        assertEquals(initialCam.fovDegrees, camera.fovDegrees, 0.001f)
        assertEquals(initialCam.eyeX, camera.eyeX, 0.0001)
        assertEquals(initialCam.yaw, camera.yaw, 0.001f)
        assertTrue("FBOs must be freed after failure", backend.activeFbos.isEmpty())
        assertTrue("RBOs must be freed after failure", backend.activeRbos.isEmpty())
    }

    @Test
    fun `GL state snapshot failure releases capture slot and completes with failure`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val backend = SoftwarePanoramaBackend()
        val outDir = tempFolder.newFolder("panoramas_snapshot_fail")
        val camera = Camera3D(fovDegrees = 82f).apply {
            updateProjection(4f / 3f)
            setFirstPersonView(-10.0, 20.0, 30.0, 12f, 95f)
        }
        val initialCam = camera.captureSnapshot()
        val capture = PanoramaCapture(
            context = context,
            backend = backend,
            ioDispatcher = Dispatchers.IO,
            outputDirProvider = { outDir }
        )
        val latch = CountDownLatch(1)
        var failureResult: Result<PanoramaCaptureResult>? = null

        capture.requestCapture(
            resolution = PanoramaCapture.RES_1080,
            camera = camera,
            rendererScene = {},
            onComplete = { result ->
                failureResult = result
                latch.countDown()
            }
        )
        backend.failNextGlStateCapture = true

        val outcome = capture.stepGlCapture(camera)
        assertTrue(outcome is PanoramaStepOutcome.Failed)
        assertTrue(latch.await(10, TimeUnit.SECONDS))
        assertTrue(failureResult!!.isFailure)
        assertFalse(capture.isCaptureInProgress)
        assertEquals(initialCam.eyeX, camera.eyeX, 0.0001)
        assertEquals(initialCam.eyeY, camera.eyeY, 0.0001)
        assertEquals(initialCam.eyeZ, camera.eyeZ, 0.0001)
        assertTrue("No FBO should remain after snapshot failure", backend.activeFbos.isEmpty())
    }

    @Test
    fun `startup does not trigger capture and cancellation releases active resources`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        AndroidRegistryBootstrap.initialize(context)
        val engine = TessellateEngine(context)
        try {
            assertFalse("Panorama capture must never run at startup", engine.panoramaCapture.isCaptureInProgress)
            assertFalse(engine.executeCommand("/panorama 999").success)

            val res1080 = engine.executeCommand("/panorama 1080")
            assertTrue(res1080.success)
            assertTrue(engine.panoramaCapture.isCaptureInProgress)

            engine.panoramaCapture.cancelCapture(isGlThread = true)
            assertFalse(engine.panoramaCapture.isCaptureInProgress)
        } finally {
            engine.onDestroy()
        }
    }
}

// --- Merged from Tdd032VaoLifecycleTest.kt (2 tests) ---
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd032VaoLifecycleTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AndroidRegistryBootstrap.initialize(context)
    }

    private class RecordingGraphicsBackend : GraphicsBackend {
        var nextHandle = 100
        var failNextVaoCount = 0
        var failNextBufferCount = 0
        var failNextProgramCount = 0

        val activeVaos = LinkedHashSet<Int>()
        val activeBuffers = LinkedHashSet<Int>()
        val activePrograms = LinkedHashSet<Int>()
        val activeTextures = LinkedHashSet<Int>()

        val boundVaoSequence = mutableListOf<Int>()
        val deletedVaos = mutableListOf<Int>()
        val deletedBuffers = mutableListOf<Int>()
        val deletedPrograms = mutableListOf<Int>()
        val drawCalls = mutableListOf<String>()

        override fun initialize() {}
        override fun clear(r: Float, g: Float, b: Float, a: Float) {}

        override fun createVertexArray(): Int {
            if (failNextVaoCount > 0) {
                failNextVaoCount--
                return 0
            }
            val id = nextHandle++
            activeVaos.add(id)
            return id
        }

        override fun bindVertexArray(handle: Int) {
            boundVaoSequence.add(handle)
        }

        override fun deleteVertexArray(handle: Int) {
            deletedVaos.add(handle)
            activeVaos.remove(handle)
        }

        override fun createBuffer(): Int {
            if (failNextBufferCount > 0) {
                failNextBufferCount--
                return 0
            }
            val id = nextHandle++
            activeBuffers.add(id)
            return id
        }

        override fun bindBuffer(target: Int, handle: Int) {}
        override fun allocateBuffer(target: Int, sizeBytes: Int, usage: Int) {}
        override fun uploadBuffer(target: Int, data: Buffer, usage: Int) {}
        override fun uploadBufferSubData(target: Int, offsetBytes: Int, data: Buffer) {}

        override fun deleteBuffer(handle: Int) {
            deletedBuffers.add(handle)
            activeBuffers.remove(handle)
        }

        override fun enableVertexAttribArray(index: Int) {}
        override fun vertexAttribPointer(index: Int, size: Int, type: Int, normalized: Boolean, stride: Int, offset: Int) {}
        override fun vertexAttribIPointer(index: Int, size: Int, type: Int, stride: Int, offset: Int) {}
        override fun vertexAttribDivisor(index: Int, divisor: Int) {}

        override fun drawArrays(mode: Int, first: Int, count: Int) {
            drawCalls.add("arrays:$count")
        }

        override fun drawElements(mode: Int, count: Int, type: Int, offset: Int) {
            drawCalls.add("elements:$count")
        }

        override fun drawElementsInstanced(mode: Int, count: Int, type: Int, offset: Int, instanceCount: Int) {
            drawCalls.add("instanced:$count:$instanceCount")
        }

        override fun createProgram(vertexSource: String, fragmentSource: String): Int {
            if (failNextProgramCount > 0) {
                failNextProgramCount--
                return 0
            }
            val id = nextHandle++
            activePrograms.add(id)
            return id
        }

        override fun deleteProgram(program: Int) {
            deletedPrograms.add(program)
            activePrograms.remove(program)
        }

        override fun useProgram(program: Int) {}
        override fun getUniformLocation(program: Int, name: String): Int = 1
        override fun setUniform1i(location: Int, value: Int) {}
        override fun setUniform1f(location: Int, value: Float) {}
        override fun setUniform3f(location: Int, x: Float, y: Float, z: Float) {}
        override fun setUniform4f(location: Int, x: Float, y: Float, z: Float, w: Float) {}
        override fun setUniform4fv(location: Int, count: Int, values: FloatArray, offset: Int) {}
        override fun setUniformMatrix4(location: Int, matrix: FloatArray) {}

        override fun createTexture(): Int {
            val id = nextHandle++
            activeTextures.add(id)
            return id
        }

        override fun deleteTexture(handle: Int) {
            activeTextures.remove(handle)
        }

        override fun activeTexture(textureUnit: Int) {}
        override fun bindTexture(target: Int, handle: Int) {}
        override fun setTextureParameteri(target: Int, pname: Int, param: Int) {}
        override fun uploadTexture2D(target: Int, level: Int, internalFormat: Int, width: Int, height: Int, border: Int, format: Int, type: Int, pixels: Buffer?) {}
        override fun uploadTextureSubImage2D(target: Int, level: Int, xOffset: Int, yOffset: Int, width: Int, height: Int, format: Int, type: Int, pixels: Buffer) {}
        override fun setDepthTest(enabled: Boolean) {}
        override fun setDepthFunc(func: Int) {}
        override fun setCullFace(enabled: Boolean) {}
        override fun setFrontFace(mode: Int) {}
        override fun setCullFaceMode(mode: Int) {}
        override fun setBlending(enabled: Boolean) {}

        fun simulateContextLoss() {
            activeVaos.clear()
            activeBuffers.clear()
            activePrograms.clear()
            activeTextures.clear()
        }
    }

    @Test
    fun `chunk mesh VAO lifecycle binds on upload and render, cleans up on failure, and invalidates on context loss`() {
        val backend = RecordingGraphicsBackend()
        val world = World(chunksX = 1, chunksY = 1, chunksZ = 1)
        world.setBlock(3, 10, 3, BlockType.STONE)
        world.setBlock(5, 10, 5, BlockType.LEAVES)
        val chunk = world.getChunk(0, 0, 0)!!
        val pipeline = TexturePipeline(context)
        val pool = NativeBufferPool()

        val mesh = ChunkMesh(chunk, backend)
        mesh.generateMeshData(world, pipeline)
        assertTrue(mesh.hasPendingGpuUpload)

        // Simulate VAO allocation failure for opaque pass -> must leave opaque unready, retain pending upload, and not leak buffers
        backend.failNextVaoCount = 1
        mesh.uploadCpuMeshToGpu(pool, 1L)
        assertFalse("Opaque pass must remain unready when VAO creation fails", mesh.isOpaqueReady)
        assertEquals(0, mesh.opaqueVaoId)
        assertTrue("Pending GPU upload must stay queued when VAO allocation fails", mesh.hasPendingGpuUpload)
        assertTrue("Allocated VBO/EBO handles must be freed on VAO failure", backend.activeBuffers.isEmpty() || mesh.isCutoutReady)

        // Retry upload with healthy backend -> creates VAOs and binds/draws cleanly
        mesh.uploadCpuMeshToGpu(pool, 2L)
        assertTrue(mesh.isOpaqueReady)
        assertTrue(mesh.isCutoutReady)
        assertFalse(mesh.hasPendingGpuUpload)
        val firstOpaqueVao = mesh.opaqueVaoId
        assertNotEquals(0, firstOpaqueVao)

        backend.boundVaoSequence.clear()
        backend.drawCalls.clear()
        mesh.renderOpaque()
        assertEquals(listOf(firstOpaqueVao, 0), backend.boundVaoSequence)
        assertEquals(1, backend.drawCalls.size)

        // Context loss invalidation must zero stale handles WITHOUT deleting in new GL context
        val deletedVaosBeforeLoss = backend.deletedVaos.size
        val deletedBufsBeforeLoss = backend.deletedBuffers.size
        backend.simulateContextLoss()
        mesh.invalidateGlResources()
        assertEquals("invalidateGlResources must NOT call deleteVertexArray", deletedVaosBeforeLoss, backend.deletedVaos.size)
        assertEquals("invalidateGlResources must NOT call deleteBuffer", deletedBufsBeforeLoss, backend.deletedBuffers.size)
        assertFalse(mesh.isOpaqueReady)
        assertEquals(0, mesh.opaqueVaoId)
        assertTrue("Non-empty chunk must be marked dirty after context-loss invalidation when CPU buffers were trimmed", chunk.needsMeshRebuild)

        // Recreate after context loss and draw again
        mesh.generateMeshData(world, pipeline)
        mesh.uploadCpuMeshToGpu(pool, 3L)
        assertTrue(mesh.isOpaqueReady)
        assertNotEquals(firstOpaqueVao, mesh.opaqueVaoId)

        // Repeated create/destroy cycles do not leak VAOs or buffers
        mesh.release()
        assertFalse(mesh.isOpaqueReady)
        assertFalse(mesh.isCutoutReady)
        assertTrue("All VAOs must be released", backend.activeVaos.isEmpty())
        assertTrue("All buffers must be released", backend.activeBuffers.isEmpty())
        pool.release()
    }

    @Test
    fun `voxel mesh, ui batch renderer, and world highlight VAO guard failures and context recreation`() {
        val backend = RecordingGraphicsBackend()

        // VoxelMesh: failure leaves unready without leaks
        backend.failNextVaoCount = 1
        val voxelMesh = VoxelMesh(backend)
        assertFalse(voxelMesh.isReady)
        assertEquals(0, voxelMesh.baseVaoHandle)
        assertTrue(backend.activeVaos.isEmpty())
        assertTrue(backend.activeBuffers.isEmpty())

        // Re-init succeeds and draws
        voxelMesh.initGl()
        assertTrue(voxelMesh.isReady)
        val vHandle = voxelMesh.baseVaoHandle
        assertTrue(vHandle != 0)
        val delBefore = backend.deletedVaos.size
        backend.simulateContextLoss()
        voxelMesh.invalidateGlResources()
        assertEquals(delBefore, backend.deletedVaos.size)
        assertFalse(voxelMesh.isReady)
        assertEquals(0, voxelMesh.baseVaoHandle)
        voxelMesh.initGl()
        assertTrue(voxelMesh.isReady)
        voxelMesh.release()
        assertTrue(backend.activeVaos.isEmpty())
        assertTrue(backend.activeBuffers.isEmpty())

        // UiBatchRenderer: failure on VAO or shader cleans up everything
        backend.failNextVaoCount = 1
        val batcher = UiBatchRenderer(backend)
        batcher.initGl()
        assertFalse(batcher.isGlInitialized)
        assertEquals(0, batcher.activeVaoId)
        assertTrue(backend.activeVaos.isEmpty())
        assertTrue(backend.activeBuffers.isEmpty())

        batcher.initGl()
        assertTrue(batcher.isGlInitialized)
        val bVao = batcher.activeVaoId
        assertTrue(bVao != 0)
        val delProgramsBefore = backend.deletedPrograms.size
        val delVaosBeforeBatch = backend.deletedVaos.size
        backend.simulateContextLoss()
        batcher.invalidateGlResources()
        assertEquals(delProgramsBefore, backend.deletedPrograms.size)
        assertEquals(delVaosBeforeBatch, backend.deletedVaos.size)
        assertFalse(batcher.isGlInitialized)
        batcher.initGl()
        assertTrue(batcher.isGlInitialized)
        batcher.release()
        assertTrue(backend.activeVaos.isEmpty())
        assertTrue(backend.activeBuffers.isEmpty())
        assertTrue(backend.activePrograms.isEmpty())

        // WorldRenderer highlight VAO: routes through backend and handles context loss + repeat init/release
        val world = World(chunksX = 1, chunksY = 1, chunksZ = 1)
        val worldRenderer = WorldRenderer(world, backend)
        worldRenderer.initGl()
        assertTrue(worldRenderer.isHighlightReady)
        assertTrue(backend.activeVaos.isNotEmpty())
        val delsBeforeWR = backend.deletedVaos.size
        backend.simulateContextLoss()
        worldRenderer.invalidateGlResources()
        assertEquals(delsBeforeWR, backend.deletedVaos.size)
        assertFalse(worldRenderer.isHighlightReady)
        worldRenderer.initGl()
        assertTrue(worldRenderer.isHighlightReady)
        worldRenderer.release()
        assertFalse(worldRenderer.isHighlightReady)
        assertTrue(backend.activeVaos.isEmpty())
        assertTrue(backend.activeBuffers.isEmpty())
        assertTrue(backend.activePrograms.isEmpty())

        // EntityRenderer repeated create/destroy cycles
        val entityRenderer = EntityRenderer(backend)
        repeat(3) {
            entityRenderer.initGl()
            backend.simulateContextLoss()
            entityRenderer.invalidateGlResources()
            entityRenderer.initGl()
            entityRenderer.release()
        }
        assertTrue(backend.activeVaos.isEmpty())
        assertTrue(backend.activeBuffers.isEmpty())
        assertTrue(backend.activePrograms.isEmpty())
    }

    @Test
    fun `TessellateSurfaceView provides ES2_BIT emulator EGL fallbacks and prioritizes ES3_ES2 configs`() {
        val specs = TessellateSurfaceView.buildCandidateConfigSpecs()
        assertTrue("Expected multi-tier EGL candidate specs", specs.size >= 4)

        fun renderableTypeOf(spec: IntArray): Int? {
            var i = 0
            while (i + 1 < spec.size) {
                if (spec[i] == javax.microedition.khronos.egl.EGL10.EGL_RENDERABLE_TYPE) {
                    return spec[i + 1]
                }
                i += 2
            }
            return null
        }

        // Spec 0 tries ES3_BIT_KHR; Spec 1 falls back explicitly to ES2_BIT (not ES1 default!)
        assertEquals(TessellateSurfaceView.EGL_OPENGL_ES3_BIT_KHR, renderableTypeOf(specs[0]))
        assertEquals(TessellateSurfaceView.EGL_OPENGL_ES2_BIT, renderableTypeOf(specs[1]))

        val es3Score = TessellateSurfaceView.scoreEglConfig(
            surfaceType = TessellateSurfaceView.EGL_WINDOW_BIT,
            renderableType = TessellateSurfaceView.EGL_OPENGL_ES3_BIT_KHR or TessellateSurfaceView.EGL_OPENGL_ES2_BIT,
            depthSize = 24,
            redSize = 8,
            alphaSize = 8,
            caveat = javax.microedition.khronos.egl.EGL10.EGL_NONE
        )
        val es2EmulatorScore = TessellateSurfaceView.scoreEglConfig(
            surfaceType = TessellateSurfaceView.EGL_WINDOW_BIT,
            renderableType = TessellateSurfaceView.EGL_OPENGL_ES2_BIT,
            depthSize = 16,
            redSize = 8,
            alphaSize = 8,
            caveat = javax.microedition.khronos.egl.EGL10.EGL_NONE
        )
        val es1OnlyScore = TessellateSurfaceView.scoreEglConfig(
            surfaceType = TessellateSurfaceView.EGL_WINDOW_BIT,
            renderableType = 0x0001,
            depthSize = 16,
            redSize = 8,
            alphaSize = 8,
            caveat = javax.microedition.khronos.egl.EGL10.EGL_NONE
        )
        assertTrue(es3Score > es2EmulatorScore)
        assertTrue(es2EmulatorScore > es1OnlyScore)
    }
}
