package com.nitrous.tessellate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.graphics.GraphicsBackend
import com.nitrous.tessellate.texture.AstcAssetParser
import com.nitrous.tessellate.texture.AstcParseResult
import com.nitrous.tessellate.texture.TextureConstants
import com.nitrous.tessellate.texture.TexturePipeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.Buffer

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
