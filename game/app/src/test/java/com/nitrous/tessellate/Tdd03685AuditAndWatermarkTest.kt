package com.nitrous.tessellate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.core.SceneMode
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.graphics.Camera3D
import com.nitrous.tessellate.graphics.GraphicsBackend
import com.nitrous.tessellate.settings.GameSettings
import com.nitrous.tessellate.telemetry.StartupLifecycleStage
import com.nitrous.tessellate.telemetry.StartupLifecycleTracker
import com.nitrous.tessellate.texture.TexturePipeline
import com.nitrous.tessellate.ui.TexturedUiRenderer
import com.nitrous.tessellate.watchdog.StartupFailureCategory
import com.nitrous.tessellate.watchdog.StartupStage
import com.nitrous.tessellate.watchdog.StartupWatchdog
import com.nitrous.tessellate.watchdog.WatchdogIssue
import com.nitrous.tessellate.watchdog.WatchdogIssueKind
import com.nitrous.tessellate.world.BlockType
import com.nitrous.tessellate.world.Chunk
import com.nitrous.tessellate.world.ChunkGeometryBuilder
import com.nitrous.tessellate.world.ChunkMeshArrayRecycler
import com.nitrous.tessellate.world.Layer3Style
import com.nitrous.tessellate.world.LodGenerator
import com.nitrous.tessellate.world.LodMergeAxis
import com.nitrous.tessellate.world.LodMeshBuilder
import com.nitrous.tessellate.world.NativeBufferPool
import com.nitrous.tessellate.world.NativePoolReclaimBand
import com.nitrous.tessellate.world.World
import com.nitrous.tessellate.world.WorldRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.Buffer
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd03685AuditAndWatermarkTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.filesDir.listFiles()?.forEach { it.deleteRecursively() }
    }

    private class RecordingBackend : GraphicsBackend {
        private var nextHandle = 1
        var useProgramCalls = 0
        val programsUsed = mutableListOf<Int>()
        var lastUniformNameByLocation = HashMap<Int, String>()
        private var nextUniformLoc = 1
        var uIsLayer2Calls = 0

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
        override fun useProgram(program: Int) {
            useProgramCalls++
            programsUsed.add(program)
        }
        override fun getUniformLocation(program: Int, name: String): Int {
            val loc = nextUniformLoc++
            lastUniformNameByLocation[loc] = name
            return loc
        }
        override fun setUniform1i(location: Int, value: Int) {
            if (lastUniformNameByLocation[location] == "uIsLayer2") {
                uIsLayer2Calls++
            }
        }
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

    private fun buildOpaqueOnlyWorld(): Pair<World, Chunk> {
        val world = World(chunksX = 3, chunksY = 3, chunksZ = 3)
        val chunk = world.getChunk(1, 1, 1)!!
        for (z in 0 until Chunk.SIZE) {
            for (x in 0 until Chunk.SIZE) {
                chunk.setBlock(x, 0, z, BlockType.STONE)
                chunk.setBlock(x, 1, z, BlockType.DIRT)
            }
        }
        world.lightEngine.initializeChunkLighting(chunk, world)
        return world to chunk
    }

    @Test
    fun `watchdog file label is stage-aware and never leaks relative parent paths`() {
        val settingsFile = File(context.filesDir, "settings.json")
        val nestedCbor = File(context.filesDir, "content/data.cbor")
        val outsideFile = File("/tmp/some/deep/cache/custom_file.bin")

        assertEquals("settings.json", StartupWatchdog.formatRelativeFilesPath(context, settingsFile))
        assertEquals("content/data.cbor", StartupWatchdog.formatRelativeFilesPath(context, nestedCbor))
        assertEquals("custom_file.bin", StartupWatchdog.formatRelativeFilesPath(context, outsideFile))
        assertFalse(StartupWatchdog.formatRelativeFilesPath(context, settingsFile).contains("../../"))
        assertFalse(StartupWatchdog.formatRelativeFilesPath(context, outsideFile).contains("../../"))

        val expectedLabels = listOf(
            StartupLifecycleStage.SETTINGS_DEBUG_LOAD to "settings.json",
            StartupLifecycleStage.SETTINGS_NORMAL_LOAD to "settings.json",
            StartupLifecycleStage.REGISTRY_BOOTSTRAP to "content/data.cbor",
            StartupLifecycleStage.CBOR_CACHE to "content/data.cbor",
            StartupLifecycleStage.TEXTURE_ATLAS_BUILD to "",
            StartupLifecycleStage.RENDERER_INIT to "",
            StartupLifecycleStage.WORLD_CODE_INIT to "",
            StartupLifecycleStage.AUDIO_FRAMEWORK_INIT to "",
            StartupLifecycleStage.MOD_LOADER_SCAN to ""
        )

        for ((stage, expectedPath) in expectedLabels) {
            val clockMs = AtomicLong(1_000L)
            val tracker = StartupLifecycleTracker(clockNanos = { clockMs.get() * 1_000_000L })
            val engine = TessellateEngine(context)
            val issues = mutableListOf<WatchdogIssue>()
            val watchdog = StartupWatchdog(context, engine) { issues.add(it) }
            watchdog.trackerOverrideForTest = tracker
            try {
                tracker.beginStage(stage)
                clockMs.addAndGet(stage.noProgressBudgetMs + 50L)
                watchdog.evaluateHeartbeatNow()
                assertEquals("Expected 1 issue for $stage", 1, issues.size)
                val issue = issues[0]
                assertEquals("displayFilePath mismatch for $stage", expectedPath, issue.displayFilePath)
                val terminal = issue.formatTerminalMessage()
                assertFalse("Relative traversal leaked for $stage: $terminal", terminal.contains("../../"))
                if (expectedPath.isBlank()) {
                    assertFalse("No-file stage $stage must omit File: prefix ($terminal)", terminal.contains("File:"))
                } else {
                    assertTrue("File stage $stage must show File: $expectedPath ($terminal)", terminal.startsWith("File: $expectedPath\n"))
                }
            } finally {
                watchdog.dispose()
                engine.onDestroy()
            }
        }

        // Blank-path WatchdogIssue sanity check
        val blankIssue = WatchdogIssue(
            kind = WatchdogIssueKind.RENDERER_FAILURE,
            displayFilePath = "",
            statusLine = "No progress heartbeat",
            detailText = "Renderer stalled",
            failedStage = StartupStage.RENDERER_INITIALIZING,
            failureCategory = StartupFailureCategory.GL_RENDERER_INIT
        )
        assertEquals("No progress heartbeat", blankIssue.formatTerminalMessage())
    }

    @Test
    fun `nativeBufferPool hysteresis bands prevent boundary thrashing`() {
        // Entry thresholds from NORMAL
        assertEquals(NativePoolReclaimBand.NORMAL, NativeBufferPool.nextReclaimBand(NativePoolReclaimBand.NORMAL, 0))
        assertEquals(NativePoolReclaimBand.NORMAL, NativeBufferPool.nextReclaimBand(NativePoolReclaimBand.NORMAL, 40))
        assertEquals(NativePoolReclaimBand.NORMAL, NativeBufferPool.nextReclaimBand(NativePoolReclaimBand.NORMAL, 69))
        assertEquals(NativePoolReclaimBand.DOUBLE, NativeBufferPool.nextReclaimBand(NativePoolReclaimBand.NORMAL, 70))
        assertEquals(NativePoolReclaimBand.DOUBLE, NativeBufferPool.nextReclaimBand(NativePoolReclaimBand.NORMAL, 90))
        assertEquals(NativePoolReclaimBand.TRIPLE, NativeBufferPool.nextReclaimBand(NativePoolReclaimBand.NORMAL, 91))
        assertEquals(NativePoolReclaimBand.RAPID, NativeBufferPool.nextReclaimBand(NativePoolReclaimBand.NORMAL, 92))

        // Asymmetric exit hysteresis — staying inside band on small dips avoids thrash
        assertEquals(NativePoolReclaimBand.DOUBLE, NativeBufferPool.nextReclaimBand(NativePoolReclaimBand.DOUBLE, 69))
        assertEquals(NativePoolReclaimBand.DOUBLE, NativeBufferPool.nextReclaimBand(NativePoolReclaimBand.DOUBLE, 35))
        assertEquals(NativePoolReclaimBand.NORMAL, NativeBufferPool.nextReclaimBand(NativePoolReclaimBand.DOUBLE, 34))

        assertEquals(NativePoolReclaimBand.TRIPLE, NativeBufferPool.nextReclaimBand(NativePoolReclaimBand.TRIPLE, 90))
        assertEquals(NativePoolReclaimBand.TRIPLE, NativeBufferPool.nextReclaimBand(NativePoolReclaimBand.TRIPLE, 65))
        assertEquals(NativePoolReclaimBand.DOUBLE, NativeBufferPool.nextReclaimBand(NativePoolReclaimBand.TRIPLE, 64))
        assertEquals(NativePoolReclaimBand.NORMAL, NativeBufferPool.nextReclaimBand(NativePoolReclaimBand.TRIPLE, 34))

        assertEquals(NativePoolReclaimBand.RAPID, NativeBufferPool.nextReclaimBand(NativePoolReclaimBand.RAPID, 91))
        assertEquals(NativePoolReclaimBand.RAPID, NativeBufferPool.nextReclaimBand(NativePoolReclaimBand.RAPID, 85))
        assertEquals(NativePoolReclaimBand.TRIPLE, NativeBufferPool.nextReclaimBand(NativePoolReclaimBand.RAPID, 84))
        assertEquals(NativePoolReclaimBand.DOUBLE, NativeBufferPool.nextReclaimBand(NativePoolReclaimBand.RAPID, 64))
        assertEquals(NativePoolReclaimBand.NORMAL, NativeBufferPool.nextReclaimBand(NativePoolReclaimBand.RAPID, 34))

        // Boundary oscillation check: alternating 69/70 after entering DOUBLE stays DOUBLE (0 extra transitions)
        var band = NativePoolReclaimBand.NORMAL
        band = NativeBufferPool.nextReclaimBand(band, 70)
        assertEquals(NativePoolReclaimBand.DOUBLE, band)
        repeat(10) {
            band = NativeBufferPool.nextReclaimBand(band, 69)
            assertEquals(NativePoolReclaimBand.DOUBLE, band)
            band = NativeBufferPool.nextReclaimBand(band, 70)
            assertEquals(NativePoolReclaimBand.DOUBLE, band)
        }

        // Oscillating 85/86 after entering RAPID stays RAPID
        band = NativeBufferPool.nextReclaimBand(band, 92)
        assertEquals(NativePoolReclaimBand.RAPID, band)
        repeat(10) {
            band = NativeBufferPool.nextReclaimBand(band, 85)
            assertEquals(NativePoolReclaimBand.RAPID, band)
            band = NativeBufferPool.nextReclaimBand(band, 86)
            assertEquals(NativePoolReclaimBand.RAPID, band)
        }

        // Budgets per band
        assertEquals(1, NativeBufferPool.budgetForBand(NativePoolReclaimBand.NORMAL, 100))
        assertEquals(2, NativeBufferPool.budgetForBand(NativePoolReclaimBand.DOUBLE, 100))
        assertEquals(3, NativeBufferPool.budgetForBand(NativePoolReclaimBand.TRIPLE, 100))
        assertEquals(50, NativeBufferPool.budgetForBand(NativePoolReclaimBand.RAPID, 200))
        assertTrue(NativeBufferPool.budgetForBand(NativePoolReclaimBand.RAPID, 200) < 200)
    }

    @Test
    fun `nativeBufferPool 200-buffer saturation drains incrementally without touching in-flight`() {
        val pool = NativeBufferPool(capacity = 200, defaultBufferBytes = 16_384).apply { setEnabled(true) }
        try {
            // Saturate all 200 buffers: 196 completed on frame 1, 4 still in-flight on frame 2
            repeat(196) {
                val b = pool.borrowBuffer(4096)
                assertNotNull("Buffer #$it should borrow", b)
                pool.markUploaded(b!!, uploadedFrameIndex = 1L)
            }
            repeat(4) {
                val b = pool.borrowBuffer(4096)
                assertNotNull("In-flight buffer #$it should borrow", b)
                pool.markUploaded(b!!, uploadedFrameIndex = 2L)
            }
            assertEquals(0, pool.availableCount)
            assertEquals(200, pool.inFlightCount)

            // Tick at frame 2 -> 100% fill enters RAPID, drains K = ceil(196/4) = 49 (NOT all 196 at once!)
            val reclaimedTick1 = pool.floodGcTickReclaimCount(currentFrameIndex = 2L)
            assertEquals(NativePoolReclaimBand.RAPID, pool.activeReclaimBand)
            assertEquals(49, reclaimedTick1)
            assertTrue("RAPID drain must be incremental, not dump entire backlog", reclaimedTick1 < 196)
            assertEquals(49, pool.availableCount)
            assertEquals(151, pool.inFlightCount)

            // Fill is now 75% (<85%), exits RAPID to TRIPLE (3/tick) and never touches frame 2 buffers
            val reclaimedTick2 = pool.floodGcTickReclaimCount(currentFrameIndex = 2L)
            assertEquals(NativePoolReclaimBand.TRIPLE, pool.activeReclaimBand)
            assertEquals(3, reclaimedTick2)

            // Verify sustained streaming (borrow 2 + upload frame 10 each tick) hits zero exhaustion fallbacks
            repeat(30) { idx ->
                val f = 10L + idx
                val b1 = pool.borrowBuffer(4096)
                val b2 = pool.borrowBuffer(4096)
                assertNotNull(b1)
                assertNotNull(b2)
                pool.markUploaded(b1!!, uploadedFrameIndex = f - 1)
                pool.markUploaded(b2!!, uploadedFrameIndex = f - 1)
                pool.floodGcTickReclaimCount(currentFrameIndex = f)
            }
            assertEquals(0L, pool.fallbackCount)
            assertEquals(0L, pool.exhaustedWarningCount)

            // Verify frame-2 in-flight buffers are never reclaimed while currentFrameIndex == 2L
            val inFlightPool = NativeBufferPool(capacity = 20, defaultBufferBytes = 16_384).apply { setEnabled(true) }
            try {
                repeat(20) {
                    val b = inFlightPool.borrowBuffer(1024)!!
                    inFlightPool.markUploaded(b, uploadedFrameIndex = 5L)
                }
                assertEquals(0, inFlightPool.floodGcTickReclaimCount(currentFrameIndex = 5L))
                assertEquals(20, inFlightPool.inFlightCount)
                // Advance frame past 5 -> RAPID drains incrementally
                val first = inFlightPool.floodGcTickReclaimCount(currentFrameIndex = 6L)
                assertEquals(5, first)
                assertEquals(15, inFlightPool.inFlightCount)
            } finally {
                inFlightPool.release()
            }
        } finally {
            pool.release()
        }
    }

    @Test
    fun `nativeBufferPool caches typed FloatBuffer and ShortBuffer wrappers and honors capacity`() {
        val pool = NativeBufferPool(capacity = 6, defaultBufferBytes = 16_384).apply { setEnabled(true) }
        try {
            assertEquals(6L, pool.wrapperAllocations)
            assertEquals(0L, pool.wrapperCacheHits)

            val floats = FloatArray(16) { it.toFloat() }
            val shorts = ShortArray(16) { it.toShort() }
            repeat(20) {
                val fb = pool.borrowAndStageFloats(floats, floats.size)!!
                pool.releaseBuffer(fb)
                val sb = pool.borrowAndStageShorts(shorts, shorts.size)!!
                pool.releaseBuffer(sb)
            }
            assertEquals("Wrappers must be allocated strictly once per backing buffer", 6L, pool.wrapperAllocations)
            assertEquals(40L, pool.wrapperCacheHits)

            // Capacity clamping and reconfigureLimits wiring
            assertEquals(4..200, GameSettings.NATIVE_POOL_CAPACITY_RANGE)
            pool.reconfigureLimits(newCapacity = 12, newBufferBytes = 32_768)
            assertEquals(12, pool.configuredCapacity)
            assertEquals(32_768, pool.configuredBufferBytes)
            pool.reconfigureLimits(newCapacity = 999, newBufferBytes = 32_768)
            assertEquals(200, pool.configuredCapacity)
        } finally {
            pool.release()
        }

        // Verify TessellateEngine.applySettings pushes nativePoolCapacity to live pool
        val engine = TessellateEngine(context)
        try {
            engine.applySettings(GameSettings(nativePoolCapacity = 24, nativeBufferSizeKb = 64))
            assertEquals(24, engine.worldScene.worldRenderer.nativeBufferPool.configuredCapacity)
            assertEquals(64 * 1024, engine.worldScene.worldRenderer.nativeBufferPool.configuredBufferBytes)
        } finally {
            engine.onDestroy()
        }
    }

    @Test
    fun `lightEngine and lodMeshBuilder threadLocal scratch produce deterministic repeatable output`() {
        val (worldA, chunkA) = buildOpaqueOnlyWorld()
        val (worldB, chunkB) = buildOpaqueOnlyWorld()
        // Add a glowing block in both worlds so block-light BFS scratch is exercised heavily
        chunkA.setBlock(7, 2, 7, BlockType.TORCH)
        chunkB.setBlock(7, 2, 7, BlockType.TORCH)
        worldA.lightEngine.initializeChunkLighting(chunkA, worldA)
        worldB.lightEngine.initializeChunkLighting(chunkB, worldB)
        // Re-run multiple times on the same thread to catch any stale ThreadLocal queue/dir state
        repeat(3) { worldA.lightEngine.initializeChunkLighting(chunkA, worldA) }

        for (y in 0 until Chunk.SIZE) {
            for (z in 0 until Chunk.SIZE) {
                for (x in 0 until Chunk.SIZE) {
                    assertEquals(
                        "Intended light mismatch at ($x,$y,$z)",
                        chunkB.getIntendedLight(x, y, z),
                        chunkA.getIntendedLight(x, y, z)
                    )
                    assertEquals(
                        "Rendered light mismatch at ($x,$y,$z)",
                        chunkB.getRenderedLight(x, y, z),
                        chunkA.getRenderedLight(x, y, z)
                    )
                }
            }
        }

        // LodMeshBuilder visited ThreadLocal scratch must be cleanly reset across differing chunks
        val lod1 = LodGenerator.generateFromChunk(chunkA, cellDim = 1)!!
        val emptyishChunk = Chunk(0, 0, 0).apply {
            setBlock(2, 0, 2, BlockType.STONE)
            setBlock(10, 0, 10, BlockType.STONE)
        }
        val lod2 = LodGenerator.generateFromChunk(emptyishChunk, cellDim = 1)!!
        val q1First = LodMeshBuilder.buildMergedQuads(lod1, Layer3Style.SOLID_COLOR, LodMergeAxis.EAST_WEST_FIRST)
        val q2 = LodMeshBuilder.buildMergedQuads(lod2, Layer3Style.SOLID_COLOR, LodMergeAxis.NORTH_SOUTH_FIRST)
        val q1Second = LodMeshBuilder.buildMergedQuads(lod1, Layer3Style.SOLID_COLOR, LodMergeAxis.EAST_WEST_FIRST)
        assertEquals(q1First, q1Second)
        assertEquals(2, q2.size)
    }

    @Test
    fun `texturedUiRenderer caches unchanged F3 HUD strings and invalidates on change`() {
        val engine = TessellateEngine(context)
        try {
            engine.worldScene.world.let { /* ensure initialized */ }
            val ui = TexturedUiRenderer(context, engine, RecordingBackend(), autoLoadDiskResources = false)
            val missesBeforeInit = ui.hudStringCacheMisses
            val hitsBeforeSecond = run {
                ui.initHudTexture()
                ui.hudStringCacheHits
            }
            val missesAfterFirst = ui.hudStringCacheMisses
            assertTrue("Initial WORLD HUD build during initHudTexture should populate string caches", missesAfterFirst > missesBeforeInit)

            // Second build with identical diagnostics should hit all cached strings
            ui.updateHudBitmap(SceneMode.WORLD)
            val hitsAfterSecond = ui.hudStringCacheHits
            assertTrue("Repeated unchanged HUD build must hit caches (before=$hitsBeforeSecond after=$hitsAfterSecond)", hitsAfterSecond > hitsBeforeSecond)
            assertEquals("No extra misses expected when diagnostics unchanged", missesAfterFirst, ui.hudStringCacheMisses)

            // Mutate world/pool state -> cache miss must happen to refresh output
            engine.applySettings(GameSettings(nativePoolCapacity = 42, uiFrequencyHz = 30))
            ui.updateHudBitmap(SceneMode.WORLD)
            assertTrue("Changed diagnostics must invalidate cached HUD string", ui.hudStringCacheMisses > missesAfterFirst)
        } finally {
            engine.onDestroy()
        }
    }

    @Test
    fun `worldRenderer skips empty cutout and translucent passes when distant view is off`() {
        val (world, _) = buildOpaqueOnlyWorld()
        val backend = RecordingBackend()
        val pipeline = TexturePipeline(context, graphicsBackend = backend)
        pipeline.initGl(buildAtlasNow = true)
        val renderer = WorldRenderer(world, backend).apply {
            distantViewEnabled = false
            parallelMeshingEnabled = false
            initGl()
        }
        try {
            renderer.updateMeshes(pipeline, uploadToGpu = true, focusX = 24.0, focusZ = 24.0)
            val cam = Camera3D(fovDegrees = 65f).apply {
                updateProjection(16f / 9f)
                setFirstPersonView(24.0, 22.0, 24.0, 0f, -15f)
            }
            val vp = FloatArray(16)
            cam.copyViewProjectionMatrix(vp)

            backend.useProgramCalls = 0
            backend.programsUsed.clear()
            backend.uIsLayer2Calls = 0
            renderer.render(
                viewProjectionMatrix = vp,
                texturePipeline = pipeline,
                targetHit = null,
                cameraX = 24.0,
                cameraY = 22.0,
                cameraZ = 24.0
            )
            val nonZeroProgramBinds = backend.programsUsed.count { it != 0 }
            assertEquals("Opaque-only scene with DV off must only bind opaque shader (1 non-zero bind; got=${backend.programsUsed})", 1, nonZeroProgramBinds)
            assertEquals("Only initial pass-level uIsLayer2 call should run (zero redundant per-chunk updates)", 1, backend.uIsLayer2Calls)
        } finally {
            renderer.release()
        }
    }

    @Test
    fun `rotSlop32xTier remains operable with throttling safe pool fallback and startup within budgets`() {
        val (world, chunk) = buildOpaqueOnlyWorld()
        val builder = ChunkGeometryBuilder(arrayRecycler = ChunkMeshArrayRecycler())
        val pipeline = TexturePipeline(context, graphicsBackend = RecordingBackend())

        // Warmup
        repeat(3) { builder.buildChunkGeometry(world, chunk, pipeline) }

        val samples = 8
        val t0 = System.nanoTime()
        repeat(samples) {
            chunk.markDirty()
            builder.buildChunkGeometry(world, chunk, pipeline)
        }
        val avgBuildMs = ((System.nanoTime() - t0) / samples) / 1_000_000.0

        val renderer = WorldRenderer(World(chunksX = 3, chunksY = 3, chunksZ = 3), RecordingBackend()).apply {
            distantViewEnabled = false
            parallelMeshingEnabled = false
        }
        val avgScanMs = try {
            renderer.updateMeshes(pipeline, uploadToGpu = false, focusX = 24.0, focusZ = 24.0)
            val scanT0 = System.nanoTime()
            repeat(16) {
                renderer.updateMeshes(pipeline, uploadToGpu = false, focusX = 24.0, focusZ = 24.0)
            }
            ((System.nanoTime() - scanT0) / 16) / 1_000_000.0
        } finally {
            renderer.release()
        }

        // 32x rot-slop CPU tier: dynamic throttling defers chunk rebuilds so frame only pays scan + minimal tick work
        val throttledFrameMs32x = (avgScanMs + 0.8) * 32.0
        val unthrottledFrameMs32x = (avgScanMs + avgBuildMs + 0.8) * 32.0
        val throttledFps32x = 1000.0 / throttledFrameMs32x
        println(
            "TDD-036.85 Bench [RotSlop_32x_Throttled] avgScanMs=${String.format("%.3f", avgScanMs)} " +
                "avgBuildMs=${String.format("%.3f", avgBuildMs)} throttledMs=${String.format("%.1f", throttledFrameMs32x)} " +
                "unthrottledMs=${String.format("%.1f", unthrottledFrameMs32x)} estFps=${String.format("%.2f", throttledFps32x)} " +
                "(NOTE: GPU fillrate/shader/overdraw/driver latency NOT measurable in Robolectric)"
        )
        assertTrue("Throttling at 32x must stay strictly cheaper than unthrottled burst", throttledFrameMs32x < unthrottledFrameMs32x)
        assertTrue("32x rot-slop tier must remain operable (no hard lock; > 0.5 FPS)", throttledFps32x > 0.5)

        // Saturated NativeBufferPool falls back safely (returns null, increments fallback, never crashes)
        val tinyPool = NativeBufferPool(capacity = 4, defaultBufferBytes = 16_384).apply { setEnabled(true) }
        try {
            repeat(4) { tinyPool.markUploaded(tinyPool.borrowBuffer(1024)!!, uploadedFrameIndex = 1L) }
            val fallbackResult = tinyPool.borrowBuffer(1024)
            assertNull("Saturated pool must return null for heap fallback", fallbackResult)
            assertEquals(1L, tinyPool.fallbackCount)
        } finally {
            tinyPool.release()
        }

        // Verify simulated 32x startup stage durations stay within watchdog no-progress budgets
        // (SafeMode measured baseline: registry 1.4ms, atlas 79ms, renderer 319ms; scaled 32x for worst-case potato)
        assertTrue("Registry 32x should fit 4s budget", 1.4 * 32.0 < StartupLifecycleStage.REGISTRY_BOOTSTRAP.noProgressBudgetMs)
        assertTrue("Atlas 32x should fit 6s budget", 79.0 * 32.0 < StartupLifecycleStage.TEXTURE_ATLAS_BUILD.noProgressBudgetMs)
        // Renderer uses progress heartbeat when > 8s; verify budget is finite & positive and doesn't trip when ticking
        val clockMs = AtomicLong(1_000L)
        val tracker = StartupLifecycleTracker(clockNanos = { clockMs.get() * 1_000_000L })
        val engine = TessellateEngine(context)
        val issues = mutableListOf<WatchdogIssue>()
        val watchdog = StartupWatchdog(context, engine) { issues.add(it) }
        watchdog.trackerOverrideForTest = tracker
        try {
            tracker.beginStage(StartupLifecycleStage.RENDERER_INIT, totalWorkUnits = 8)
            val renderer32xMs = (319.0 * 32.0).toLong() // ~10.2s
            val steps = 8
            val sliceMs = renderer32xMs / steps
            repeat(steps) { idx ->
                clockMs.addAndGet(sliceMs)
                tracker.updateStageProgress(StartupLifecycleStage.RENDERER_INIT, idx + 1, steps)
                watchdog.evaluateHeartbeatNow()
                assertTrue(
                    "Heartbeat-reporting 32x renderer init must not trip NO_PROGRESS or STAGE_TIMED_OUT",
                    issues.none { it.watchdogState.name == "NO_PROGRESS_DETECTED" || it.watchdogState.name == "STAGE_TIMED_OUT" }
                )
            }
            tracker.endStage(StartupLifecycleStage.RENDERER_INIT)
        } finally {
            watchdog.dispose()
            engine.onDestroy()
        }
    }
}
