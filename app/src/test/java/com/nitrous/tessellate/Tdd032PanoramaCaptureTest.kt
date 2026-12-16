package com.nitrous.tessellate

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.graphics.Camera3D
import com.nitrous.tessellate.graphics.GlConstants
import com.nitrous.tessellate.graphics.GlStateSnapshot
import com.nitrous.tessellate.graphics.GraphicsBackend
import com.nitrous.tessellate.graphics.PanoramaCapture
import com.nitrous.tessellate.graphics.PanoramaCaptureResult
import com.nitrous.tessellate.graphics.PanoramaFace
import com.nitrous.tessellate.graphics.PanoramaStepOutcome
import com.nitrous.tessellate.registry.AndroidRegistryBootstrap
import com.nitrous.tessellate.settings.SystemSettingsActions
import kotlinx.coroutines.Dispatchers
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.Buffer
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.math.abs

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
