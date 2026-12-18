// Total tests in this file: 8
package com.nitrous.tessellate

import android.content.Context
import android.os.SystemClock
import android.view.MotionEvent
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.core.AppState
import com.nitrous.tessellate.core.SceneMode
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.entity.Entity
import com.nitrous.tessellate.entity.ItemDropEntity
import com.nitrous.tessellate.math.Vec3
import com.nitrous.tessellate.settings.GameSettings
import com.nitrous.tessellate.settings.SettingsManager
import com.nitrous.tessellate.settings.VanillaSettingsRegistrar
import com.nitrous.tessellate.world.AtlasTileResolver
import com.nitrous.tessellate.world.BlockType
import com.nitrous.tessellate.world.ChunkGeometryBuilder
import com.nitrous.tessellate.world.GameMode
import com.nitrous.tessellate.world.ParallelChunkMesher
import com.nitrous.tessellate.world.World
import com.nitrous.tessellate.world.WorldSession
import com.nitrous.tessellate.world.WorldType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Regression test suite for release-build crashes in:
 * - Concurrent entity spawning & world entity ticks
 * - Scene mode transition, hotbar slot snapshot transition (9 -> 6), and camera orbit
 * - Void-falling ItemDropEntity termination without unbounded block-Y iteration
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReleaseCrashRegressionTest {

    @Test
    fun `concurrent spawn commands and world entity ticks never throw`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = TessellateEngine(context)
        engine.setAppState(AppState.PLAYING)
        engine.switchSceneMode(SceneMode.WORLD)
        engine.onSurfaceChanged(1920, 1080)

        val failure = AtomicReference<Throwable?>(null)
        val scratch = ArrayList<Entity>()

        val uiThread = Thread {
            try {
                repeat(120) {
                    engine.worldScene.spawnDebugItemDrop(engine.camera)
                    if (it % 10 == 0) {
                        engine.executeCommand("/spawn item_drop")
                    }
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }

        val glThread = Thread {
            try {
                repeat(120) {
                    engine.worldScene.update(0.016f)
                    engine.worldScene.world.copyEntitiesTo(scratch)
                    for (e in scratch) {
                        assertTrue(e.position.y.isFinite())
                    }
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }

        uiThread.start()
        glThread.start()
        uiThread.join()
        glThread.join()

        assertNull("Concurrent spawn-drop must not throw: ${failure.get()}", failure.get())
        assertTrue(engine.worldScene.world.entities.isNotEmpty())
    }

    @Test
    fun `concurrent orbit mode toggles and renderUi never mismatch hotbar slots or crash`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = TessellateEngine(context)
        engine.onSurfaceChanged(1920, 1080)
        engine.setAppState(AppState.PLAYING)
        engine.switchSceneMode(SceneMode.WORLD)
        assertEquals(9, engine.uiRenderer.getHotbarSlotRects().size)

        val failure = AtomicReference<Throwable?>(null)
        val vpCopy = FloatArray(16)

        val uiThread = Thread {
            try {
                repeat(150) { i ->
                    val next = if (i % 2 == 0) SceneMode.SHOWCASE else SceneMode.WORLD
                    engine.switchSceneMode(next)
                    if (next == SceneMode.SHOWCASE) {
                        engine.camera.orbit(2.5f, -3.5f)
                        engine.camera.zoom(-0.2f)
                    }
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }

        val glThread = Thread {
            try {
                repeat(150) {
                    val (mode, slots) = engine.snapshotModeAndHotbarSlots()
                    if (mode == SceneMode.SHOWCASE) {
                        assertEquals("Showcase slots must equal 6", 6, slots.size)
                    } else {
                        assertEquals("World slots must equal 9", 9, slots.size)
                    }
                    engine.camera.copyViewProjectionMatrix(vpCopy)
                    engine.uiRenderer.renderUi(engine, mode, AppState.PLAYING)
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }

        uiThread.start()
        glThread.start()
        uiThread.join()
        glThread.join()

        assertNull("Concurrent orbit mode transition must not throw: ${failure.get()}", failure.get())

        // Verify final deterministic transition to Orbit (SHOWCASE) mode
        engine.switchSceneMode(SceneMode.SHOWCASE)
        assertEquals(SceneMode.SHOWCASE, engine.currentSceneMode)
        assertEquals(6, engine.uiRenderer.getHotbarSlotRects().size)
        assertFalse(engine.camera.isFirstPerson)
    }

    @Test
    fun `item drop falling into void despawns cleanly without unbounded collision loop`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = TessellateEngine(context)
        val world = engine.worldScene.world
        world.clearEntities()

        val drop = ItemDropEntity(Vec3(-5.0, -65.0, -5.0))
        world.spawnEntity(drop)
        world.tickEntities(0.05f)

        assertTrue(drop.isRemoved)
        assertTrue(world.entities.isEmpty())
    }

    @Test
    fun `concurrent world session start quit and draw frame loop never throws`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = TessellateEngine(context)
        engine.onSurfaceChanged(1280, 720)
        val failure = AtomicReference<Throwable?>(null)

        val uiThread = Thread {
            try {
                repeat(12) { idx ->
                    engine.startWorldSession(
                        WorldSession("Session_$idx", GameMode.SURVIVAL, WorldType.DEFAULT, 100L + idx)
                    )
                    Thread.sleep(4)
                    engine.applySettings(GameSettings(renderDistance = 2 + (idx % 3)))
                    Thread.sleep(4)
                    engine.saveAndQuitToWorldSelect()
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }

        val glThread = Thread {
            try {
                repeat(120) {
                    engine.onDrawFrame()
                    engine.worldScene.worldRenderer.computeVisibleChunks(
                        engine.camera.viewProjectionMatrix,
                        engine.camera.eyeX,
                        engine.camera.eyeY,
                        engine.camera.eyeZ
                    )
                    Thread.sleep(2)
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }

        uiThread.start()
        glThread.start()
        uiThread.join()
        glThread.join()
        engine.worldScene.destroySession()

        assertNull("Concurrent world session transitions + draw loop must not throw: ${failure.get()}", failure.get())
    }

    @Test
    fun `volatile parallel options default to false, appear in debug options UI, and persist safely`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        SettingsManager.resolveSettingsFile(context).delete()
        val engine = TessellateEngine(context)
        run {
            val deadline = System.currentTimeMillis() + 5000L
            while (!engine.initialSettingsLoadJob.isCompleted && System.currentTimeMillis() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            shadowOf(Looper.getMainLooper()).idle()
        }
        engine.onSurfaceChanged(1920, 1080)
        try {
            assertFalse("parallelChunkMeshing must default to false", engine.currentSettings.parallelChunkMeshing)
            assertFalse("asyncMeshPrebuild must default to false", engine.currentSettings.asyncMeshPrebuild)
            assertFalse(engine.worldScene.worldRenderer.parallelMeshingEnabled)
            assertFalse(engine.worldScene.asyncMeshPrebuildEnabled)

            assertTrue(engine.settingsRegistry.setValue("tessellate:enable_debug_options", true).isValid)
            engine.setAppState(AppState.DEBUG_OPTIONS)
            val screen = engine.uiRenderer.settingsScreen
            screen.selectCategory(VanillaSettingsRegistrar.CAT_DEBUG_RENDERING)

            val visibleIds = screen.getVisibleRows().map { it.definition.id }
            assertTrue(visibleIds.contains("tessellate:debug_parallel_meshing"))
            assertTrue(visibleIds.contains("tessellate:debug_async_mesh_prebuild"))

            assertTrue(engine.settingsRegistry.setValue("tessellate:debug_parallel_meshing", true).isValid)
            assertTrue(engine.settingsRegistry.setValue("tessellate:debug_async_mesh_prebuild", true).isValid)
            assertTrue(engine.worldScene.worldRenderer.parallelMeshingEnabled)
            assertTrue(engine.worldScene.asyncMeshPrebuildEnabled)

            engine.settingsManager.lastSaveJob?.let { job ->
                val deadline = System.currentTimeMillis() + 5000L
                while (!job.isCompleted && System.currentTimeMillis() < deadline) {
                    shadowOf(Looper.getMainLooper()).idle()
                    Thread.sleep(5)
                }
            }

            val reloaded = SettingsManager(context).loadSettingsBlocking()
            assertTrue(reloaded.parallelChunkMeshing)
            assertTrue(reloaded.asyncMeshPrebuild)
        } finally {
            engine.worldScene.destroySession()
            SettingsManager.resolveSettingsFile(context).delete()
        }
    }

    @Test
    fun `parallel chunk mesher isolates worker errors and preserves dirty state across concurrent edits`() {
        val world = World(chunksX = 1, chunksY = 1, chunksZ = 1)
        val chunk = world.getChunk(0, 0, 0)!!
        chunk.setBlock(3, 3, 3, BlockType.STONE)
        chunk.markDirty()

        // 1. Failing tile resolver must not crash background worker threads
        val mesher = ParallelChunkMesher()
        try {
            val throwingResolver = AtlasTileResolver { throw IllegalStateException("Simulated missing atlas tile") }
            assertTrue(mesher.submitDirtyChunk(chunk, world, throwingResolver, forceRebuild = true))
            Thread.sleep(150)
            assertNull("Failing build must not push corrupted mesh output", mesher.pollCompletedMesh())
        } finally {
            mesher.shutdown()
        }

        // 2. Concurrent edit during geometry build keeps needsMeshRebuild = true via meshDirtyEpoch
        val builder = ChunkGeometryBuilder()
        val mutatingResolver = AtlasTileResolver { _ ->
            chunk.setBlock(4, 4, 4, BlockType.DIRT)
            0
        }
        val output = builder.buildChunkGeometry(world, chunk, mutatingResolver)
        assertTrue("Chunk dirtied mid-build must remain marked dirty", chunk.needsMeshRebuild)
        assertTrue(chunk.meshDirtyEpoch > output.dirtyEpoch)
    }

    private fun tapScreenAt(engine: TessellateEngine, x: Float, y: Float, t0: Long) {
        val down = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(t0, t0 + 16, MotionEvent.ACTION_UP, x, y, 0)
        try {
            engine.onTouchEvent(down)
            engine.onTouchEvent(up)
        } finally {
            down.recycle()
            up.recycle()
        }
    }

    @Test
    fun `save and exit immediately navigating to debug settings never crashes under active render loop`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        SettingsManager.resolveSettingsFile(context).delete()
        val engine = TessellateEngine(context)
        run {
            val deadline = System.currentTimeMillis() + 5000L
            while (!engine.initialSettingsLoadJob.isCompleted && System.currentTimeMillis() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            shadowOf(Looper.getMainLooper()).idle()
        }
        engine.onSurfaceChanged(1920, 1080)

        val failure = AtomicReference<Throwable?>(null)
        val stopGlThread = AtomicBoolean(false)

        val glThread = Thread {
            try {
                while (!stopGlThread.get()) {
                    engine.onDrawFrame()
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }
        glThread.start()

        try {
            repeat(6) { cycle ->
                if (cycle % 2 == 0) {
                    engine.onSurfaceChanged(1920, 1080)
                } else {
                    engine.onSurfaceChanged(1280, 720)
                }
                val now = SystemClock.uptimeMillis() + cycle * 1000L
                engine.startWorldSession(
                    WorldSession("DebugCrash_$cycle", GameMode.SURVIVAL, WorldType.DEFAULT, 500L + cycle)
                )
                engine.setPaused(true)
                assertEquals(AppState.PLAYING, engine.currentAppState)
                assertTrue(engine.isPaused)

                // Tap Save and Quit from Pause overlay, then immediately race into Debug Settings
                val saveQuitBtn = engine.uiRenderer.pauseScreen.saveAndQuitButton
                tapScreenAt(engine, saveQuitBtn.rect.centerX(), saveQuitBtn.rect.centerY(), now)
                run {
                    val deadline = System.currentTimeMillis() + 5000L
                    while (engine.currentAppState != AppState.WORLD_SELECT && System.currentTimeMillis() < deadline) {
                        shadowOf(Looper.getMainLooper()).idle()
                        Thread.sleep(5)
                    }
                    shadowOf(Looper.getMainLooper()).idle()
                }
                assertEquals(AppState.WORLD_SELECT, engine.currentAppState)

                val wsBackBtn = engine.uiRenderer.worldSelectScreen.backButton
                tapScreenAt(engine, wsBackBtn.rect.centerX(), wsBackBtn.rect.centerY(), now + 20)
                assertEquals(AppState.MENU, engine.currentAppState)

                val menuSettingsBtn = engine.uiRenderer.settingsButton
                tapScreenAt(engine, menuSettingsBtn.rect.centerX(), menuSettingsBtn.rect.centerY(), now + 40)
                assertEquals(AppState.SETTINGS, engine.currentAppState)

                val screen = engine.uiRenderer.settingsScreen
                val generalTab = screen.getInteractiveButtons().first { it.actionKey == "cat:general" }
                tapScreenAt(engine, generalTab.rect.centerX(), generalTab.rect.centerY(), now + 60)

                if (!engine.currentSettings.enableDebugOptions) {
                    val enableRow = screen.getVisibleRows().first { it.definition.id == "tessellate:enable_debug_options" }
                    val toggleBtn = enableRow.actionButton!!
                    tapScreenAt(engine, toggleBtn.rect.centerX(), toggleBtn.rect.centerY(), now + 80)
                    assertTrue(engine.currentSettings.enableDebugOptions)
                }

                val openDebugRow = screen.getVisibleRows().first { it.definition.id == "tessellate:open_debug_options" }
                val openDebugBtn = openDebugRow.actionButton!!
                tapScreenAt(engine, openDebugBtn.rect.centerX(), openDebugBtn.rect.centerY(), now + 100)
                assertEquals(AppState.DEBUG_OPTIONS, engine.currentAppState)

                // Exercise Debug Options categories, toggles, confirmations, and back navigation
                screen.selectCategory(VanillaSettingsRegistrar.CAT_DEBUG_RENDERING)
                val hitboxBtn = screen.getVisibleRows()
                    .first { it.definition.id == "tessellate:debug_hitboxes" }
                    .actionButton!!
                tapScreenAt(engine, hitboxBtn.rect.centerX(), hitboxBtn.rect.centerY(), now + 120)

                screen.selectCategory(VanillaSettingsRegistrar.CAT_PLAYER_CHEATS)
                val flyBtn = screen.getVisibleRows()
                    .first { it.definition.id == "tessellate:debug_flight" }
                    .actionButton!!
                tapScreenAt(engine, flyBtn.rect.centerX(), flyBtn.rect.centerY(), now + 140)

                screen.selectCategory(VanillaSettingsRegistrar.CAT_DEBUG_ACTIONS)
                val dirtBtn = screen.getVisibleRows()
                    .first { it.definition.id == "tessellate:debug_give_dirt" }
                    .actionButton!!
                tapScreenAt(engine, dirtBtn.rect.centerX(), dirtBtn.rect.centerY(), now + 160)

                val vaporizeBtn = screen.getVisibleRows()
                    .first { it.definition.id == "tessellate:debug_vaporize_chunk" }
                    .actionButton!!
                tapScreenAt(engine, vaporizeBtn.rect.centerX(), vaporizeBtn.rect.centerY(), now + 180)
                val cancelBtn = screen.getInteractiveButtons().first { it.actionKey == "confirm_cancel" }
                tapScreenAt(engine, cancelBtn.rect.centerX(), cancelBtn.rect.centerY(), now + 200)

                val flushBtn = screen.getVisibleRows()
                    .first { it.definition.id == "tessellate:debug_flush_gpu" }
                    .actionButton!!
                tapScreenAt(engine, flushBtn.rect.centerX(), flushBtn.rect.centerY(), now + 220)

                // Navigate back to SETTINGS -> Video slider and drag it concurrently with GLThread rendering
                val backToSettingsBtn = screen.backButton
                tapScreenAt(engine, backToSettingsBtn.rect.centerX(), backToSettingsBtn.rect.centerY(), now + 230)
                assertEquals(AppState.SETTINGS, engine.currentAppState)

                val videoTab = screen.getInteractiveButtons().first { it.actionKey == "cat:video" }
                tapScreenAt(engine, videoTab.rect.centerX(), videoTab.rect.centerY(), now + 245)

                val fovRect = screen.fovSliderRect
                val sDown = MotionEvent.obtain(now + 260, now + 260, MotionEvent.ACTION_DOWN, fovRect.left + 10f, fovRect.centerY(), 0)
                val sMove = MotionEvent.obtain(now + 260, now + 276, MotionEvent.ACTION_MOVE, fovRect.right - 10f, fovRect.centerY(), 0)
                val sUp = MotionEvent.obtain(now + 260, now + 292, MotionEvent.ACTION_UP, fovRect.right - 10f, fovRect.centerY(), 0)
                try {
                    engine.onTouchEvent(sDown)
                    engine.onTouchEvent(sMove)
                    engine.onTouchEvent(sUp)
                } finally {
                    sDown.recycle()
                    sMove.recycle()
                    sUp.recycle()
                }
            }
        } finally {
            stopGlThread.set(true)
            glThread.join()
            engine.settingsManager.lastSaveJob?.let { job ->
                val deadline = System.currentTimeMillis() + 5000L
                while (!job.isCompleted && System.currentTimeMillis() < deadline) {
                    shadowOf(Looper.getMainLooper()).idle()
                    Thread.sleep(5)
                }
            }
            engine.worldScene.destroySession()
            SettingsManager.resolveSettingsFile(context).delete()
        }

        assertNull("Save-and-exit immediately entering debug settings must not throw: ${failure.get()}", failure.get())
    }

    @Test
    fun `stale touch up across state transition never triggers previous screen button`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = TessellateEngine(context)
        engine.onSurfaceChanged(1920, 1080)

        engine.setAppState(AppState.WORLD_SELECT)
        val backBtn = engine.uiRenderer.worldSelectScreen.backButton
        val t0 = SystemClock.uptimeMillis()

        // Begin touch DOWN on WorldSelect Back button
        val down = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, backBtn.rect.centerX(), backBtn.rect.centerY(), 0)
        val up = MotionEvent.obtain(t0, t0 + 32, MotionEvent.ACTION_UP, backBtn.rect.centerX(), backBtn.rect.centerY(), 0)
        try {
            engine.onTouchEvent(down)
            // Transition screen mid-gesture before ACTION_UP
            engine.setAppState(AppState.SETTINGS)
            engine.onTouchEvent(up)
            assertEquals("Stale ACTION_UP must not navigate away from SETTINGS", AppState.SETTINGS, engine.currentAppState)
        } finally {
            down.recycle()
            up.recycle()
            engine.worldScene.destroySession()
        }
    }
}
