// Total tests in this file: 7
package com.nitrous.tessellate

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.core.AppState
import com.nitrous.tessellate.core.SceneMode
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.entity.EntityRenderer
import com.nitrous.tessellate.graphics.GraphicsBackend
import com.nitrous.tessellate.graphics.TessellateSurfaceView
import com.nitrous.tessellate.logging.MemoryProfiler
import com.nitrous.tessellate.logging.TessellateLogcatReader
import com.nitrous.tessellate.registry.AndroidRegistryBootstrap
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.settings.SettingControlType
import com.nitrous.tessellate.settings.SettingsManager
import com.nitrous.tessellate.settings.VanillaSettingsRegistrar
import com.nitrous.tessellate.texture.TexturePipeline
import com.nitrous.tessellate.ui.UiBatchRenderer
import java.nio.Buffer
import com.nitrous.tessellate.world.BlockType
import com.nitrous.tessellate.world.Chunk
import com.nitrous.tessellate.world.ChunkMesh
import com.nitrous.tessellate.world.Direction
import com.nitrous.tessellate.world.ParallelChunkMesher
import com.nitrous.tessellate.world.World
import com.nitrous.tessellate.world.WorldRenderer
import com.nitrous.tessellate.worldgen.SurfacePass
import com.nitrous.tessellate.worldgen.WorldGenColumnContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd030GrandmasterPassTest {

    private lateinit var context: Context
    private lateinit var baseFilesDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AndroidRegistryBootstrap.initialize(context)
        baseFilesDir = WorldSaveManager.getBaseFilesDir(context)
        cleanFiles()
    }

    @After
    fun tearDown() {
        cleanFiles()
    }

    private fun cleanFiles() {
        File(baseFilesDir, TessellateLogcatReader.LOGS_DIR_NAME).deleteRecursively()
        SettingsManager.resolveSettingsFile(context).delete()
        File(baseFilesDir, "settings.json.tmp").delete()
        File(baseFilesDir, "settings.json.bak").delete()
        clearFileProviderCache()
    }

    private fun clearFileProviderCache() {
        try {
            val cacheField = FileProvider::class.java.getDeclaredField("sCache")
            cacheField.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            (cacheField.get(null) as? MutableMap<*, *>)?.clear()
        } catch (_: Throwable) {
        }
    }

    private fun awaitSettings(engine: TessellateEngine) {
        val deadline = System.currentTimeMillis() + 5000L
        while (!engine.initialSettingsLoadJob.isCompleted && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun tapAt(engine: TessellateEngine, x: Float, y: Float, t0: Long = SystemClock.uptimeMillis()) {
        val down = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, x, y, 0)
        assertTrue(engine.onTouchEvent(down))
        down.recycle()
        val up = MotionEvent.obtain(t0, t0 + 25, MotionEvent.ACTION_UP, x, y, 0)
        assertTrue(engine.onTouchEvent(up))
        up.recycle()
    }

    // =========================================================================
    // 1. GLES 3.2 UPGRADE (Manifest, EGL Attribs, #version 310 es)
    // =========================================================================

    @Test
    fun `manifest, EGL context attributes, and shader sources target OpenGL ES 3_2 and 310 es`() {
        val reqFeatures = context.packageManager
            .getPackageInfo(context.packageName, android.content.pm.PackageManager.GET_CONFIGURATIONS)
            .reqFeatures
        val glesFeature = reqFeatures?.firstOrNull { it.reqGlEsVersion != 0 }
        assertNotNull("AndroidManifest must declare <uses-feature android:glEsVersion>", glesFeature)
        assertEquals(0x00030002, glesFeature!!.reqGlEsVersion)

        val ctxAttribs = TessellateSurfaceView.buildGles32ContextAttribs().toList()
        assertEquals(
            listOf(
                TessellateSurfaceView.EGL_CONTEXT_CLIENT_VERSION, 3,
                TessellateSurfaceView.EGL_CONTEXT_MINOR_VERSION_KHR, 2,
                javax.microedition.khronos.egl.EGL10.EGL_NONE
            ),
            ctxAttribs
        )

        val cfgSpec = TessellateSurfaceView.buildGles3ConfigSpec().toList()
        val renderableIdx = cfgSpec.indexOf(javax.microedition.khronos.egl.EGL10.EGL_RENDERABLE_TYPE)
        assertTrue(renderableIdx >= 0)
        assertEquals(TessellateSurfaceView.EGL_OPENGL_ES3_BIT_KHR, cfgSpec[renderableIdx + 1])

        val recordedShaders = mutableListOf<String>()
        val recordingBackend = createRecordingGraphicsBackend(recordedShaders)
        EntityRenderer(recordingBackend).initGl()
        UiBatchRenderer(recordingBackend).initGl()

        val shaderSources = listOf(
            WorldRenderer.CHUNK_VERTEX_SHADER_SOURCE,
            WorldRenderer.OPAQUE_FRAGMENT_SHADER_SOURCE,
            WorldRenderer.CUTOUT_FRAGMENT_SHADER_SOURCE,
            WorldRenderer.TRANSPARENT_FRAGMENT_SHADER_SOURCE
        ) + recordedShaders
        assertTrue("Expected compiled shader sources from EntityRenderer & UiBatchRenderer", recordedShaders.size >= 4)
        for (src in shaderSources) {
            assertTrue("Expected #version 310 es in shader:\n${src.take(80)}", src.contains("#version 310 es"))
            assertFalse("Unexpected #version 300 es in shader", src.contains("#version 300 es"))
        }
    }

    private fun createRecordingGraphicsBackend(recordedShaders: MutableList<String>): GraphicsBackend {
        var nextHandle = 1
        return object : GraphicsBackend {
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
            override fun createProgram(vertexSource: String, fragmentSource: String): Int {
                recordedShaders.add(vertexSource)
                recordedShaders.add(fragmentSource)
                return nextHandle++
            }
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

    // =========================================================================
    // 2. EARLY-Z SHADER SPLIT (Opaque vs Cutout vs Transparent)
    // =========================================================================

    @Test
    fun `shader assets and chunk geometry split opaque, cutout, and transparent passes`() {
        val opaqueAsset = context.assets.open("shaders/opaque.frag").bufferedReader().use { it.readText() }
        val cutoutAsset = context.assets.open("shaders/cutout.frag").bufferedReader().use { it.readText() }
        val transparentAsset = context.assets.open("shaders/transparent.frag").bufferedReader().use { it.readText() }

        assertTrue(opaqueAsset.contains("#version 310 es"))
        assertTrue(opaqueAsset.contains("layout(early_fragment_tests) in;"))
        assertFalse("opaque.frag must NOT use discard so Early-Z remains enabled", opaqueAsset.contains("discard"))

        assertTrue(cutoutAsset.contains("#version 310 es"))
        assertTrue("cutout.frag must discard alpha-cutout pixels", cutoutAsset.contains("discard"))
        assertFalse(cutoutAsset.contains("early_fragment_tests"))

        assertTrue(transparentAsset.contains("#version 310 es"))
        assertFalse(transparentAsset.contains("discard"))
        assertTrue(transparentAsset.contains("texColor.a"))

        // Verify block cutout classification
        assertFalse(BlockType.STONE.isCutout)
        assertTrue(BlockType.LEAVES.isCutout)
        assertTrue(BlockType.GLASS.isCutout)
        assertTrue(BlockType.TORCH.isCutout)

        val world = World(chunksX = 1, chunksY = 1, chunksZ = 1)
        val pipeline = TexturePipeline(context)
        val chunk = world.getChunk(0, 0, 0)!!
        world.setBlock(2, 4, 2, BlockType.STONE)
        world.setBlock(6, 4, 6, BlockType.LEAVES)
        world.setBlock(10, 4, 10, BlockType.TORCH)

        val mesh = ChunkMesh(chunk)
        mesh.generateMeshData(world, pipeline)

        assertTrue("Opaque stone block should generate opaque faces", mesh.opaqueFacesCount > 0)
        assertTrue("Leaves & torch should generate cutout faces", mesh.cutoutFacesCount > 0)
        assertEquals(0, mesh.translucentFacesCount)
        assertEquals(mesh.cutoutIndexCount, mesh.transparentIndexCount)
    }

    // =========================================================================
    // 3. ASYNC MESHER BACKPRESSURE
    // =========================================================================

    @Test
    fun `parallel chunk mesher enforces default budget 50 and pauses jobs when budget is saturated`() {
        assertEquals(50, ParallelChunkMesher.DEFAULT_IN_FLIGHT_BUDGET)

        val budget = 4
        val mesher = ParallelChunkMesher(workerThreadCount = 1, inFlightBudget = budget)
        val world = World(chunksX = 8, chunksY = 1, chunksZ = 1)
        val pipeline = TexturePipeline(context)
        try {
            var accepted = 0
            for (cx in 0 until 8) {
                val c = world.getChunk(cx, 0, 0)!!
                c.setBlock(4, 4, 4, BlockType.STONE)
                c.markDirty()
                if (mesher.submitDirtyChunk(c, world, pipeline, forceRebuild = true)) {
                    accepted++
                }
            }

            assertEquals("Mesher must cap total in-flight + queued completed jobs at inFlightBudget", budget, accepted)
            assertTrue("Mesher should report backpressure once budget is full", mesher.isBackpressured)
            assertFalse(mesher.canAcceptJob())

            // Wait for those 4 jobs to reach completedQueue (they still consume inFlightBudget until drained)
            val deadline = System.currentTimeMillis() + 3000L
            while (mesher.completedPendingCount < budget && System.currentTimeMillis() < deadline) {
                Thread.sleep(5)
            }
            assertEquals(budget, mesher.completedPendingCount)
            assertFalse(
                "Completed but unconsumed meshes must continue counting toward inFlightBudget",
                mesher.submitDirtyChunk(world.getChunk(5, 0, 0)!!, world, pipeline, forceRebuild = true)
            )

            // Drain completedQueue -> backpressure clears and remaining chunks can submit
            var drained = 0
            while (mesher.pollCompletedMesh() != null) {
                drained++
            }
            assertEquals(budget, drained)
            assertEquals(0, mesher.inFlightCount)
            assertTrue(mesher.canAcceptJob())
            assertTrue(
                mesher.submitDirtyChunk(world.getChunk(5, 0, 0)!!, world, pipeline, forceRebuild = true)
            )
        } finally {
            mesher.shutdown()
        }
    }

    // =========================================================================
    // 4 & 5. WORLDGEN COLUMN CACHING & LIGHTING CLEANUP
    // =========================================================================

    @Test
    fun `worldgen column context computes 2D heightmap once per column and SurfacePass skips light allocation`() {
        val world = World(chunksX = 1, chunksY = 8, chunksZ = 1)
        val seed = world.seed
        val colCtx = WorldGenColumnContext(seed = seed, chunkX = 0L, chunkZ = 0L)

        assertEquals(256, colCtx.surfaceComputeCount)
        for (lz in 0 until Chunk.SIZE) {
            for (lx in 0 until Chunk.SIZE) {
                assertEquals(
                    SurfacePass.computeSurfaceY(seed, lx, lz),
                    colCtx.getSurfaceY(lx, lz)
                )
            }
        }

        val surfacePass = SurfacePass()
        // Pass shared columnContext across all vertical chunks in column (0, 0)
        for (cy in 0 until 8) {
            val chunk = world.getChunk(0, cy, 0)!!
            chunk.fill(BlockType.STONE)
            surfacePass.generate(chunk, world, colCtx)
            assertNull("SurfacePass must not allocate lightIntended buffer", chunk.lightIntended)
            assertNull("SurfacePass must not allocate lightRendered buffer", chunk.lightRendered)
        }

        // Column context compute count stayed strictly 256 across all 8 chunks
        assertEquals(256, colCtx.surfaceComputeCount)

        // Initialize lighting top-down just as World does during column generation
        for (cy in 7 downTo 0) {
            val c = world.getChunk(0, cy, 0)!!
            c.recalculateEmpty()
            world.lightEngine.initializeChunkLighting(c, world)
        }

        val sampleSurfaceY = colCtx.getSurfaceY(5, 7)
        assertEquals(BlockType.GRASS, world.getBlock(5, sampleSurfaceY, 7))
        assertEquals(BlockType.AIR, world.getBlock(5, sampleSurfaceY + 1, 7))

        val aboveSurfaceY = sampleSurfaceY + 1
        val aboveSurfaceChunk = world.getChunk(0, aboveSurfaceY shr 4, 0)!!
        assertEquals(
            Chunk.MAX_LIGHT,
            aboveSurfaceChunk.getIntendedLight(5, aboveSurfaceY and 15, 7)
        )
    }

    // =========================================================================
    // 6. ZERO-ALLOCATION FIXES (Cached Chunk.pos, Heapsort, Raycast Chunk Cache)
    // =========================================================================

    @Test
    fun `cached Chunk pos, in-place Heapsort for gt 32 meshes, and raycast DDA chunk cache behave accurately`() {
        val world = World(chunksX = 4, chunksY = 2, chunksZ = 1)
        val chunkA = world.getChunk(0, 0, 0)!!
        assertSame(chunkA.pos, chunkA.pos)
        assertEquals(0L, chunkA.pos.x)
        assertEquals(0L, chunkA.pos.y)
        assertEquals(0L, chunkA.pos.z)

        // Verify in-place Heapsort (> 32 branch) sorts meshes ascending by sortDistSq accurately
        val list = ArrayList<ChunkMesh>(48)
        val distances = doubleArrayOf(
            90.0, 12.0, 44.0, 1.0, 75.0, 33.0, 18.0, 62.0,
            5.0, 88.0, 27.0, 41.0, 99.0, 3.0, 50.0, 19.0,
            81.0, 14.0, 66.0, 7.0, 38.0, 72.0, 22.0, 54.0,
            11.0, 95.0, 29.0, 46.0, 60.0, 2.0, 77.0, 35.0,
            6.0, 84.0, 16.0, 49.0, 68.0, 25.0, 92.0, 8.0
        )
        assertTrue(distances.size > 32)
        for (d in distances) {
            val mesh = ChunkMesh(chunkA)
            mesh.sortDistSq = d
            list.add(mesh)
        }

        WorldRenderer.sortMeshesAscendingByDistSq(list)
        val sortedExpected = distances.sorted()
        assertEquals(sortedExpected.size, list.size)
        for (i in sortedExpected.indices) {
            assertEquals(sortedExpected[i], list[i].sortDistSq, 1e-6)
        }

        // Verify World.raycast crosses multiple chunks in open sky (Y=20) with cached chunk lookup
        world.setBlock(35, 20, 5, BlockType.STONE)
        val hit = world.raycast(
            originX = 1.5, originY = 20.5, originZ = 5.5,
            dirX = 1.0, dirY = 0.0, dirZ = 0.0,
            maxDistance = 40.0
        )
        assertNotNull(hit)
        assertEquals(35L, hit!!.blockPos.x)
        assertEquals(20L, hit.blockPos.y)
        assertEquals(5L, hit.blockPos.z)
        assertEquals(Direction.WEST, hit.face)
    }

    // =========================================================================
    // 7. MEMORY PROFILER, HUD READOUT, & CSV SHARE BUTTON
    // =========================================================================

    @Test
    fun `memory profiler logs Heap and Native Heap every 1000ms into 300-entry ring buffer and exports CSV`() {
        var fakeUsed = 48L * MemoryProfiler.BYTES_PER_MIB
        var fakeMax = 256L * MemoryProfiler.BYTES_PER_MIB
        var fakeNative = 19L * MemoryProfiler.BYTES_PER_MIB

        val profiler = MemoryProfiler { out ->
            out[0] = fakeUsed
            out[1] = fakeMax
            out[2] = fakeNative
        }
        assertEquals(300, profiler.capacity)
        assertEquals(1000L, profiler.sampleIntervalMs)

        // First sample accepted; sub-1000ms calls are throttled
        assertTrue(profiler.sampleIfDue(nowMs = 1_000L, nowElapsedMs = 1_000L))
        assertFalse(profiler.sampleIfDue(nowMs = 1_500L, nowElapsedMs = 1_500L))
        assertFalse(profiler.sampleIfDue(nowMs = 1_999L, nowElapsedMs = 1_999L))
        assertEquals(1, profiler.size())

        // Subsequent samples every 1000ms wrap cleanly past 300 entries
        for (sec in 1..305) {
            fakeUsed = (sec % 200L + 10L) * MemoryProfiler.BYTES_PER_MIB
            fakeNative = (sec % 100L + 5L) * MemoryProfiler.BYTES_PER_MIB
            assertTrue(
                profiler.sampleIfDue(
                    nowMs = 1_000L + sec * 1_000L,
                    nowElapsedMs = 1_000L + sec * 1_000L
                )
            )
        }

        assertEquals(300, profiler.size())
        val entries = profiler.snapshotEntries()
        assertEquals(300, entries.size)
        // Oldest retained entry should be sec = 6 (1_000 + 6_000 = 7_000), newest sec = 305 (306_000)
        assertEquals(7_000L, entries.first().timestampMs)
        assertEquals(306_000L, entries.last().timestampMs)

        val sb = StringBuilder()
        profiler.appendHudRamText(sb)
        assertEquals("RAM: 115/256 MB | Native: 10 MB", sb.toString())

        val csvText = profiler.exportToCsvString()
        val csvLines = csvText.trimEnd().lines()
        assertEquals(301, csvLines.size)
        assertEquals(MemoryProfiler.CSV_HEADER, csvLines.first())
        assertTrue(csvLines.last().startsWith("306000,115,256,10,"))
    }

    @Test
    fun `debug options Share Memory Profile button writes CSV and launches FileProvider ACTION_SEND chooser`() {
        val engine = TessellateEngine(context)
        awaitSettings(engine)
        engine.onSurfaceChanged(1920, 1080)
        try {
            assertTrue(engine.settingsRegistry.setValue("tessellate:enable_debug_options", true).isValid)
            assertTrue(engine.settingsRegistry.setValue("tessellate:debug_ram_usage", true).isValid)
            assertTrue(engine.uiRenderer.refreshThrottledHudTelemetry(force = true, sceneMode = SceneMode.WORLD))
            assertTrue(
                "HUD must display Heap and Native RAM readout, got '${engine.uiRenderer.cachedRamText}'",
                Regex("""^RAM: \d+/\d+ MB \| Native: \d+ MB$""").matches(engine.uiRenderer.cachedRamText)
            )

            var capturedChooser: Intent? = null
            engine.shareMemoryProfileIntentLauncher = { intent ->
                capturedChooser = intent
                true
            }

            engine.setAppState(AppState.DEBUG_OPTIONS)
            val screen = engine.uiRenderer.settingsScreen
            screen.selectCategory(VanillaSettingsRegistrar.CAT_DEBUG_LOGGING)
            val rows = screen.getVisibleRows()
            val shareMemRow = rows.firstOrNull { it.definition.id == "tessellate:debug_share_memory_profile" }
            assertNotNull("Share Memory Profile button must exist in Debug Options", shareMemRow)
            assertEquals(SettingControlType.BUTTON, shareMemRow!!.definition.controlType)
            assertEquals("Share Memory Profile", shareMemRow.definition.label)

            tapAt(engine, shareMemRow.actionButton!!.rect.centerX(), shareMemRow.actionButton!!.rect.centerY())

            val expectedCsv = File(baseFilesDir, "logs/${MemoryProfiler.EXPORT_FILE_NAME}")
            assertTrue("tessellate_memory_profile.csv must exist in files/logs/", expectedCsv.isFile)
            val csvLines = expectedCsv.readText(Charsets.UTF_8).trimEnd().lines()
            assertTrue("CSV must contain header + at least 1 sample row", csvLines.size >= 2)
            assertEquals(MemoryProfiler.CSV_HEADER, csvLines.first())

            assertNotNull(
                "Share Memory Profile must launch chooser Intent (status=${screen.statusBannerText})",
                capturedChooser
            )
            assertEquals(Intent.ACTION_CHOOSER, capturedChooser!!.action)
            assertEquals("Share Memory Profile", capturedChooser!!.getCharSequenceExtra(Intent.EXTRA_TITLE)?.toString())

            @Suppress("DEPRECATION")
            val sendIntent = capturedChooser!!.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
            assertNotNull(sendIntent)
            assertEquals(Intent.ACTION_SEND, sendIntent!!.action)
            assertEquals("text/csv", sendIntent.type)
            assertTrue((sendIntent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)

            @Suppress("DEPRECATION")
            val streamUri = sendIntent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            assertNotNull(streamUri)
            val expectedUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                expectedCsv
            )
            assertEquals(expectedUri, streamUri)
        } finally {
            engine.onDestroy()
            engine.worldScene.destroySession()
        }
    }
}
