package com.nitrous.tessellate

import android.content.Context
import android.os.SystemClock
import android.view.MotionEvent
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.core.AppState
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.graphics.GraphicsBackend
import com.nitrous.tessellate.optimization.HiZDepthPyramid
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.settings.GameSettings
import com.nitrous.tessellate.settings.SettingsManager
import com.nitrous.tessellate.ui.DebugHudLineProvider
import com.nitrous.tessellate.ui.HudColumn
import com.nitrous.tessellate.ui.HudLine
import com.nitrous.tessellate.world.BlockType
import com.nitrous.tessellate.world.DistantLodRenderer
import com.nitrous.tessellate.world.DistantViewDistances
import com.nitrous.tessellate.world.LodRegenerationQueue
import com.nitrous.tessellate.world.NativeBufferPool
import com.nitrous.tessellate.world.SkyFogState
import com.nitrous.tessellate.world.World
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd0359SuiteTest {

    private fun createNoOpBackend(rejectClipDistanceExtension: Boolean = false): GraphicsBackend =
        object : GraphicsBackend {
            private var nextId = 1
            override fun initialize() {}
            override fun clear(r: Float, g: Float, b: Float, a: Float) {}
            override fun createVertexArray(): Int = nextId++
            override fun bindVertexArray(handle: Int) {}
            override fun deleteVertexArray(handle: Int) {}
            override fun createBuffer(): Int = nextId++
            override fun bindBuffer(target: Int, handle: Int) {}
            override fun allocateBuffer(target: Int, sizeBytes: Int, usage: Int) {}
            override fun uploadBuffer(target: Int, data: java.nio.Buffer, usage: Int) {}
            override fun uploadBufferSubData(target: Int, offsetBytes: Int, data: java.nio.Buffer) {}
            override fun deleteBuffer(handle: Int) {}
            override fun enableVertexAttribArray(index: Int) {}
            override fun vertexAttribPointer(index: Int, size: Int, type: Int, normalized: Boolean, stride: Int, offset: Int) {}
            override fun vertexAttribIPointer(index: Int, size: Int, type: Int, stride: Int, offset: Int) {}
            override fun vertexAttribDivisor(index: Int, divisor: Int) {}
            override fun drawArrays(mode: Int, first: Int, count: Int) {}
            override fun drawElements(mode: Int, count: Int, type: Int, offset: Int) {}
            override fun drawElementsInstanced(mode: Int, count: Int, type: Int, offset: Int, instanceCount: Int) {}
            override fun createProgram(vertexSource: String, fragmentSource: String): Int {
                if (rejectClipDistanceExtension && vertexSource.contains("GL_EXT_clip_cull_distance")) {
                    return 0
                }
                return nextId++
            }
            override fun deleteProgram(program: Int) {}
            override fun useProgram(program: Int) {}
            override fun getUniformLocation(program: Int, name: String): Int = 0
            override fun setUniform1i(location: Int, value: Int) {}
            override fun setUniform1f(location: Int, value: Float) {}
            override fun setUniform3f(location: Int, x: Float, y: Float, z: Float) {}
            override fun setUniform4f(location: Int, x: Float, y: Float, z: Float, w: Float) {}
            override fun setUniform4fv(location: Int, count: Int, values: FloatArray, offset: Int) {}
            override fun setUniformMatrix4(location: Int, matrix: FloatArray) {}
            override fun createTexture(): Int = nextId++
            override fun deleteTexture(handle: Int) {}
            override fun activeTexture(textureUnit: Int) {}
            override fun bindTexture(target: Int, handle: Int) {}
            override fun setTextureParameteri(target: Int, pname: Int, param: Int) {}
            override fun uploadTexture2D(target: Int, level: Int, internalFormat: Int, width: Int, height: Int, border: Int, format: Int, type: Int, pixels: java.nio.Buffer?) {}
            override fun uploadTextureSubImage2D(target: Int, level: Int, xOffset: Int, yOffset: Int, width: Int, height: Int, format: Int, type: Int, pixels: java.nio.Buffer) {}
            override fun setDepthTest(enabled: Boolean) {}
            override fun setDepthFunc(func: Int) {}
            override fun setCullFace(enabled: Boolean) {}
            override fun setFrontFace(mode: Int) {}
            override fun setCullFaceMode(mode: Int) {}
            override fun setBlending(enabled: Boolean) {}
        }

    // -------------------------------------------------------------------------
    // §3 Settings Read Fix: bounded 32 retries -> log + defaults + continue
    // -------------------------------------------------------------------------

    @Test
    fun settingsRead_retriesUpTo32OnExceptionThenDefaultsAndContinues() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val manager = SettingsManager(ctx)
        var calls = 0
        manager.testDiskReadOverride = {
            calls++
            throw IOException("simulated disk hang #$calls")
        }
        try {
            val outcome = manager.loadSettingsWithOutcomeBlocking()
            assertEquals(SettingsManager.MAX_SETTINGS_READ_RETRIES + 1, calls)
            assertEquals(SettingsManager.MAX_SETTINGS_READ_RETRIES, manager.lastReadRetryCount)
            assertEquals(SettingsManager.SettingsLoadSource.DEFAULTS, outcome.source)
            assertEquals(GameSettings(), outcome.settings)
        } finally {
            manager.testDiskReadOverride = null
        }
    }

    @Test
    fun settingsRead_recoversImmediatelyWhenTransientErrorClearsOnRetry() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val manager = SettingsManager(ctx)
        val expected = GameSettings(renderDistance = 7, fov = 82f)
        manager.testDiskReadOverride = { attempt ->
            if (attempt < 5) throw IOException("transient #$attempt") else expected
        }
        try {
            val outcome = manager.loadSettingsWithOutcomeBlocking()
            assertEquals(5, manager.lastReadRetryCount)
            assertEquals(SettingsManager.SettingsLoadSource.PRIMARY, outcome.source)
            assertEquals(7, outcome.settings.renderDistance)
            assertEquals(82f, outcome.settings.fov, 0.01f)
        } finally {
            manager.testDiskReadOverride = null
        }
    }

    @Test
    fun settingsRead_handlesMissingParseSchemaTypeAndInvalidEnumWithoutBlocking() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val file = SettingsManager.resolveSettingsFile(ctx)
        file.parentFile?.mkdirs()
        File(file.parentFile, "${file.name}.bak").delete()

        val cases = listOf(
            "missing" to null,
            "parse_error" to "{not valid json!!!",
            "schema_mismatch" to """{"renderDistance": 99999}""",
            "type_mismatch" to """{"renderDistance": "not_a_number", "mipmapping": "maybe"}""",
            "invalid_enum" to """{"smoothLightingProfile": "hyper_mega_fake_enum", "leavesQualityMode": "bogus"}"""
        )

        val manager = SettingsManager(ctx)
        for ((name, payload) in cases) {
            if (payload == null) {
                file.delete()
            } else {
                file.writeText(payload)
            }
            val outcome = manager.loadSettingsWithOutcomeBlocking()
            assertNotNull("Outcome must be returned for case=$name", outcome.settings)
            assertTrue(
                "Retry count must be bounded <= 32 for case=$name (was ${manager.lastReadRetryCount})",
                manager.lastReadRetryCount <= SettingsManager.MAX_SETTINGS_READ_RETRIES
            )
            assertTrue(
                "renderDistance must be sanitized in range for case=$name",
                outcome.settings.renderDistance in GameSettings.RENDER_DISTANCE_RANGE
            )
            assertTrue(
                "smoothLightingProfile must be valid for case=$name",
                outcome.settings.smoothLightingProfile in GameSettings.VALID_SMOOTH_LIGHTING_PROFILES
            )
        }
        file.delete()
    }

    // -------------------------------------------------------------------------
    // §2 Hang Audit Fixes: bounded loops, bounded waits, deferred completion
    // -------------------------------------------------------------------------

    @Test
    fun hangAudit_worldLookupAndHiZPyramidTerminateCleanly() {
        val world = World(chunksX = 2, chunksY = 1, chunksZ = 2)
        try {
            assertNotNull(world.getChunk(0, 0, 0))
            assertNull(world.getChunk(999, 0, 999))
            assertTrue(world.setBlock(8, 10, 8, BlockType.STONE))
            assertEquals(BlockType.STONE, world.getBlock(8, 10, 8))
        } finally {
            world.destroy()
        }

        val pyramid = HiZDepthPyramid(baseWidth = 64, baseHeight = 32)
        assertTrue(pyramid.mipCount in 1..HiZDepthPyramid.MAX_MIP_LEVELS)
    }

    @Test
    fun hangAudit_initialSettingsDeferredCompletesOnFailureAndDestroy() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val engine = TessellateEngine(ctx, autoInitialize = false)
        assertFalse("Before init/failure deferred is incomplete", engine.initialSettingsLoadJob.isCompleted)
        engine.cleanupPartialInitialization(error = IllegalStateException("simulated failure"))
        val completed = runBlocking {
            withTimeoutOrNull(500L) {
                engine.initialSettingsLoadJob.join()
                true
            } ?: false
        }
        assertTrue("Waiters on initialSettingsLoadJob must NOT hang after startup failure", completed)
        engine.onDestroy()
    }

    @Test
    fun hangAudit_worldSaveFlushHasExplicitTimeoutBound() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dir = File(ctx.cacheDir, "tdd0359_save_bound").apply { mkdirs() }
        val saveManager = WorldSaveManager(dir)
        saveManager.syncWaitTimeoutMs = 500L
        saveManager.flushBlocking()
        assertEquals(500L, saveManager.syncWaitTimeoutMs)
        dir.deleteRecursively()
    }

    // -------------------------------------------------------------------------
    // §4 Loading-Screen-First Startup Ordering
    // -------------------------------------------------------------------------

    @Test
    fun startupOrdering_loadingScreenIsMountedBeforeWatchdogAndHeavyInit() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val events = activity.startupOrderingEvents
        val loadingIdx = events.indexOf("loading_screen_first")
        val watchdogIdx = events.indexOf("watchdog_started")
        assertTrue("loading_screen_first must be recorded: $events", loadingIdx >= 0)
        assertTrue("watchdog_started must be recorded: $events", watchdogIdx >= 0)
        assertTrue("Loading screen MUST appear before watchdog start: $events", loadingIdx < watchdogIdx)
        val heavyIdx = events.indexOf("heavy_init_started")
        if (heavyIdx >= 0) {
            assertTrue("Loading screen MUST appear before heavy init: $events", loadingIdx < heavyIdx)
        }
        assertTrue("Loading overlay must have non-empty title", activity.loadingOverlay.titleText.text.isNotBlank())
        controller.pause().stop().destroy()
    }

    // -------------------------------------------------------------------------
    // §6 Playtest Fix #1: NativeBufferPool grows past 50 to configuredCapacity
    // -------------------------------------------------------------------------

    @Test
    fun nativeBufferPool_growsPast50UpToConfiguredCapacityMax200() {
        val warnings = mutableListOf<String>()
        val pool = NativeBufferPool(capacity = 50, defaultBufferBytes = 4096, onWarning = { warnings.add(it) })
        pool.reconfigureLimits(newCapacity = 160, newBufferBytes = 16_384)
        pool.setEnabled(true)

        assertEquals(160, pool.configuredCapacity)
        assertEquals(160, pool.availableCount)

        val borrowed = (0 until 150).mapNotNull { pool.borrowBuffer(256) }
        assertEquals("Pool must allow borrowing well past legacy cap of 50", 150, borrowed.size)
        assertTrue("No exhaustion warning expected while under 160", warnings.isEmpty())

        borrowed.forEach { pool.markUploaded(it, uploadedFrameIndex = 1L) }
        assertEquals(150, pool.peakInFlightCount)

        var reclaimTicks = 0
        while (pool.floodGcTick(currentFrameIndex = 2L)) {
            reclaimTicks++
        }
        assertTrue("Watermark reclaim should drain 150 buffers faster than 1/tick (ticks=$reclaimTicks)", reclaimTicks in 1..149)
        assertEquals(160, pool.availableCount)
        assertEquals(0, pool.inFlightCount)

        pool.reconfigureLimits(newCapacity = 250, newBufferBytes = 16_384)
        assertEquals(NativeBufferPool.MAX_POOL_CAPACITY, pool.configuredCapacity)
        assertEquals(200, pool.availableCount)

        val all200 = (0 until 200).mapNotNull { pool.borrowBuffer(256) }
        assertEquals(200, all200.size)
        assertNull(pool.borrowBuffer(256))
        assertTrue(warnings.any { it.contains("0/200") })
        pool.release()
    }

    // -------------------------------------------------------------------------
    // §6 Playtest Fix #2: Distant View LOD renders & falls back on clip shader
    // -------------------------------------------------------------------------

    @Test
    fun distantLodRenderer_fallsBackWhenHwClipShaderFailsAndDrawsUnloadedChunks() {
        val fakeBackend = createNoOpBackend(rejectClipDistanceExtension = true)
        val queue = LodRegenerationQueue()
        val lodRenderer = DistantLodRenderer(fakeBackend, queue)
        lodRenderer.initGl(clipDistanceSupported = true)
        assertTrue("LOD shader must compile via discard fallback if HW clip fails", lodRenderer.isShaderReady)
        assertFalse("Fallback must disable clipDistanceEnabled", lodRenderer.usesHardwareClipDistance)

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
                zenithR = 0.2f, zenithG = 0.4f, zenithB = 0.8f,
                horizonR = 0.6f, horizonG = 0.7f, horizonB = 0.9f,
                fogStartBlocks = 64f, fogEndBlocks = 256f,
                seamFadeStartBlocks = 48f, seamFadeEndBlocks = 64f,
                fogEnabled = true
            )
            val vp = FloatArray(16).apply { this[0] = 1f; this[5] = 1f; this[10] = 1f; this[15] = 1f }

            val drawn = lodRenderer.render(
                viewProjectionMatrix = vp,
                cameraX = 8.0,
                cameraY = 6.0,
                cameraZ = 8.0,
                fogState = fog,
                layerThresholds = thresholds,
                distantViewEnabled = true,
                distantViewDistanceChunks = 16,
                loadedChunkPositions = emptySet()
            )
            assertTrue("Unloaded cached LOD chunk must draw (got $drawn)", drawn > 0)
            assertTrue("lastLodDrawCount must match drawn count", lodRenderer.lastLodDrawCount > 0)
            assertTrue("lastLodVertexCount must be > 0", lodRenderer.lastLodVertexCount > 0)
        } finally {
            lodRenderer.release()
            world.destroy()
        }
    }

    // -------------------------------------------------------------------------
    // §6 Playtest Fix #3: F3 Debug HUD passes clicks straight through
    // -------------------------------------------------------------------------

    @Test
    fun debugHud_isPassThroughUnlessLineExplicitlyInteractive() {
        val defaultLine = HudLine("fps", "FPS: 60", HudColumn.LEFT)
        assertFalse("HudLine must default to non-interactive pass-through", defaultLine.isInteractive)
        assertNull(defaultLine.onInteract)

        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val engine = TessellateEngine(ctx, autoInitialize = false)
        try {
            engine.setAppState(AppState.PLAYING)
            engine.uiRenderer.showDebugHud = true

            engine.debugHudLineRegistry.registerProvider(
                DebugHudLineProvider(
                    providerId = "passive_line",
                    ownerModId = "testmod",
                    column = HudColumn.LEFT,
                    linesSupplier = { listOf("Passive HUD Info") }
                )
            )
            assertFalse(
                "Passive F3 HUD touch must never be consumed",
                engine.uiRenderer.handleDebugHudTouch(40f, 40f)
            )

            val now = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 40f, 40f, 0)
            try {
                assertFalse(
                    "uiRenderer.onTouchEvent must let clicks in the F3 HUD region pass through",
                    engine.uiRenderer.onTouchEvent(down, engine)
                )
            } finally {
                down.recycle()
            }
        } finally {
            engine.onDestroy()
        }
    }
}
