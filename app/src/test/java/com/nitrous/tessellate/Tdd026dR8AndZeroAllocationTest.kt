package com.nitrous.tessellate

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.core.AppState
import com.nitrous.tessellate.core.FrameProfiler
import com.nitrous.tessellate.core.SceneMode
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.entity.Entity
import com.nitrous.tessellate.entity.ItemDropEntity
import com.nitrous.tessellate.math.Matrix4
import com.nitrous.tessellate.math.Vec3
import com.nitrous.tessellate.settings.GameSettings
import com.nitrous.tessellate.settings.SettingsManager
import com.nitrous.tessellate.settings.VanillaSettingsRegistrar
import com.nitrous.tessellate.ui.UiBatchRenderer
import com.nitrous.tessellate.world.BlockType
import com.nitrous.tessellate.world.World
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.luaj.vm2.Globals
import org.luaj.vm2.LoadState
import org.luaj.vm2.compiler.LuaC
import org.luaj.vm2.lib.BaseLib
import org.luaj.vm2.lib.MathLib
import org.luaj.vm2.lib.StringLib
import org.luaj.vm2.lib.TableLib
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * Acceptance tests for TDD-026D:
 * - R8 Safety Net keep rules for app, Moshi, LuaJ, and kotlinx.serialization
 * - Zero-allocation audit across raycast, entity radius queries, chunk streaming, batch pooling, and profiler
 * - Debug HUD / Coordinate / RAM telemetry throttling (once every 10 ticks or 0.5 seconds)
 * - Debug Setting "Show RAM Usage" registration, persistence, and live HUD display
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd026dR8AndZeroAllocationTest {

    @Test
    fun `proguard rules keep tessellate moshi luaj and kotlinx serialization intact`() {
        val proguardCandidates = listOf(
            File("proguard-rules.pro"),
            File("app/proguard-rules.pro")
        )
        val proguardFile = proguardCandidates.firstOrNull { it.exists() }
        assertNotNull("app/proguard-rules.pro must exist", proguardFile)

        val rulesText = proguardFile!!.readText()
        assertTrue(rulesText.contains("-keep class com.nitrous.tessellate.** { *; }"))
        assertTrue(rulesText.contains("-keep class com.squareup.moshi.** { *; }"))
        assertTrue(rulesText.contains("-keep class org.luaj.** { *; }"))
        assertTrue(rulesText.contains("-keep class kotlinx.serialization.** { *; }"))

        // Verify Moshi reflection/adapter, LuaJ VM, and kotlinx.serialization all function cleanly
        val moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
        val adapter = moshi.adapter(GameSettings::class.java)
        val roundTripped = adapter.fromJson(adapter.toJson(GameSettings(showRamUsage = true)))
        assertEquals(true, roundTripped?.showRamUsage)

        val globals = Globals().apply {
            load(BaseLib())
            load(StringLib())
            load(MathLib())
            load(TableLib())
            LoadState.install(this)
            LuaC.install(this)
        }
        val luaResult = globals.load("return 6 * 7").call()
        assertEquals(42, luaResult.toint())
    }

    @Test
    fun `world raycast reuses previousHit instance on same target and updates cleanly on new target`() {
        val world = World(chunksX = 2, chunksY = 2, chunksZ = 2)
        try {
            world.setBlock(8L, 10L, 8L, BlockType.STONE)
            world.setBlock(8L, 10L, 9L, BlockType.DIRT)

            val hit1 = world.raycast(
                originX = 8.5, originY = 10.5, originZ = 5.5,
                dirX = 0.0, dirY = 0.0, dirZ = 1.0,
                maxDistance = 6.0,
                previousHit = null
            )
            assertNotNull(hit1)
            assertEquals(BlockType.STONE, hit1!!.blockType)

            // Same targeted block & face reuses the exact same RaycastHit instance (zero allocation)
            val hit2 = world.raycast(
                originX = 8.4, originY = 10.6, originZ = 5.7,
                dirX = 0.0, dirY = 0.0, dirZ = 1.0,
                maxDistance = 6.0,
                previousHit = hit1
            )
            assertSame("Raycast on identical target block/face must reuse previousHit", hit1, hit2)

            // Moving to a different block allocates/returns updated target info
            world.setBlock(8L, 10L, 8L, BlockType.AIR)
            val hit3 = world.raycast(
                originX = 8.5, originY = 10.5, originZ = 5.5,
                dirX = 0.0, dirY = 0.0, dirZ = 1.0,
                maxDistance = 6.0,
                previousHit = hit2
            )
            assertNotNull(hit3)
            assertEquals(BlockType.DIRT, hit3!!.blockType)
            assertNotSame(hit2, hit3)
        } finally {
            world.destroy()
        }
    }

    @Test
    fun `getEntitiesInRadius reuses caller destination list and filters accurately`() {
        val world = World(chunksX = 2, chunksY = 2, chunksZ = 2)
        try {
            val nearA = ItemDropEntity(Vec3(10.0, 20.0, 10.0))
            val nearB = ItemDropEntity(Vec3(11.0, 20.0, 10.5))
            val far = ItemDropEntity(Vec3(25.0, 20.0, 10.0))
            world.spawnEntity(nearA)
            world.spawnEntity(nearB)
            world.spawnEntity(far)

            val reusableList = ArrayList<Entity>(8)
            val returned = world.getEntitiesInRadius(10.0, 20.0, 10.0, 2.5, reusableList)
            assertSame("Caller ArrayList must be reused directly", reusableList, returned)
            assertEquals(2, reusableList.size)
            assertTrue(reusableList.contains(nearA))
            assertTrue(reusableList.contains(nearB))
            assertFalse(reusableList.contains(far))

            // Second call clears and refills the exact same list instance
            world.getEntitiesInRadius(25.0, 20.0, 10.0, 1.0, reusableList)
            assertEquals(1, reusableList.size)
            assertSame(far, reusableList[0])
        } finally {
            world.destroy()
        }
    }

    @Test
    fun `fast flying across chunk boundaries streams and unloads chunks without churn or errors`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = TessellateEngine(context)
        engine.onSurfaceChanged(1280, 720)
        try {
            engine.startWorldSession(
                com.nitrous.tessellate.world.WorldSession(
                    name = "FlyPerfTest",
                    gamemode = com.nitrous.tessellate.world.GameMode.CREATIVE,
                    worldType = com.nitrous.tessellate.world.WorldType.DEFAULT,
                    seed = 4242L
                )
            )
            val scene = engine.worldScene
            val world = scene.world
            val player = scene.player
            player.isFlying = true

            kotlinx.coroutines.runBlocking {
                world.streamChunksAround(player.posX, player.posZ, forceCheck = true)?.join()
            }
            val initialChunkCount = world.getAllChunks().size
            assertTrue("Initial streamed world should have loaded chunks", initialChunkCount > 0)

            // Simulate fast creative flight across multiple chunk borders (88+ blocks)
            for (step in 1..40) {
                player.posX += 2.2
                player.posZ += 1.4
                player.updateBoundingBox()
                scene.update(0.016f)
            }
            kotlinx.coroutines.runBlocking {
                world.streamChunksAround(player.posX, player.posZ, forceCheck = true)?.join()
            }

            // Loaded chunk window should remain bounded around renderDistance rather than growing unbounded
            val maxExpectedChunks = (2 * world.renderDistance + 1) * (2 * world.renderDistance + 1) * world.chunksY
            val currentChunkCount = world.getAllChunks().size
            assertTrue(
                "Loaded chunks ($currentChunkCount) must stay bounded within render window ($maxExpectedChunks)",
                currentChunkCount in 1..maxExpectedChunks
            )
            val finalCx = kotlin.math.floor(player.posX).toLong() shr 4
            val finalCz = kotlin.math.floor(player.posZ).toLong() shr 4
            assertNotNull("Chunk under player after flight must be loaded", world.getChunk(finalCx, 0L, finalCz))
        } finally {
            engine.worldScene.destroySession()
        }
    }

    @Test
    fun `uiBatchRenderer pools BatchRecord instances across consecutive frames`() {
        val batcher = UiBatchRenderer()
        val ortho = Matrix4.create()
        Matrix4.ortho(ortho, 0f, 1280f, 720f, 0f, -1f, 1f)

        // Frame 1
        batcher.begin(ortho)
        batcher.pushSolidQuad(10f, 10f, 50f, 50f, 1f, 1f, 1f, 1f)
        batcher.pushTexturedQuad(7, 20f, 20f, 32f, 32f, 0f, 0f, 1f, 1f, 1f, 1f, 1f, 1f, hslShiftX = 0.2f)
        batcher.endFrame()
        assertEquals(2, batcher.lastFrameBatches.size)
        val pooledRecord0 = batcher.lastFrameBatches[0]
        val pooledRecord1 = batcher.lastFrameBatches[1]

        // Frame 2 reuses the exact same BatchRecord instances from the pool
        batcher.begin(ortho)
        batcher.pushSolidQuad(15f, 15f, 40f, 40f, 0.5f, 0.5f, 0.5f, 1f)
        batcher.pushTexturedQuad(9, 30f, 30f, 16f, 16f, 0f, 0f, 1f, 1f, 1f, 1f, 1f, 1f, hslShiftX = 0.4f)
        batcher.endFrame()
        assertEquals(2, batcher.lastFrameBatches.size)
        assertSame("BatchRecord[0] must be reused from pool", pooledRecord0, batcher.lastFrameBatches[0])
        assertSame("BatchRecord[1] must be reused from pool", pooledRecord1, batcher.lastFrameBatches[1])
    }

    @Test
    fun `hud telemetry updates only once every 10 ticks or 500ms`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = TessellateEngine(context)
        engine.onSurfaceChanged(1280, 720)
        try {
            val ui = engine.uiRenderer
            ui.showCoordinates = true
            ui.showRamUsage = true
            ui.showDebugHud = false

            val player = engine.worldScene.player
            player.posX = 12.0
            player.posY = 64.0
            player.posZ = -8.0

            val t0 = 10_000L
            // Initial refresh triggers update #1
            assertTrue(ui.refreshThrottledHudTelemetry(force = false, nowMs = t0, sceneMode = SceneMode.WORLD))
            assertEquals(1, ui.hudTelemetryUpdateCount)
            assertEquals("XYZ: 12.0, 64.0, -8.0", ui.cachedCoordText)

            // Move player; ticks 1..9 within < 500ms must NOT regenerate HUD telemetry strings
            player.posX = 99.5
            for (tick in 1..9) {
                val updated = ui.refreshThrottledHudTelemetry(
                    force = false,
                    nowMs = t0 + tick * 16L,
                    sceneMode = SceneMode.WORLD
                )
                assertFalse("Tick $tick (<10 ticks & <500ms) must be throttled", updated)
                assertEquals(1, ui.hudTelemetryUpdateCount)
                assertEquals("XYZ: 12.0, 64.0, -8.0", ui.cachedCoordText)
            }

            // Tick 10 (even at only 160ms elapsed) triggers refresh #2
            assertTrue(ui.refreshThrottledHudTelemetry(force = false, nowMs = t0 + 160L, sceneMode = SceneMode.WORLD))
            assertEquals(2, ui.hudTelemetryUpdateCount)
            assertEquals("XYZ: 99.5, 64.0, -8.0", ui.cachedCoordText)

            // Elapsed >= 500ms triggers refresh #3 even before 10 ticks
            player.posX = 144.2
            assertFalse(ui.refreshThrottledHudTelemetry(force = false, nowMs = t0 + 176L, sceneMode = SceneMode.WORLD))
            assertTrue(ui.refreshThrottledHudTelemetry(force = false, nowMs = t0 + 660L, sceneMode = SceneMode.WORLD))
            assertEquals(3, ui.hudTelemetryUpdateCount)
            assertEquals("XYZ: 144.2, 64.0, -8.0", ui.cachedCoordText)
        } finally {
            engine.worldScene.destroySession()
        }
    }

    @Test
    fun `show ram usage debug setting defaults false appears in debug options UI formats RAM and persists`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        SettingsManager.resolveSettingsFile(context).delete()
        val engine = TessellateEngine(context)
        val loadDeadline = System.currentTimeMillis() + 5000L
        while (!engine.initialSettingsLoadJob.isCompleted && System.currentTimeMillis() < loadDeadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
        engine.onSurfaceChanged(1920, 1080)

        try {
            assertFalse(engine.currentSettings.showRamUsage)
            assertFalse(engine.uiRenderer.showRamUsage)

            assertTrue(engine.settingsRegistry.setValue("tessellate:enable_debug_options", true).isValid)
            engine.setAppState(AppState.DEBUG_OPTIONS)
            val screen = engine.uiRenderer.settingsScreen
            screen.selectCategory(VanillaSettingsRegistrar.CAT_DEBUG_RENDERING)

            val ramRow = screen.getVisibleRows().firstOrNull { it.definition.id == "tessellate:debug_ram_usage" }
            assertNotNull("Show RAM Usage toggle must appear in Debug Options -> Debug Rendering", ramRow)
            assertEquals("Show RAM Usage", ramRow!!.definition.label)

            assertTrue(engine.settingsRegistry.setValue("tessellate:debug_ram_usage", true).isValid)
            assertTrue(engine.uiRenderer.showRamUsage)

            assertTrue(engine.uiRenderer.refreshThrottledHudTelemetry(force = true, sceneMode = SceneMode.WORLD))
            assertTrue(
                "Cached RAM string must report Heap & Native MB telemetry, got '${engine.uiRenderer.cachedRamText}'",
                Regex("""^RAM: \d+/\d+ MB \| Native: \d+ MB$""").matches(engine.uiRenderer.cachedRamText)
            )

            // Wait for save job and verify persistence across SettingsManager reload
            engine.settingsManager.lastSaveJob?.let { job ->
                val deadline = System.currentTimeMillis() + 5000L
                while (!job.isCompleted && System.currentTimeMillis() < deadline) {
                    shadowOf(Looper.getMainLooper()).idle()
                    Thread.sleep(5)
                }
            }

            val reloaded = SettingsManager(context).loadSettingsBlocking()
            assertTrue(reloaded.showRamUsage)
        } finally {
            engine.worldScene.destroySession()
            SettingsManager.resolveSettingsFile(context).delete()
        }
    }

    @Test
    fun `frame profiler appends compact HUD summary into reusable StringBuilder`() {
        val profiler = FrameProfiler(enabled = true)
        profiler.recordUpdateStage(
            chunkGenMs = 1.25f,
            entityUpdateMs = 0.50f,
            lightingMs = 0.30f,
            tickedEntities = 4,
            sleepingEntities = 12
        )
        profiler.recordRenderStage(
            meshBuildMs = 2.10f,
            renderMs = 3.45f,
            visibleChunks = 18,
            culledChunks = 40
        )

        val sb = StringBuilder(96)
        profiler.appendCompactHudSummary(sb)
        val first = sb.toString()
        assertEquals("nanoTime: Gen=1.25 Ent=0.50(4/12) L=0.30 M=2.10 R=3.45 ms", first)
        assertEquals(first, profiler.formatCompactHudSummary())
    }
}
