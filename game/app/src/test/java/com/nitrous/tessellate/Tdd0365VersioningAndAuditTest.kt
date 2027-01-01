package com.nitrous.tessellate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.graphics.GlConstants
import com.nitrous.tessellate.graphics.GraphicsBackend
import com.nitrous.tessellate.math.Matrix4
import com.nitrous.tessellate.settings.GameSettings
import com.nitrous.tessellate.settings.SettingsManager
import com.nitrous.tessellate.ui.TexturedUiRenderer
import com.nitrous.tessellate.watchdog.SafeModeConfig
import com.nitrous.tessellate.world.BlockType
import com.nitrous.tessellate.world.DistantLodRenderer
import com.nitrous.tessellate.world.DistantViewDistances
import com.nitrous.tessellate.world.LodRegenerationQueue
import com.nitrous.tessellate.world.SkyFogState
import com.nitrous.tessellate.world.SkyboxAndFogRenderer
import com.nitrous.tessellate.world.World
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.Buffer
import java.util.Properties

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd0365VersioningAndAuditTest {

    private fun fnv1a32(input: String): Long {
        var hash = 0x811c9dc5L
        for (b in input.toByteArray(Charsets.UTF_8)) {
            hash = hash xor (b.toLong() and 0xFFL)
            hash = (hash * 0x01000193L) and 0xFFFFFFFFL
        }
        return hash
    }

    @Test
    fun versioning_gradleReadsVersionPropertiesAndMatchesLockedFormula() {
        val propsFile = generateSequence(File(System.getProperty("user.dir") ?: ".")) { it.parentFile }
            .map { File(it, "version.properties") }
            .firstOrNull { it.isFile }
            ?: error("Could not locate root version.properties from ${System.getProperty("user.dir")}")

        val props = Properties().apply { propsFile.inputStream().use { load(it) } }
        val major = props.getProperty("major").trim().toLong()
        val minor = props.getProperty("minor").trim().toLong()
        val patch = props.getProperty("patch").trim().toLong()
        val suffix = props.getProperty("suffix").trim()

        val expectedName = if (suffix.isEmpty()) "$major.$minor.$patch" else "$major.$minor.$patch-$suffix"
        val expectedCode = (
            major * 100_000_000L +
                minor * 1_000_000L +
                patch * 1_000L +
                (fnv1a32(suffix) % 3383L) +
                1_000L
            ).toInt()

        assertEquals("0.0.1-alpha", expectedName)
        assertEquals(expectedName, BuildConfig.VERSION_NAME)
        assertEquals(expectedCode, BuildConfig.VERSION_CODE)
    }

    @Test
    fun mainMenu_versionLabelIsBottomRightAndDoesNotOverlapModsButton() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val engine = TessellateEngine(ctx, autoInitialize = false)
        try {
            val renderer = TexturedUiRenderer(ctx, engine, createNoOpBackend(), autoLoadDiskResources = false)
            assertEquals("v0.0.1-alpha", renderer.menuVersionLabel)

            // Standard landscape phone
            renderer.onSurfaceChanged(1920, 1080)
            assertEquals(1892f, renderer.menuVersionRightX, 0.01f)
            assertEquals(1052f, renderer.menuVersionBottomY, 0.01f)
            assertTrue(renderer.menuVersionRightX > 1920f * 0.8f)
            assertTrue(renderer.menuVersionBottomY > 1080f * 0.9f)
            assertTrue(
                "Version label must not overlap bottom-left Mods button",
                renderer.menuVersionRightX - 150f > renderer.modsButton.rect.right
            )

            // Narrow screen check
            renderer.onSurfaceChanged(640, 360)
            assertEquals(612f, renderer.menuVersionRightX, 0.01f)
            assertEquals(332f, renderer.menuVersionBottomY, 0.01f)
            assertTrue(
                "Version label must stay clear of Mods button on narrow 640px layout",
                renderer.menuVersionRightX - 150f > renderer.modsButton.rect.right
            )
        } finally {
            engine.onDestroy()
        }
    }

    @Test
    fun clearAppData_missingSettingsBootsImmediatelyWithDefaultsInOneAttempt() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val file = SettingsManager.resolveSettingsFile(ctx)
        val bak = File(file.parentFile, "${file.name}.bak")
        file.delete()
        bak.delete()

        val mgr = SettingsManager(ctx)
        val outcome = mgr.loadSettingsWithOutcomeBlocking()
        assertEquals(SettingsManager.SettingsLoadSource.MISSING, outcome.source)
        assertEquals(1, mgr.lastReadAttemptCount)
        assertEquals(0, mgr.lastReadRetryCount)
        assertEquals(GameSettings(), outcome.settings)
    }

    @Test
    fun startupHangRecovery_clearAppDataThenSafeModeBootsCleanlyWithDefaults() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val file = SettingsManager.resolveSettingsFile(ctx)
        val bak = File(file.parentFile, "${file.name}.bak")
        // Simulate corrupted/stuck settings before clear-app-data
        file.parentFile?.mkdirs()
        file.writeText("{corrupted!!!")
        bak.delete()

        // Simulate clear app data
        file.delete()
        bak.delete()

        val engine = TessellateEngine(ctx, autoInitialize = false)
        try {
            val res = engine.initializeStartup(
                SafeModeConfig(
                    enabled = true,
                    skipModsOnBoot = true,
                    disableParallelMeshing = true,
                    disableAsyncMeshPrebuild = true,
                    disableMipmapping = true,
                    disableAnisotropicFiltering = true,
                    disableAstcTextures = true,
                    disableNanoTimeProfiler = true
                )
            )
            assertTrue("Expected clean SafeMode boot after clearing app data, got: ${res.exceptionOrNull()}", res.isSuccess)
            assertTrue(engine.initialSettingsLoadJob.isCompleted)
            assertEquals(GameSettings().fov, engine.currentSettings.fov, 1e-4f)
            assertEquals(GameSettings().renderDistance, engine.currentSettings.renderDistance)
        } finally {
            engine.onDestroy()
        }
    }

    @Test
    fun distantLodRenderer_enablesClipDistance0WhenExtensionPresent_andSkipsWhenAbsent() {
        assertEquals(0x3000, GlConstants.GL_CLIP_DISTANCE0_EXT)

        // 1. Extension present -> hardware gl_ClipDistance[0] active -> glEnable(GL_CLIP_DISTANCE0_EXT) around draw
        val extEvents = mutableListOf<String>()
        val extBackend = createClipTrackingBackend(
            extensions = "GL_OES_standard_derivatives GL_EXT_clip_cull_distance",
            events = extEvents
        )
        val skyWithExt = SkyboxAndFogRenderer(extBackend)
        skyWithExt.initGl()
        assertTrue(skyWithExt.clipDistanceSupported)

        val lodWithExt = DistantLodRenderer(extBackend, LodRegenerationQueue())
        lodWithExt.initGl(skyWithExt.clipDistanceSupported)
        assertTrue(lodWithExt.isShaderReady)
        assertTrue(lodWithExt.usesHardwareClipDistance)

        val drawnWithExt = renderSingleChunkLod(lodWithExt)
        assertTrue("Expected at least 1 LOD draw call", drawnWithExt > 0)
        val enableIdx = extEvents.indexOf("enableClip:0")
        val drawIdx = extEvents.indexOfFirst { it == "drawArrays" }
        val disableIdx = extEvents.lastIndexOf("disableClip:0")
        assertTrue("Expected glEnable(GL_CLIP_DISTANCE0_EXT), events=$extEvents", enableIdx >= 0)
        assertTrue("Expected drawArrays after glEnable, events=$extEvents", drawIdx > enableIdx)
        assertTrue("Expected glDisable(GL_CLIP_DISTANCE0_EXT) after draw, events=$extEvents", disableIdx > drawIdx)

        // 2. Extension absent -> fragment-discard fallback -> no glEnable(GL_CLIP_DISTANCE0_EXT)
        val fallbackEvents = mutableListOf<String>()
        val fallbackBackend = createClipTrackingBackend(
            extensions = "GL_OES_standard_derivatives",
            events = fallbackEvents
        )
        val skyNoExt = SkyboxAndFogRenderer(fallbackBackend)
        skyNoExt.initGl()
        assertFalse(skyNoExt.clipDistanceSupported)
        assertTrue(skyNoExt.lastLodFragmentShader.contains("discard;"))

        val lodNoExt = DistantLodRenderer(fallbackBackend, LodRegenerationQueue())
        lodNoExt.initGl(skyNoExt.clipDistanceSupported)
        assertTrue(lodNoExt.isShaderReady)
        assertFalse(lodNoExt.usesHardwareClipDistance)

        val drawnNoExt = renderSingleChunkLod(lodNoExt)
        assertTrue("Expected fallback LOD draw call", drawnNoExt > 0)
        assertFalse("Must NOT enable GL_CLIP_DISTANCE0_EXT on fallback path", fallbackEvents.any { it.startsWith("enableClip:") })
        assertFalse("Must NOT toggle clip distance state on fallback path", fallbackEvents.any { it.startsWith("disableClip:") })
        assertTrue("Fallback path must still issue drawArrays", fallbackEvents.contains("drawArrays"))
    }

    @Test
    fun androidGcCountProvider_returnsUnavailableWithoutCrashing_andBenchmarkHandlesItCleanly() {
        val provider = com.nitrous.tessellate.telemetry.AndroidGcCountProvider
        val status = provider.readGcStatus()
        assertEquals(
            com.nitrous.tessellate.optimization.GcCountProvider.UNAVAILABLE,
            status
        )
        assertEquals(-1L, provider.readGcCount())

        val table = com.nitrous.tessellate.optimization.SoaBenchmarkTable(capacity = 8)
        val row = com.nitrous.tessellate.optimization.SoaBenchmarkRunner.measurePath(
            table = table,
            pathId = "android.render",
            category = "Rendering",
            iterations = 4,
            warmupIterations = 1,
            gcCountProvider = provider
        ) {
            var s = 0
            for (i in 0 until 64) s += i
            assertTrue(s > 0)
        }
        assertEquals(-1, table.gcCounts[row])
        assertEquals(0, table.computeTotalGcEvents())
        assertTrue(table.formatReport().contains("gc=unavailable"))
    }

    private fun renderSingleChunkLod(lodRenderer: DistantLodRenderer): Int {
        val world = World(chunksX = 2, chunksY = 1, chunksZ = 2)
        try {
            val chunk = world.getChunk(0, 0, 0)!!
            world.setBlock(4, 10, 4, BlockType.STONE)
            lodRenderer.updateFromWorld(
                world = world,
                loadedChunks = listOf(chunk),
                focusX = 8.0,
                focusZ = 8.0,
                layer2EndBlocks = 128f,
                distantViewEndBlocks = 256f,
                distantViewEnabled = true,
                uploadToGpu = true
            )
            assertEquals(1, lodRenderer.cachedEntryCount)

            val thresholds = DistantViewDistances.effectiveLayerThresholdsBlocks(
                renderDistanceChunks = 4,
                layer2DistanceChunks = 4,
                layer3DistanceChunks = 8,
                distantViewDistanceChunks = 16,
                lodRotEnabled = false
            )
            val fog = SkyFogState(
                sunDirX = 0f, sunDirY = 1f, sunDirZ = 0f,
                zenithR = 0.2f, zenithG = 0.5f, zenithB = 0.9f,
                horizonR = 0.6f, horizonG = 0.7f, horizonB = 0.9f,
                fogStartBlocks = 64f, fogEndBlocks = 256f,
                seamFadeStartBlocks = 48f, seamFadeEndBlocks = 64f,
                fogEnabled = true
            )
            return lodRenderer.render(
                viewProjectionMatrix = Matrix4.create(),
                cameraX = 500.0,
                cameraY = 64.0,
                cameraZ = 500.0,
                fogState = fog,
                layerThresholds = thresholds,
                distantViewEnabled = true,
                distantViewDistanceChunks = 128,
                loadedChunkPositions = emptySet()
            )
        } finally {
            world.destroy()
        }
    }

    private fun createClipTrackingBackend(
        extensions: String?,
        events: MutableList<String>
    ): GraphicsBackend = object : GraphicsBackend by createNoOpBackend() {
        override fun queryExtensions(): String? = extensions
        override fun setClipDistanceEnabled(index: Int, enabled: Boolean) {
            events.add(if (enabled) "enableClip:$index" else "disableClip:$index")
        }
        override fun drawArrays(mode: Int, first: Int, count: Int) {
            events.add("drawArrays")
        }
    }

    private fun createNoOpBackend(): GraphicsBackend = object : GraphicsBackend {
        private var next = 1
        override fun initialize() {}
        override fun clear(r: Float, g: Float, b: Float, a: Float) {}
        override fun createVertexArray(): Int = next++
        override fun bindVertexArray(handle: Int) {}
        override fun deleteVertexArray(handle: Int) {}
        override fun createBuffer(): Int = next++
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
        override fun createProgram(vertexSource: String, fragmentSource: String): Int = next++
        override fun deleteProgram(program: Int) {}
        override fun useProgram(program: Int) {}
        override fun getUniformLocation(program: Int, name: String): Int = 1
        override fun setUniform1i(location: Int, value: Int) {}
        override fun setUniform1f(location: Int, value: Float) {}
        override fun setUniform3f(location: Int, x: Float, y: Float, z: Float) {}
        override fun setUniform4f(location: Int, x: Float, y: Float, z: Float, w: Float) {}
        override fun setUniform4fv(location: Int, count: Int, values: FloatArray, offset: Int) {}
        override fun setUniformMatrix4(location: Int, matrix: FloatArray) {}
        override fun createTexture(): Int = next++
        override fun deleteTexture(handle: Int) {}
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
    }
}
