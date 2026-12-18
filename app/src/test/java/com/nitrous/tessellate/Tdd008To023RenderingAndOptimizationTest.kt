// Total tests in this file: 38
package com.nitrous.tessellate

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.opengl.GLES30
import android.os.SystemClock
import android.view.MotionEvent
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.command.CommandConsole
import com.nitrous.tessellate.command.CommandRegistry
import com.nitrous.tessellate.core.AppState
import com.nitrous.tessellate.core.FrameProfiler
import com.nitrous.tessellate.core.SceneMode
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.entity.EntityRenderer
import com.nitrous.tessellate.entity.ItemDropEntity
import com.nitrous.tessellate.graphics.Camera3D
import com.nitrous.tessellate.graphics.Frustum
import com.nitrous.tessellate.graphics.GraphicsBackend
import com.nitrous.tessellate.input.TouchInputController
import com.nitrous.tessellate.item.ItemRegistry
import com.nitrous.tessellate.math.AABB
import com.nitrous.tessellate.math.Matrix4
import com.nitrous.tessellate.math.Vec3
import com.nitrous.tessellate.player.Player
import com.nitrous.tessellate.registry.AndroidRegistryBootstrap
import com.nitrous.tessellate.save.EntityPersistenceRegistry
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.scene.WorldScene
import com.nitrous.tessellate.settings.GameSettings
import com.nitrous.tessellate.settings.SettingsManager
import com.nitrous.tessellate.settings.VanillaSettingsRegistrar
import com.nitrous.tessellate.texture.TextureConstants
import com.nitrous.tessellate.texture.TextureFilterMode
import com.nitrous.tessellate.texture.TexturePipeline
import com.nitrous.tessellate.ui.BitmapFontRenderer
import com.nitrous.tessellate.ui.UiBatchRenderer
import com.nitrous.tessellate.world.BlockPos
import com.nitrous.tessellate.world.BlockRegistry
import com.nitrous.tessellate.world.BlockType
import com.nitrous.tessellate.world.Chunk
import com.nitrous.tessellate.world.ChunkMesh
import com.nitrous.tessellate.world.ChunkMeshOutput
import com.nitrous.tessellate.world.Direction
import com.nitrous.tessellate.world.GameMode
import com.nitrous.tessellate.world.LightEngine
import com.nitrous.tessellate.world.NativeBufferPool
import com.nitrous.tessellate.world.ParallelChunkMesher
import com.nitrous.tessellate.world.RaycastHit
import com.nitrous.tessellate.world.World
import com.nitrous.tessellate.world.WorldRenderer
import com.nitrous.tessellate.world.WorldSession
import com.nitrous.tessellate.world.WorldType
import com.nitrous.tessellate.worldgen.PerlinNoise
import com.nitrous.tessellate.worldgen.SurfacePass
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowLooper

// --- Merged from Tdd008PolishAndRenderingTest.kt (8 tests) ---
/**
 * Verification test suite for TDD-008:
 * - Phase 1: Jump Button Hitbox (interception before camera drag)
 * - Phase 2: Settings Backend (JSON persistence via Context.filesDir)
 * - Phase 3: Dirty Chunk Optimization (needsMeshRebuild gating)
 * - Phase 4: Transparent Block Support (2-pass meshing & glass culling rules)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd008PolishAndRenderingTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val settingsFile = SettingsManager.resolveSettingsFile(context)
        if (settingsFile.exists()) {
            settingsFile.delete()
        }
        ShadowLog.clear()
    }

    // =========================================================================
    // PHASE 1 & ACCEPTANCE TEST 1: Jump Button Hitbox
    // =========================================================================

    @Test
    fun `tapping jump button triggers jump without rotating camera while dragging outside rotates camera`() {
        val engine = TessellateEngine(context)
        engine.setAppState(AppState.PLAYING)
        engine.switchSceneMode(SceneMode.WORLD)
        engine.touchController.onSurfaceChanged(1920, 1080)
        engine.uiRenderer.onSurfaceChanged(1920, 1080)

        val scene = engine.worldScene
        scene.player.spawnAtSurface(scene.world, 24.5, 24.5)
        val initialYaw = scene.player.yaw
        val initialPitch = scene.player.pitch
        val startY = scene.player.posY

        val jumpRect = engine.uiRenderer.jumpButtonRect
        assertFalse(jumpRect.isEmpty)

        // 1. Tap and drag inside jump button -> must jump, must NOT rotate camera
        val t0 = SystemClock.uptimeMillis()
        val downJump = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, jumpRect.centerX(), jumpRect.centerY(), 0)
        assertTrue(engine.onTouchEvent(downJump))
        downJump.recycle()

        assertTrue("Jump must set positive upward velocity", scene.player.velY > 0.0)
        assertFalse("Player must leave grounded state when jumping", scene.player.isGrounded)

        val moveJump = MotionEvent.obtain(t0, t0 + 16, MotionEvent.ACTION_MOVE, jumpRect.centerX() + 40f, jumpRect.centerY() - 40f, 0)
        assertTrue(engine.onTouchEvent(moveJump))
        moveJump.recycle()

        val upJump = MotionEvent.obtain(t0, t0 + 32, MotionEvent.ACTION_UP, jumpRect.centerX() + 40f, jumpRect.centerY() - 40f, 0)
        assertTrue(engine.onTouchEvent(upJump))
        upJump.recycle()

        assertEquals("Tapping/dragging jump button must not alter yaw", initialYaw, scene.player.yaw, 1e-4f)
        assertEquals("Tapping/dragging jump button must not alter pitch", initialPitch, scene.player.pitch, 1e-4f)
        assertNull("Jump touch must not claim lookPointerId", engine.touchController.lookPointerId)

        // Advance physics one frame and verify player moves upward
        scene.player.update(0.03f, scene.world, 0f, 0f, false)
        assertTrue("Player Y must rise after jumping", scene.player.posY > startY)

        // Mid-air jump should be ignored until landing
        assertFalse(scene.player.jump())

        // 2. Tap and drag outside jump button (center-right gameplay area) -> must drag camera
        val lookStartX = 1100f
        val lookStartY = 400f
        val downLook = MotionEvent.obtain(t0 + 100, t0 + 100, MotionEvent.ACTION_DOWN, lookStartX, lookStartY, 0)
        assertTrue(engine.onTouchEvent(downLook))
        downLook.recycle()

        val moveLook = MotionEvent.obtain(t0 + 100, t0 + 120, MotionEvent.ACTION_MOVE, lookStartX + 120f, lookStartY - 60f, 0)
        assertTrue(engine.onTouchEvent(moveLook))
        moveLook.recycle()

        val upLook = MotionEvent.obtain(t0 + 100, t0 + 140, MotionEvent.ACTION_UP, lookStartX + 120f, lookStartY - 60f, 0)
        engine.onTouchEvent(upLook)
        upLook.recycle()

        assertTrue("Dragging outside jump button must rotate camera yaw", scene.player.yaw != initialYaw)
        assertTrue("Dragging outside jump button must rotate camera pitch", scene.player.pitch != initialPitch)
    }

    @Test
    fun `touch input controller directly intercepts jump button before camera drag`() {
        val world = World(chunksX = 2, chunksY = 2, chunksZ = 2)
        val player = Player()
        player.spawnAtSurface(world, 12.5, 12.5)
        val initialYaw = player.yaw

        val tc = TouchInputController()
        tc.onSurfaceChanged(1920, 1080)

        val now = SystemClock.uptimeMillis()
        val jumpDown = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, tc.jumpButtonRect.centerX(), tc.jumpButtonRect.centerY(), 0)
        assertTrue(tc.handleTouchEvent(jumpDown, player, isWorldMode = true))
        jumpDown.recycle()

        assertTrue(player.velY > 0.0)
        assertNull(tc.lookPointerId)

        val jumpDrag = MotionEvent.obtain(now, now + 20, MotionEvent.ACTION_MOVE, tc.jumpButtonRect.centerX() + 50f, tc.jumpButtonRect.centerY(), 0)
        assertTrue(tc.handleTouchEvent(jumpDrag, player, isWorldMode = true))
        jumpDrag.recycle()

        assertEquals(initialYaw, player.yaw, 1e-4f)
    }

    // =========================================================================
    // PHASE 2 & ACCEPTANCE TEST 2: Settings Backend (JSON)
    // =========================================================================

    @Test
    fun `settings manager saves and loads JSON from filesDir and logs confirmation`() {
        val manager = SettingsManager(context)
        assertEquals(File(WorldSaveManager.getBaseFilesDir(context), "settings.json").absolutePath, manager.settingsFile.absolutePath)

        // Missing file -> defaults
        awaitJobWithMainLooper(manager.loadSettings())
        val initial = manager.settings
        assertEquals(4, initial.renderDistance)
        assertEquals(0.22f, initial.sensitivity, 1e-4f)
        assertEquals(60.0f, initial.fov, 1e-4f)
        assertEquals(1.0f, initial.soundVolume, 1e-4f)

        // Change FOV and save asynchronously
        val updated = GameSettings(renderDistance = 6, sensitivity = 0.35f, fov = 85.0f, soundVolume = 0.7f)
        var saveResult: Boolean? = null
        val saveJob = manager.saveSettings(updated) { ok -> saveResult = ok }
        awaitJobWithMainLooper(saveJob)
        assertEquals(true, saveResult)
        assertTrue(manager.settingsFile.exists())

        val logs = ShadowLog.getLogsForTag(SettingsManager.TAG)
        assertTrue(
            "Expected save confirmation log",
            logs.any { it.msg.contains("Settings saved successfully.") }
        )

        // Simulate app restart with a fresh TessellateEngine instance
        val restartedEngine = TessellateEngine(context)
        awaitJobWithMainLooper(restartedEngine.initialSettingsLoadJob)
        assertEquals(85.0f, restartedEngine.camera.fovDegrees, 1e-4f)
        assertEquals(0.35f, restartedEngine.touchController.lookSensitivityX, 1e-4f)
        assertEquals(6, restartedEngine.currentSettings.renderDistance)
        assertEquals(0.7f, restartedEngine.currentSettings.soundVolume, 1e-4f)
    }

    @Test
    fun `settings manager falls back to defaults when settings json is corrupted`() {
        val manager = SettingsManager(context)
        manager.settingsFile.writeText("{not valid json!!!")

        awaitJobWithMainLooper(manager.loadSettings())
        assertEquals(GameSettings(), manager.settings)
    }

    private fun awaitJobWithMainLooper(job: Job, timeoutMs: Long = 5000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!job.isCompleted && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(5)
        }
        ShadowLooper.idleMainLooper()
        assertTrue("Expected coroutine Job to complete within ${timeoutMs}ms", job.isCompleted)
    }

    // =========================================================================
    // PHASE 3 & ACCEPTANCE TEST 3: Dirty Chunk Optimization
    // =========================================================================

    @Test
    fun `dirty chunk optimization only rebuilds chunks marked needsMeshRebuild`() {
        val world = World(chunksX = 3, chunksY = 2, chunksZ = 3)
        val renderer = WorldRenderer(world)
        val pipeline = TexturePipeline(context)

        // Initial generation: all chunks need rebuild
        assertTrue(world.getAllChunks().all { it.needsMeshRebuild })

        renderer.updateMeshes(pipeline, uploadToGpu = false)

        val meshes = renderer.getChunkMeshes()
        assertTrue(meshes.all { !it.chunk.needsMeshRebuild })
        assertTrue(meshes.all { it.rebuildCount == 1 })

        // Subsequent unchanged frames must NOT rebuild any chunk
        repeat(5) {
            renderer.updateMeshes(pipeline, uploadToGpu = false)
        }
        assertTrue(meshes.all { it.rebuildCount == 1 })

        // Break an interior block in chunk (1, 0, 1) at local (5, 5, 5) -> world (21, 5, 21)
        val targetChunk = world.getChunk(1, 0, 1)!!
        world.setBlock(21, 5, 21, BlockType.AIR)
        assertTrue(targetChunk.needsMeshRebuild)

        renderer.updateMeshes(pipeline, uploadToGpu = false)

        val rebuiltMeshes = meshes.filter { it.rebuildCount == 2 }
        assertEquals("Only the modified chunk should rebuild for an interior block", 1, rebuiltMeshes.size)
        assertEquals(targetChunk, rebuiltMeshes.first().chunk)

        // Modify a block on the +X boundary of chunk (0, 0, 1) at local (15, 6, 8) -> world (15, 6, 24)
        val boundaryChunk = world.getChunk(0, 0, 1)!!
        val neighborChunk = world.getChunk(1, 0, 1)!!
        world.setBlock(15, 6, 24, BlockType.AIR)
        assertTrue(boundaryChunk.needsMeshRebuild)
        assertTrue(neighborChunk.needsMeshRebuild)

        renderer.updateMeshes(pipeline, uploadToGpu = false)
        assertFalse(boundaryChunk.needsMeshRebuild)
        assertFalse(neighborChunk.needsMeshRebuild)
    }

    // =========================================================================
    // PHASE 4 & ACCEPTANCE TEST 4: Transparent Rendering & Glass Culling
    // =========================================================================

    @Test
    fun `glass block separates into transparent pass and respects opaque and identical culling rules`() {
        assertFalse(BlockType.GLASS.isOpaque)
        assertTrue(BlockType.GLASS.isTransparent)
        assertTrue(BlockType.GLASS.isSolid)

        val world = createEmptyWorld()
        val pipeline = TexturePipeline(context)
        val chunk = world.getChunk(0, 0, 0)!!
        val mesh = ChunkMesh(chunk)

        // 1. Single Stone block at (4, 4, 4) -> 6 opaque faces, 0 transparent
        world.setBlock(4, 4, 4, BlockType.STONE)
        mesh.generateMeshData(world, pipeline)
        assertEquals(6, mesh.opaqueFacesCount)
        assertEquals(0, mesh.transparentFacesCount)

        // 2. Place Glass at (5, 4, 4) adjacent to Stone -> Glass MUST NOT cull Stone's +X face!
        // Stone still has all 6 opaque faces. Glass has 5 exposed faces (its -X face touches opaque Stone).
        world.setBlock(5, 4, 4, BlockType.GLASS)
        mesh.generateMeshData(world, pipeline)
        assertEquals("Glass must NOT cull adjacent opaque block face", 6, mesh.opaqueFacesCount)
        assertEquals("Single glass adjacent to stone exposes 5 transparent faces", 5, mesh.transparentFacesCount)
        assertEquals(6 * 6, mesh.opaqueIndexCount)
        assertEquals(5 * 6, mesh.transparentIndexCount)

        // 3. Test two Glass blocks side-by-side in isolation -> inner faces MUST be culled (10 faces total, not 12)
        world.setBlock(4, 4, 4, BlockType.AIR)
        world.setBlock(5, 4, 4, BlockType.AIR)
        world.setBlock(8, 8, 8, BlockType.GLASS)
        world.setBlock(9, 8, 8, BlockType.GLASS)
        mesh.generateMeshData(world, pipeline)

        assertEquals(0, mesh.opaqueFacesCount)
        assertEquals("Two adjacent glass blocks must cull 2 inner faces -> 10 faces", 10, mesh.transparentFacesCount)
        assertTrue("Inner touching glass faces must be counted as culled", mesh.culledFacesCount >= 2)
    }

    @Test
    fun `player collides solidly with transparent glass blocks`() {
        val world = createEmptyWorld()
        for (x in 5..12) {
            for (z in 5..12) {
                world.setBlock(x, 3, z, BlockType.STONE)
            }
        }
        // Wall of glass at z = 7
        for (x in 5..12) {
            world.setBlock(x, 4, 7, BlockType.GLASS)
            world.setBlock(x, 5, 7, BlockType.GLASS)
        }

        val player = Player(posX = 8.5, posY = 4.0, posZ = 9.0)
        player.yaw = 0f // Facing -Z toward the glass wall

        repeat(20) {
            player.update(0.05f, world, moveForward = 1.0f, moveStrafe = 0f, crouchInput = false)
        }

        assertTrue("Player must not walk through solid glass blocks", player.posZ >= 8.29)
    }

    @Test
    fun `grass side texture loads cleanly in ARGB_8888 format for alpha rendering`() {
        val pipeline = TexturePipeline(context)
        val loaded = pipeline.loadTexture("proto_grass_side", "textures/proto_grass_side.png")
        assertTrue("proto_grass_side.png must load cleanly", loaded)
        val diag = pipeline.getDiagnostic("proto_grass_side")
        assertTrue(diag.isSuccess)
        assertTrue(diag.message.contains("ARGB_8888"))
    }

    private fun createEmptyWorld(): World {
        val world = World(chunksX = 2, chunksY = 2, chunksZ = 2)
        for (x in 0 until world.sizeX) {
            for (z in 0 until world.sizeZ) {
                for (y in 0 until world.sizeY) {
                    world.setBlock(x, y, z, BlockType.AIR)
                }
            }
        }
        return world
    }
}

// --- Merged from Tdd009FrustumAndAsyncTest.kt (5 tests) ---
/**
 * Verification test suite for TDD-009: Frustum Culling, Async Coroutines I/O, and Architecture Docs.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd009FrustumAndAsyncTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val settingsFile = SettingsManager.resolveSettingsFile(context)
        if (settingsFile.exists()) {
            settingsFile.delete()
        }
    }

    // =========================================================================
    // PHASE 1: Frustum Culling
    // =========================================================================

    @Test
    fun `frustum plane extraction culls AABBs behind camera and accepts AABBs in front`() {
        val camera = Camera3D(fovDegrees = 60f, nearPlane = 0.1f, farPlane = 100f)
        camera.updateProjection(16f / 9f)
        // Place at origin looking along -Z (yaw = 0, pitch = 0)
        camera.setFirstPersonView(posX = 24.0, posY = 16.0, posZ = 24.0, playerPitch = 0f, playerYaw = 0f)

        val frustum = Frustum()
        frustum.extractPlanes(camera.viewProjectionMatrix)

        // Box directly in front (-Z direction from z=24) -> visible
        val inFront = AABB(20.0, 12.0, 4.0, 28.0, 20.0, 12.0)
        assertTrue(
            "Box ahead of camera must intersect frustum",
            frustum.intersectsRelativeAabb(inFront, camera.eyeX, camera.eyeY, camera.eyeZ)
        )

        // Box completely behind camera (+Z direction from z=24) -> culled
        val behind = AABB(20.0, 12.0, 30.0, 28.0, 20.0, 46.0)
        assertFalse(
            "Box behind camera must be frustum-culled",
            frustum.intersectsRelativeAabb(behind, camera.eyeX, camera.eyeY, camera.eyeZ)
        )

        // Box far outside left frustum plane -> culled
        val farLeft = AABB(-100.0, 12.0, 4.0, -80.0, 20.0, 12.0)
        assertFalse(
            "Box far to the left must be frustum-culled",
            frustum.intersectsRelativeAabb(farLeft, camera.eyeX, camera.eyeY, camera.eyeZ)
        )

        // Box enclosing camera -> visible
        val enclosing = AABB(16.0, 0.0, 16.0, 32.0, 32.0, 32.0)
        assertTrue(
            "Chunk enclosing the camera must remain visible",
            frustum.intersectsRelativeAabb(enclosing, camera.eyeX, camera.eyeY, camera.eyeZ)
        )
    }

    @Test
    fun `world renderer skips chunks outside camera frustum and updates visibility on rotation`() {
        val world = World(chunksX = 3, chunksY = 2, chunksZ = 3) // 18 chunks spanning [0..48]
        val renderer = WorldRenderer(world)
        val camera = Camera3D(fovDegrees = 60f, nearPlane = 0.1f, farPlane = 200f)
        camera.updateProjection(16f / 9f)

        // Position at edge (x=24, z=44) looking straight toward -Z (into the world)
        camera.setFirstPersonView(posX = 24.0, posY = 16.0, posZ = 44.0, playerPitch = 0f, playerYaw = 0f)
        val lookingForward = renderer.computeVisibleChunks(
            camera.viewProjectionMatrix,
            camera.eyeX,
            camera.eyeY,
            camera.eyeZ
        )
        assertTrue("Looking into world should see chunks", lookingForward.isNotEmpty())

        // Rotate 180 degrees to face +Z (looking outward, away from z=[0..32] chunks!)
        camera.setFirstPersonView(posX = 24.0, posY = 16.0, posZ = 44.0, playerPitch = 0f, playerYaw = 180f)
        val lookingAway = renderer.computeVisibleChunks(
            camera.viewProjectionMatrix,
            camera.eyeX,
            camera.eyeY,
            camera.eyeZ
        )

        assertTrue("Some chunks behind camera must be culled", renderer.frustumCulledChunksCount > 0)
        assertTrue(
            "Looking away (${lookingAway.size}) should render fewer chunks than looking into world (${lookingForward.size})",
            lookingAway.size < lookingForward.size
        )
        // Chunks at chunkZ = 0 (z=[0..16]) are strictly behind z=44 when looking toward +Z
        assertFalse(
            "Chunks at z=[0..16] behind camera must not be in visible render list",
            lookingAway.any { it.chunk.chunkZ == 0L }
        )
        assertNotEquals(world.getAllChunks().size, lookingAway.size)
    }

    // =========================================================================
    // PHASE 2: Async I/O Coroutines (SettingsManager)
    // =========================================================================

    @Test
    fun `settings manager saveSettings and loadSettings run asynchronously without blocking caller`() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val manager = SettingsManager(
            context = context,
            ioDispatcher = testDispatcher,
            mainDispatcher = testDispatcher
        )

        val custom = GameSettings(renderDistance = 8, sensitivity = 0.42f, fov = 90.0f, soundVolume = 0.5f)
        var saveCompleted = false
        val saveJob = manager.saveSettings(custom) { ok ->
            saveCompleted = ok
        }

        // With StandardTestDispatcher queued, disk write has NOT blocked/executed synchronously yet
        assertFalse("saveSettings should dispatch asynchronously instead of blocking", saveCompleted)

        advanceUntilIdle()
        assertTrue(saveJob.isCompleted)
        assertTrue(saveCompleted)
        assertTrue(manager.settingsFile.exists())

        // Load into a second manager asynchronously and verify state updates after dispatcher runs
        val reloadedManager = SettingsManager(
            context = context,
            ioDispatcher = testDispatcher,
            mainDispatcher = testDispatcher
        )
        var callbackSettings: GameSettings? = null
        val loadJob = reloadedManager.loadSettings { loaded ->
            callbackSettings = loaded
        }

        assertEquals(60.0f, reloadedManager.settings.fov, 1e-4f) // still default before async work executes
        advanceUntilIdle()

        assertTrue(loadJob.isCompleted)
        assertEquals(90.0f, reloadedManager.settings.fov, 1e-4f)
        assertEquals(90.0f, reloadedManager.settingsFlow.value.fov, 1e-4f)
        assertEquals(custom, callbackSettings)
    }

    // =========================================================================
    // PHASE 3: Architecture Documentation
    // =========================================================================

    @Test
    fun `architecture markdown documents all four required subsystems`() {
        val docFile = listOf(
            File("ARCHITECTURE.md"),
            File("../ARCHITECTURE.md")
        ).firstOrNull { it.exists() }

        if (docFile != null) {
            val content = docFile.readText()
            assertTrue(content.contains("Entity.kt"))
            assertTrue(content.contains("EntityRenderer.kt"))
            assertTrue(content.contains("Chunk.kt"))
            assertTrue(content.contains("ChunkMesh.kt"))
            assertTrue(content.contains("SettingsManager.kt"))
        }
    }

    @Test
    fun `chunk mesh skips empty chunks and culls cross-chunk boundary faces via neighbor fast path`() {
        val world = World(chunksX = 2, chunksY = 1, chunksZ = 1)
        for (x in 0 until world.sizeX) {
            for (y in 0 until world.sizeY) {
                for (z in 0 until world.sizeZ) {
                    world.setBlock(x, y, z, com.nitrous.tessellate.world.BlockType.AIR)
                }
            }
        }
        val pipeline = com.nitrous.tessellate.texture.TexturePipeline(context)
        pipeline.createAtlasBitmap().recycle()

        // Empty chunk fast path
        val emptyChunk = world.getChunk(0, 0, 0)!!
        emptyChunk.recalculateEmpty()
        assertTrue(emptyChunk.isEmpty)
        val emptyMesh = com.nitrous.tessellate.world.ChunkMesh(emptyChunk)
        emptyMesh.generateMeshData(world, pipeline)
        assertEquals(0, emptyMesh.generatedFacesCount)
        assertEquals(0, emptyMesh.culledFacesCount)
        assertEquals(1, emptyMesh.rebuildCount)
        assertFalse(emptyChunk.needsMeshRebuild)

        // Cross-chunk neighbor boundary culling: stone at (15, 4, 4) in chunk 0 adjacent to stone at (16, 4, 4) in chunk 1
        world.setBlock(15, 4, 4, com.nitrous.tessellate.world.BlockType.STONE)
        world.setBlock(16, 4, 4, com.nitrous.tessellate.world.BlockType.STONE)

        val mesh0 = com.nitrous.tessellate.world.ChunkMesh(world.getChunk(0, 0, 0)!!)
        val mesh1 = com.nitrous.tessellate.world.ChunkMesh(world.getChunk(1, 0, 0)!!)
        mesh0.generateMeshData(world, pipeline)
        mesh1.generateMeshData(world, pipeline)

        assertEquals("Boundary-adjacent stone in chunk 0 must expose 5 faces", 5, mesh0.opaqueFacesCount)
        assertEquals("Boundary-adjacent stone in chunk 1 must expose 5 faces", 5, mesh1.opaqueFacesCount)
        assertTrue(mesh0.culledFacesCount >= 1)
        assertTrue(mesh1.culledFacesCount >= 1)

        // Topology version increments on chunk replacement/generation
        val vBefore = world.chunkTopologyVersion.get()
        world.generateTerrain()
        assertTrue(world.chunkTopologyVersion.get() > vBefore)
    }
}

// --- Merged from Tdd017OptimizationPassTest.kt (6 tests) ---
/**
 * Verification test suite for TDD-017: The NHPHP Optimization Pass.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd017OptimizationPassTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AndroidRegistryBootstrap.initialize(context)
        ShadowLog.clear()
    }

    // =========================================================================
    // 1. CHUNK MESH OPTIMIZATION (Face Culling, Lazy Buffers, Frustum Culling)
    // =========================================================================

    @Test
    fun `chunk mesh culls solid-solid, same-transparent, and air faces with lazy GPU buffers`() {
        val world = createEmptyWorld(chunksX = 1, chunksY = 2, chunksZ = 1)
        val pipeline = TexturePipeline(context)

        val emptyChunk = world.getChunk(0, 1, 0)!!
        assertTrue(emptyChunk.isEmpty)
        val emptyMesh = ChunkMesh(emptyChunk)
        emptyMesh.generateMeshData(world, pipeline)
        assertEquals(0, emptyMesh.indexCount)
        assertEquals(0, emptyMesh.generatedFacesCount)
        assertFalse("Empty chunk must never allocate GPU buffers", emptyMesh.hasAllocatedGpuBuffers)

        // Two adjacent solid blocks + two adjacent identical glass blocks in chunk (0, 0, 0)
        val workChunk = world.getChunk(0, 0, 0)!!
        world.setBlock(4, 4, 4, BlockType.STONE)
        world.setBlock(5, 4, 4, BlockType.STONE)
        world.setBlock(8, 8, 8, BlockType.GLASS)
        world.setBlock(9, 8, 8, BlockType.GLASS)

        val workMesh = ChunkMesh(workChunk)
        workMesh.generateMeshData(world, pipeline)

        assertEquals("Two adjacent stones expose 10 outer faces (2 culled)", 10, workMesh.opaqueFacesCount)
        assertEquals("Two adjacent identical glass blocks expose 10 outer faces (2 culled)", 10, workMesh.transparentFacesCount)
        assertTrue(workMesh.culledFacesCount >= 4)

        // Opaque-only chunk must never allocate transparent GPU buffers
        world.setBlock(8, 8, 8, BlockType.AIR)
        world.setBlock(9, 8, 8, BlockType.AIR)
        workMesh.generateMeshData(world, pipeline)
        assertEquals(10, workMesh.opaqueFacesCount)
        assertEquals(0, workMesh.transparentFacesCount)
        assertEquals(0, workMesh.transparentIndexCount)
        assertFalse("Opaque-only chunk must have no transparent GPU buffers", workMesh.hasTransparentGpuBuffers)
    }

    @Test
    fun `world renderer skips chunks behind camera before draw calls`() {
        val world = World(chunksX = 3, chunksY = 2, chunksZ = 3)
        val renderer = WorldRenderer(world)
        val camera = Camera3D(fovDegrees = 60f, nearPlane = 0.1f, farPlane = 180f)
        camera.updateProjection(16f / 9f)

        // Look outward toward +Z from z=44: chunks behind (chunkZ == 0, z in 0..16) must be culled
        camera.setFirstPersonView(posX = 24.0, posY = 16.0, posZ = 44.0, playerPitch = 0f, playerYaw = 180f)
        val visible = renderer.computeVisibleChunks(
            camera.viewProjectionMatrix,
            camera.eyeX,
            camera.eyeY,
            camera.eyeZ
        )

        assertTrue("Frustum culling must skip behind-camera chunks", renderer.frustumCulledChunksCount > 0)
        assertFalse(
            "Chunks behind camera must not appear in visible chunks",
            visible.any { it.chunk.chunkZ == 0L }
        )
    }

    // =========================================================================
    // 2. ENTITY & TICK OPTIMIZATION (Distance Culling & AABB Caching)
    // =========================================================================

    @Test
    fun `entities beyond 4 chunks sleep until player approaches and refresh AABB once per tick`() {
        val world = createEmptyWorld(chunksX = 6, chunksY = 1, chunksZ = 2)
        // Flat floor so dropped item lands instead of falling into void
        for (x in 0 until world.sizeX) {
            for (z in 0 until world.sizeZ) {
                world.setBlock(x, 2, z, BlockType.STONE)
            }
        }

        val drop = ItemDropEntity(Vec3(8.5, 8.0, 8.5))
        val initialAabbUpdates = drop.aabbUpdateCount
        assertEquals(1, initialAabbUpdates)
        world.spawnEntity(drop)

        // 1. Tick within active radius (< 64 blocks) with large dt triggering multiple substeps
        world.tickEntities(deltaTime = 0.15f, playerX = 12.0, playerZ = 8.5)
        assertFalse("Entity within 4 chunks must stay awake", drop.isSleeping)
        assertEquals(1, drop.tickCount)
        assertEquals(
            "Entity AABB must refresh strictly once per tick, not per substep",
            initialAabbUpdates + 1,
            drop.aabbUpdateCount
        )
        assertEquals(1, world.lastTickedEntitiesCount)
        assertEquals(0, world.lastSleepingEntitiesCount)

        // 2. Walk > 4 chunks (e.g., 80 blocks) away -> entity goes to sleep and skips ticks
        val ticksBeforeSleep = drop.tickCount
        val aabbsBeforeSleep = drop.aabbUpdateCount
        val posYBeforeSleep = drop.position.y

        repeat(5) {
            world.tickEntities(deltaTime = 0.05f, playerX = 88.5, playerZ = 8.5)
        }
        assertTrue("Entity beyond 4 chunks must be asleep", drop.isSleeping)
        assertEquals("Sleeping entity tickCount must not advance", ticksBeforeSleep, drop.tickCount)
        assertEquals("Sleeping entity AABB must not update", aabbsBeforeSleep, drop.aabbUpdateCount)
        assertEquals("Sleeping entity position must not move", posYBeforeSleep, drop.position.y, 1e-5)
        assertEquals(0, world.lastTickedEntitiesCount)
        assertEquals(1, world.lastSleepingEntitiesCount)

        // 3. Walk back within 4 chunks -> entity wakes up cleanly
        world.tickEntities(deltaTime = 0.05f, playerX = 20.0, playerZ = 8.5)
        assertFalse("Returning near entity must wake it up", drop.isSleeping)
        assertEquals(ticksBeforeSleep + 1, drop.tickCount)
        assertEquals(aabbsBeforeSleep + 1, drop.aabbUpdateCount)
        assertEquals(1, world.lastTickedEntitiesCount)
        assertEquals(0, world.lastSleepingEntitiesCount)
    }

    // =========================================================================
    // 3. LAZYPROP LIGHTING OPTIMIZATION (Time-Slicing & Dark/Lit Skipping)
    // =========================================================================

    @Test
    fun `lazyprop lighting time-slices 15-block wave across frames and skips completely dark or lit chunks`() {
        val world = createEmptyWorld(chunksX = 2, chunksY = 2, chunksZ = 1)
        val bottomChunk = world.getChunk(0, 0, 0)!!
        val topChunk = world.getChunk(0, 1, 0)!!

        // Completely opaque chunk vs completely open sky chunk
        bottomChunk.fill(BlockType.STONE)
        world.lightEngine.initializeChunkLighting(bottomChunk, world)
        assertTrue(bottomChunk.isCompletelyDark)
        assertFalse(bottomChunk.needsLightUpdate)
        assertNull("Uniform dark chunk must not allocate lightIntended buffer", bottomChunk.lightIntended)
        assertNull("Uniform dark chunk must not allocate lightRendered buffer", bottomChunk.lightRendered)

        topChunk.fill(BlockType.AIR)
        world.lightEngine.initializeChunkLighting(topChunk, world)
        assertTrue(topChunk.isCompletelyLit)
        assertFalse(topChunk.needsLightUpdate)
        assertNull("Uniform lit sky chunk must not allocate lightIntended buffer", topChunk.lightIntended)

        // Trying to queue completely dark/lit chunks must keep them clean and skipped
        world.lightEngine.scheduleChunkLightUpdate(bottomChunk)
        world.lightEngine.scheduleChunkLightUpdate(topChunk)
        assertFalse(bottomChunk.needsLightUpdate)
        assertFalse(topChunk.needsLightUpdate)

        // Carve a 15-block dark tunnel inside stone chunk (x in 1..15, y=8, z=8) and seed light=15 at (1,8,8)
        val tunnelChunk = world.getChunk(0, 0, 0)!!
        for (x in 1..15) {
            tunnelChunk.setBlock(x, 8, 8, BlockType.AIR)
        }
        tunnelChunk.markCompletelyDark()
        tunnelChunk.ensureLightStorage()

        val slicedLightEngine = LightEngine(maxNodesPerFrame = 3, maxBudgetNs = 5_000_000L)
        slicedLightEngine.seedLight(world, 1, 8, 8, 15)

        // Before stepping, intended is seeded at origin while rendered is still -16 (absolute darkness)
        assertEquals(15, tunnelChunk.getIntendedLight(1, 8, 8))
        assertEquals(Chunk.MIN_LIGHT, tunnelChunk.getRenderedLight(1, 8, 8))

        // First slice (3 nodes): origin syncs to rendered=15 and wave reaches ~2-3 blocks, NOT all 15 blocks!
        val processedStep1 = slicedLightEngine.step(world, maxNodes = 3, budgetNs = 5_000_000L)
        assertEquals(3, processedStep1)
        assertEquals(15, tunnelChunk.getRenderedLight(1, 8, 8))
        assertTrue("Time-sliced BFS must not solve entire 15-block tunnel in 1 small frame", tunnelChunk.getRenderedLight(15, 8, 8) == Chunk.MIN_LIGHT)
        assertTrue("BFS queue must still have pending nodes across frames", slicedLightEngine.hasPendingWork())

        // Continue stepping frame by frame until wave finishes
        var steps = 1
        while (slicedLightEngine.hasPendingWork() && steps < 32) {
            slicedLightEngine.step(world, maxNodes = 3, budgetNs = 5_000_000L)
            steps++
        }
        assertTrue("Propagation must span multiple frames", steps > 2)
        assertEquals(14, tunnelChunk.getRenderedLight(2, 8, 8))
        assertEquals(1, tunnelChunk.getRenderedLight(15, 8, 8))
    }

    // =========================================================================
    // 4. MEMORY / ZERO-ALLOC HELPERS & PROFILER / ACCEPTANCE TESTS
    // =========================================================================

    @Test
    fun `texture pipeline fallback uv reuses singleton and world steady-state queries remain consistent`() {
        val pipeline = TexturePipeline(context)
        val a = pipeline.getAtlasUv("nonexistent_texture_1")
        val b = pipeline.getAtlasUv("nonexistent_texture_2")
        assertSame("Fallback TextureUvRect must be cached without per-call allocations", a, b)

        // Steady-state player & world update loop executes cleanly
        val scene = WorldScene()
        scene.profiler.enabled = true
        scene.startSession(
            WorldSession(name = "OptTest", gamemode = GameMode.SURVIVAL, worldType = WorldType.FLAT, seed = 42L)
        )
        repeat(10) {
            scene.player.update(0.016f, scene.world, moveForward = 0f, moveStrafe = 0f, crouchInput = false)
            scene.update(0.016f)
        }
        assertTrue(scene.profiler.chunkGenerationMs >= 0f)
        assertTrue(scene.profiler.entityUpdatesMs >= 0f)
        assertTrue(scene.profiler.lightingUpdateMs >= 0f)
        scene.destroySession()
    }

    @Test
    fun `acceptance test - block placement rebuilds only dirty chunk without stuttering and profiler tracks sleeping items`() {
        val scene = WorldScene()
        scene.profiler.enabled = true
        scene.startSession(
            WorldSession(name = "PerfAcceptance", gamemode = GameMode.CREATIVE, worldType = WorldType.FLAT, seed = 77L)
        )
        val pipeline = TexturePipeline(context)

        // Wait for initial async streaming pass to settle before verifying clean rebuild state
        runBlocking {
            scene.world.streamChunksAround(
                scene.player.posX,
                scene.player.posZ,
                pipeline,
                forceCheck = true
            )?.join()
        }

        // Build all initial meshes headlessly
        scene.worldRenderer.updateMeshes(pipeline, uploadToGpu = false)
        assertTrue(scene.worldRenderer.getChunkMeshes().all { !it.chunk.needsMeshRebuild })

        // Acceptance Test 2: Place a block cleanly -> only target chunk (plus edge neighbor if on border) marks dirty and rebuilds
        val px = scene.player.posX.toInt()
        val py = (scene.player.posY - 1.0).toInt().coerceAtLeast(1)
        val pz = scene.player.posZ.toInt() + 3
        val baseHit = RaycastHit(
            blockPos = BlockPos(px, py, pz),
            blockType = scene.world.getBlock(px, py, pz),
            face = Direction.UP,
            distance = 3f
        )
        assertTrue(scene.placeBlockAt(baseHit, BlockType.STONE))

        val dirtyCount = scene.worldRenderer.getChunkMeshes().count { it.chunk.needsMeshRebuild }
        assertTrue("Block placement must dirty only localized chunks (got $dirtyCount)", dirtyCount in 1..2)
        scene.worldRenderer.updateMeshes(pipeline, uploadToGpu = false)
        assertEquals(0, scene.worldRenderer.getChunkMeshes().count { it.chunk.needsMeshRebuild })

        // Acceptance Test 3: Spawn item drop nearby (outside pickup range), walk > 4 chunks away, check profiler shows 0 ticked & 1 asleep
        val drop = ItemDropEntity(Vec3(scene.player.posX + 5.0, scene.player.posY + 1.0, scene.player.posZ))
        scene.world.spawnEntity(drop)

        scene.update(0.016f)
        assertFalse(drop.isSleeping)
        assertEquals(1, scene.profiler.tickedEntitiesCount)
        assertEquals(0, scene.profiler.sleepingEntitiesCount)

        // Move player > 64 blocks away along X
        scene.player.posX += 80.0
        scene.player.updateBoundingBox()

        ShadowLog.clear()
        scene.profiler.reset()
        scene.update(0.016f)

        assertTrue("Item > 4 chunks away must enter sleeping state", drop.isSleeping)
        assertEquals(0, scene.profiler.tickedEntitiesCount)
        assertEquals(1, scene.profiler.sleepingEntitiesCount)

        val profilerLogs = ShadowLog.getLogsForTag("Tessellate.Profiler")
        assertTrue("Profiler must emit timed summary log", profilerLogs.isNotEmpty())
        val msg = profilerLogs.last().msg
        assertTrue(msg.contains("ChunkGen="))
        assertTrue(msg.contains("Entities="))
        assertTrue(msg.contains("ticked=0, asleep=1"))
        assertTrue(msg.contains("MeshBuild="))
        assertTrue(msg.contains("Render="))

        scene.destroySession()
    }

    private fun createEmptyWorld(chunksX: Int, chunksY: Int, chunksZ: Int): World {
        val world = World(chunksX = chunksX, chunksY = chunksY, chunksZ = chunksZ)
        for (x in 0 until world.sizeX) {
            for (y in 0 until world.sizeY) {
                for (z in 0 until world.sizeZ) {
                    world.setBlock(x, y, z, BlockType.AIR)
                }
            }
        }
        world.lightEngine.clear()
        for (cx in 0 until chunksX) {
            for (cy in 0 until chunksY) {
                for (cz in 0 until chunksZ) {
                    world.getChunk(cx, cy, cz)?.let {
                        it.recalculateEmpty()
                        it.markCompletelyLit()
                    }
                }
            }
        }
        return world
    }
}

// --- Merged from Tdd019LazypropAndOptimizationTest.kt (8 tests) ---
/**
 * Comprehensive verification suite for:
 * - TDD-019: Lazyprop Signed [-16..+16] Lighting Engine & Starlight 5-Neighbor BFS
 * - TDD-019.5: Block Models ("cross"), Torch Emitter, & Transparent Atlas Asset
 * - Engine Optimization Pass: Greedy Meshing, 12-Byte Vertex Packing, Staging/CPU Trimming,
 *   Sorted Opaque/Transparent Passes, UiBatchRenderer, Entity Culling & Texture Grouping
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd019LazypropAndOptimizationTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AndroidRegistryBootstrap.initialize(context = context, forceReinitialize = true)
    }

    // =========================================================================
    // TDD-019 ACCEPTANCE TESTS: LAZYPROP SIGNED [-16..+16] LIGHTING ENGINE
    // =========================================================================

    @Test
    fun `surface receives +16 skylight and underground cave decays into -16 darkness`() {
        val world = World(chunksX = 4, chunksY = 2, chunksZ = 3)
        // Build a sealed stone mountain block enclosing a 40-block deep tunnel (> 32 skylight decay span)
        val zCenter = 24
        for (y in 2..12) {
            for (z in (zCenter - 3)..(zCenter + 3)) {
                for (x in 8..54) {
                    world.setBlock(x, y, z, BlockType.STONE)
                }
            }
        }
        // Carve enclosed hallway at y=4..5, z=24 from x=10 to x=50 with sky shaft at x=50
        for (x in 10..50) {
            world.setBlock(x, 4, zCenter, BlockType.AIR)
            world.setBlock(x, 5, zCenter, BlockType.AIR)
        }
        // Clear sky shaft at x=50 from y=4 up to top of world
        for (y in 4 until world.sizeY) {
            world.setBlock(50, y, zCenter, BlockType.AIR)
        }
        repeat(8) { world.stepLighting() }

        // Surface above terrain must be +16 bright
        assertEquals(16.toByte(), world.getIntendedLight(BlockPos(50, 20, zCenter)))
        assertEquals(16.toByte(), world.getIntendedLight(BlockPos(50, 5, zCenter)))

        // Stepping deeper inside enclosed roof drops monotonically via Manhattan distance (+16 -> -16 over 32 blocks)
        val atDepth1 = world.getIntendedLight(BlockPos(49, 5, zCenter)).toInt()
        val atDepth4 = world.getIntendedLight(BlockPos(46, 5, zCenter)).toInt()
        val deepCave = world.getIntendedLight(BlockPos(10, 5, zCenter)).toInt()
        assertTrue("Surface light edge must exceed interior ($atDepth1 > $atDepth4)", atDepth1 > atDepth4)
        assertTrue("Enclosed cave entrance should be dimmer than sky ($atDepth4 in 1..15)", atDepth4 in 1..15)
        assertEquals("Deep unlit underground chamber (>32 blocks in) must reach absolute darkness (-16)", -16, deepCave)
    }

    @Test
    fun `placing and breaking a torch illuminates dark chamber and cleanly recedes without blind subtraction`() {
        val world = createDarkStoneWorld(chunksX = 2, chunksY = 1, chunksZ = 2)
        world.lightQueue.maxBudgetNs = Long.MAX_VALUE
        // Carve a sealed dark room from (4..24, 6..10, 6..10)
        for (x in 4..24) {
            for (y in 6..10) {
                for (z in 6..10) {
                    world.setBlock(x, y, z, BlockType.AIR)
                }
            }
        }
        // Re-lock light arrays dark after carving stone
        world.getChunk(0, 0, 0)?.markCompletelyDark()
        world.getChunk(1, 0, 0)?.markCompletelyDark()
        world.lightQueue.clear()

        assertEquals(Chunk.MIN_LIGHT.toByte(), world.getIntendedLight(BlockPos(10, 7, 8)))

        // Place first torch at (10, 7, 8)
        world.setBlock(10, 7, 8, BlockType.TORCH)
        assertEquals(15.toByte(), world.getIntendedLight(BlockPos(10, 7, 8)))
        assertEquals(14.toByte(), world.getIntendedLight(BlockPos(11, 7, 8)))
        assertEquals(12.toByte(), world.getIntendedLight(BlockPos(13, 7, 8)))

        // Place second torch at (16, 7, 8) so overlapping light cones test non-blind removal
        world.setBlock(16, 7, 8, BlockType.TORCH)
        assertEquals(15.toByte(), world.getIntendedLight(BlockPos(16, 7, 8)))

        // Step Global World.lightQueue until rendered light matches intended and chunks flag dirty
        var steps = 0
        while (world.lightQueue.hasPendingWork() && steps < 40) {
            world.stepLighting()
            steps++
        }
        assertFalse(world.lightQueue.hasPendingWork())
        assertEquals(15, world.getRenderedLight(10, 7, 8).toInt())
        assertEquals(15, world.getRenderedLight(16, 7, 8).toInt())

        val chunk0 = world.getChunk(0, 0, 0)!!
        assertTrue("Updating lightRendered must mark affected chunk mesh dirty", chunk0.needsMeshRebuild)

        // Break first torch: near (10,7,8) falls smoothly to torch2's contribution (15 - 6 = 9), NOT broken black!
        world.setBlock(10, 7, 8, BlockType.AIR)
        assertEquals(
            "Removing torch 1 must preserve surviving illumination from torch 2 at (10,7,8)",
            9.toByte(),
            world.getIntendedLight(BlockPos(10, 7, 8))
        )

        // Break second torch: room returns completely to -16 absolute darkness
        world.setBlock(16, 7, 8, BlockType.AIR)
        while (world.lightQueue.hasPendingWork()) {
            world.stepLighting()
        }
        assertEquals((-16).toByte(), world.getIntendedLight(BlockPos(10, 7, 8)))
        assertEquals((-16).toByte(), world.getIntendedLight(BlockPos(16, 7, 8)))
        assertEquals(-16, world.getRenderedLight(10, 7, 8).toInt())
        assertEquals(-16, world.getRenderedLight(16, 7, 8).toInt())
    }

    @Test
    fun `light queue enforces 500 updates per tick cap cleanly`() {
        val world = createDarkStoneWorld(chunksX = 3, chunksY = 1, chunksZ = 3)
        // Hollow large cavern (1..46, 2..14, 1..46) in dark rock so a torch floods > 1000 air nodes
        for (x in 1..46) {
            for (y in 2..14) {
                for (z in 1..46) {
                    world.setBlock(x, y, z, BlockType.AIR)
                }
            }
        }
        for (cx in 0..2) for (cz in 0..2) world.getChunk(cx, 0, cz)?.markCompletelyDark()
        world.lightQueue.clear()

        assertEquals(500, LightEngine.DEFAULT_MAX_NODES_PER_FRAME)
        world.lightQueue.maxBudgetNs = Long.MAX_VALUE // Test node cap deterministically regardless of CI CPU jitter
        world.setBlock(24, 8, 24, BlockType.TORCH)

        val tick1Nodes = world.lightQueue.step(world)
        assertTrue("First tick must process multiple nodes bounded by <= 500", tick1Nodes in 1..500)
        assertTrue("Large cavern light flood must leave pending work for subsequent ticks", world.lightQueue.hasPendingWork())

        var safety = 0
        while (world.lightQueue.hasPendingWork() && safety < 200) {
            val count = world.lightQueue.step(world)
            assertTrue(count <= 500)
            safety++
        }
        assertFalse(world.lightQueue.hasPendingWork())
        assertEquals(15, world.getRenderedLight(24, 8, 24).toInt())
    }

    // =========================================================================
    // TDD-019.5 ACCEPTANCE TESTS: CROSS MODEL & TORCH
    // =========================================================================

    @Test
    fun `torch definition, transparent asset texture, give command, cross mesh, and zero-hardness mining`() {
        // 1. Definition & JSON schema checks
        val torchBlock = BlockRegistry.TORCH
        assertEquals("cross", torchBlock.model)
        assertTrue(torchBlock.isCrossModel)
        assertEquals(15.toByte(), torchBlock.lightEmission)
        assertEquals(0.0f, torchBlock.hardness, 1e-5f)
        assertFalse(torchBlock.isSolid)
        assertTrue(torchBlock.isTransparent)
        assertTrue(torchBlock.isMineable)
        assertNotNull(ItemRegistry.get("tessellate:torch"))

        // 2. Verify block_torch.png exists and has genuine alpha transparency + zero magenta
        val torchBmp = context.assets.open(TextureConstants.getAssetPath(TextureConstants.BLOCK_TORCH)).use { stream ->
            BitmapFactory.decodeStream(stream, null, BitmapFactory.Options().apply { inScaled = false })
        }!!
        var hasTransparentPx = false
        var hasOpaquePx = false
        for (y in 0 until torchBmp.height) {
            for (x in 0 until torchBmp.width) {
                val px = torchBmp.getPixel(x, y)
                val a = Color.alpha(px)
                if (a == 0) hasTransparentPx = true
                if (a == 255) {
                    hasOpaquePx = true
                    val isMagenta = Color.red(px) == 255 && Color.green(px) == 0 && Color.blue(px) == 255
                    assertFalse("Torch PNG must not contain magenta fallback pixels", isMagenta)
                }
            }
        }
        torchBmp.recycle()
        assertTrue("Torch texture must have transparent surround pixels", hasTransparentPx)
        assertTrue("Torch texture must have opaque stick/flame pixels", hasOpaquePx)

        // 3. /give tessellate:torch 1 & placement & cross-model double-sided X-quad generation
        val scene = WorldScene()
        scene.startSession(WorldSession(name = "TorchTest", gamemode = GameMode.SURVIVAL, worldType = WorldType.FLAT, seed = 9L))
        val giveResult = CommandConsole.execute("/give tessellate:torch 1", scene)
        assertTrue("/give tessellate:torch 1 must succeed", giveResult.success)

        // Select given torch and verify world mesh generates double-sided X-quads (4 quads = 24 indices)
        val isolatedWorld = createDarkStoneWorld(chunksX = 1, chunksY = 1, chunksZ = 1)
        val chunk = isolatedWorld.getChunk(0, 0, 0)!!
        chunk.fill(BlockType.AIR)
        isolatedWorld.setBlock(8, 8, 8, BlockType.TORCH)

        val pipeline = TexturePipeline(context)
        pipeline.createAtlasBitmap().recycle()
        val torchMesh = ChunkMesh(chunk)
        torchMesh.generateMeshData(isolatedWorld, pipeline)

        assertEquals(0, torchMesh.opaqueIndexCount)
        assertEquals(
            "Single cross-model torch must emit 2 diagonals * 2 sides = 4 quads (24 indices)",
            24,
            torchMesh.transparentIndexCount
        )
        assertEquals(4, torchMesh.transparentQuadCount)

        // 4. Survival mining a 0.0-hardness torch breaks immediately and spawns torch drop
        val torchPos = BlockPos(12, 8, 12)
        scene.world.setBlock(torchPos, BlockType.TORCH)
        val hit = RaycastHit(torchPos, BlockType.TORCH, Direction.UP, 2.0f)
        assertTrue(scene.startMining(torchPos))
        assertTrue("Zero-hardness torch must break cleanly on updateMining", scene.updateMining(0.016f, hit))
        assertEquals(BlockType.AIR, scene.world.getBlock(torchPos))

        scene.destroySession()
    }

    // =========================================================================
    // ENGINE OPTIMIZATION VERIFICATION TESTS
    // =========================================================================

    @Test
    fun `greedy meshing collapses flat coplanar faces, 12B vertex stride, and CPU array trimming`() {
        assertEquals(12, ChunkMesh.VERTEX_STRIDE_BYTES)

        val world = createDarkStoneWorld(chunksX = 1, chunksY = 1, chunksZ = 1)
        val chunk = world.getChunk(0, 0, 0)!!
        chunk.fill(BlockType.AIR)
        chunk.markCompletelyLit()

        // Create a 4x4 flat stone floor in uniform +16 skylight
        for (x in 4..7) {
            for (z in 4..7) {
                world.setBlock(x, 4, z, BlockType.STONE)
            }
        }

        val pipeline = TexturePipeline(context)
        pipeline.createAtlasBitmap().recycle()
        val headlessBackend = object : GraphicsBackend {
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
            override fun createProgram(vertexSource: String, fragmentSource: String): Int = nextId++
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
        val mesh = ChunkMesh(chunk, headlessBackend)
        mesh.generateMeshData(world, pipeline)

        // Unmerged 4x4 slab has: 16 top + 16 bottom + 4*4 side faces = 48 logical exposed faces!
        assertEquals(48, mesh.opaqueFacesCount)
        // Greedy meshing merges the 4x4 top into 1 quad, 4x4 bottom into 1 quad, and 4 sides into 1 quad each = 6 quads!
        assertEquals("Uniformly lit 4x4x1 stone slab must greedy-merge to 6 quads (1 per face)", 6, mesh.opaqueQuadCount)
        assertEquals(36, mesh.opaqueIndexCount)

        // Uploading with valid GL backend trims CPU vertex/index buffers cleanly
        mesh.uploadCpuMeshToGpu()
        assertTrue("CPU working arrays must be trimmed after uploadCpuMeshToGpu()", mesh.hasTrimmedCpuArrays)
        assertEquals(36, mesh.opaqueIndexCount)
    }

    @Test
    fun `world renderer skips empty chunks and sorts visible chunks front-to-back cleanly`() {
        val world = World(chunksX = 4, chunksY = 2, chunksZ = 1)
        // Make chunk (0,1,0)..(3,1,0) completely empty sky, keep y=0 terrain solid
        for (cx in 0..3) {
            world.getChunk(cx, 1, 0)?.let {
                it.fill(BlockType.AIR)
                it.recalculateEmpty()
            }
        }
        val renderer = WorldRenderer(world)
        val camera = Camera3D(fovDegrees = 65f, nearPlane = 0.1f, farPlane = 200f)
        camera.updateProjection(16f / 9f)
        // Stand at x=4 looking toward +X (chunks cx=0,1,2,3 all ahead)
        camera.setFirstPersonView(posX = 4.0, posY = 12.0, posZ = 8.0, playerPitch = 0f, playerYaw = 90f)

        val visible = renderer.computeVisibleChunks(
            viewProjectionMatrix = camera.viewProjectionMatrix,
            cameraX = camera.eyeX,
            cameraY = camera.eyeY,
            cameraZ = camera.eyeZ,
            sortFrontToBack = true
        )

        assertTrue("Empty sky chunks must be skipped early", renderer.emptySkippedChunksCount >= 4)
        assertTrue(visible.none { it.chunk.isEmpty })
        assertTrue("Must have multiple visible terrain chunks to verify ordering", visible.size >= 2)
        for (i in 1 until visible.size) {
            assertTrue(
                "Visible chunks must be sorted front-to-back (${visible[i - 1].sortDistSq} <= ${visible[i].sortDistSq})",
                visible[i - 1].sortDistSq <= visible[i].sortDistSq + 1e-4
            )
        }
    }

    @Test
    fun `entity renderer frustum-culls and groups by texture, and pickups skip sleeping items`() {
        // 1. Entity frustum culling & texture grouping
        val renderer = EntityRenderer()
        val camera = Camera3D(fovDegrees = 60f, nearPlane = 0.1f, farPlane = 120f)
        camera.updateProjection(16f / 9f)
        camera.setFirstPersonView(posX = 0.0, posY = 5.0, posZ = 10.0, playerPitch = 0f, playerYaw = 0f) // looking -Z

        val stoneA = ItemDropEntity(Vec3(0.0, 5.0, 0.0), itemId = "tessellate:stone")
        val glass = ItemDropEntity(Vec3(1.0, 5.0, 0.0), itemId = "tessellate:glass")
        val stoneB = ItemDropEntity(Vec3(-1.0, 5.0, 0.0), itemId = "tessellate:stone")
        val behindCamera = ItemDropEntity(Vec3(0.0, 5.0, 35.0), itemId = "tessellate:dirt")

        val sorted = renderer.prepareVisibleEntitiesGrouped(
            entities = listOf(stoneA, glass, stoneB, behindCamera),
            viewProjMatrix = camera.viewProjectionMatrix,
            cameraX = camera.eyeX,
            cameraY = camera.eyeY,
            cameraZ = camera.eyeZ
        ) { entity ->
            when ((entity as ItemDropEntity).itemId) {
                "tessellate:stone" -> 10
                "tessellate:glass" -> 20
                else -> 30
            }
        }

        assertEquals(1, renderer.lastCulledEntityCount)
        assertEquals(3, sorted.size)
        assertFalse(sorted.contains(behindCamera))
        // Both stones (key 10) must appear consecutively before glass (key 20)
        assertEquals("tessellate:stone", (sorted[0] as ItemDropEntity).itemId)
        assertEquals("tessellate:stone", (sorted[1] as ItemDropEntity).itemId)
        assertEquals("tessellate:glass", (sorted[2] as ItemDropEntity).itemId)

        // Also check TDD-019 light scaling curve (-16 -> 0.0, 0 -> 0.5, +16 -> 1.0)
        assertEquals(0.0f, EntityRenderer.lightToMultiplier((-16).toByte()), 1e-5f)
        assertEquals(0.5f, EntityRenderer.lightToMultiplier(0.toByte()), 1e-5f)
        assertEquals(1.0f, EntityRenderer.lightToMultiplier(16.toByte()), 1e-5f)

        // 2. checkItemPickups skips sleeping items even if player position overlaps
        val scene = WorldScene()
        scene.startSession(WorldSession(name = "SleepPickup", gamemode = GameMode.SURVIVAL, worldType = WorldType.FLAT, seed = 1L))
        val sleepingDrop = ItemDropEntity(Vec3(scene.player.posX, scene.player.posY + 0.5, scene.player.posZ), "tessellate:stone")
        sleepingDrop.isSleeping = true
        scene.world.spawnEntity(sleepingDrop)
        scene.checkItemPickups()
        assertFalse("Sleeping item drop must not be picked up until woken", sleepingDrop.isRemoved)
        scene.destroySession()
    }

    @Test
    fun `ui batch renderer collapses multi-glyph text into single batch flush`() {
        val font = BitmapFontRenderer(context)
        val batcher = UiBatchRenderer()
        val ortho = Matrix4.create()
        Matrix4.ortho(ortho, 0f, 1280f, 720f, 0f, -1f, 1f)

        batcher.begin(ortho)
        val pushed = font.pushTextQuadsToBatcher(
            batcher = batcher,
            text = "TESSELLATE",
            x = 100f,
            y = 100f,
            scale = 3,
            shadow = true,
            pageHandleResolver = { 42 } // All ASCII glyphs share page 0 texture handle
        )
        // Multiple solid outline/quad elements batched together afterwards
        batcher.pushSolidQuad(10f, 10f, 100f, 4f, 1f, 1f, 1f, 1f)
        batcher.pushSolidQuad(10f, 50f, 100f, 4f, 1f, 1f, 1f, 1f)
        batcher.endFrame()

        assertEquals("10 characters * (shadow + main) = 20 glyph quads pushed", 20, pushed)
        assertEquals(22, batcher.lastFrameBatchedQuadCount)
        assertEquals("20 glyph quads + 2 solid quads must flush in strictly 2 draw batches", 2, batcher.lastFrameFlushCount)
    }

    private fun createDarkStoneWorld(chunksX: Int, chunksY: Int, chunksZ: Int): World {
        val world = World(chunksX = chunksX, chunksY = chunksY, chunksZ = chunksZ)
        for (cx in 0 until chunksX) {
            for (cy in 0 until chunksY) {
                for (cz in 0 until chunksZ) {
                    world.getChunk(cx, cy, cz)?.let {
                        it.fill(BlockType.STONE)
                        it.markCompletelyDark()
                    }
                }
            }
        }
        world.lightQueue.clear()
        return world
    }
}

// --- Merged from Tdd022SpinningItemsMergingAndAsyncPoolTest.kt (6 tests) ---
/**
 * Verification test suite for TDD-022:
 * - Spinning, sine-wave bobbing, and floating ItemDropEntity
 * - Unbounded simulation stack (e.g. 192+) with 64-layer visual cap in EntityRenderer GPU instancing
 * - NHPHP 1.5-block item merging capped at 5 candidate checks per entity per tick
 * - Debug setting "Use Native Memory Pooling" (50 DirectByteBuffers + 1-per-tick Flood GC + fallback)
 * - Bounded ParallelChunkMesher (availableProcessors - 1) + ConcurrentLinkedQueue handoff
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd022SpinningItemsMergingAndAsyncPoolTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AndroidRegistryBootstrap.initialize(context = context, forceReinitialize = true)
        SettingsManager.resolveSettingsFile(context).delete()
        WorldSaveManager.getSavesRootDir(context).deleteRecursively()
        ShadowLog.clear()
    }

    @After
    fun tearDown() {
        SettingsManager.resolveSettingsFile(context).delete()
        WorldSaveManager.getSavesRootDir(context).deleteRecursively()
    }

    @Test
    fun `acceptance 1 dropped item spins on Y axis, bobs with sine wave, and floats`() {
        val world = World(chunksX = 2, chunksY = 2, chunksZ = 2)
        for (x in 0 until 16) {
            for (z in 0 until 16) {
                world.setBlock(x, 4, z, BlockType.STONE)
            }
        }
        val drop = ItemDropEntity(Vec3(8.5, 5.0, 8.5), itemId = "tessellate:stone")
        world.spawnEntity(drop)

        val initialYaw = drop.rotationYawDegrees
        val bobSamples = mutableListOf<Float>()
        repeat(30) {
            world.tickEntities(1f / 30f, 8.5, 8.5)
            bobSamples.add(drop.bobOffsetY)
        }

        assertTrue("Item drop must spin around Y axis over time", drop.rotationYawDegrees > initialYaw)
        assertTrue(
            "Item drop must stay floating above its floor block",
            bobSamples.all { it > 0.0f }
        )
        val minBob = bobSamples.minOrNull()!!
        val maxBob = bobSamples.maxOrNull()!!
        assertTrue("Sine wave bobbing must oscillate smoothly (${maxBob - minBob})", (maxBob - minBob) > 0.03f)

        // Stack count persists cleanly through EntityPersistenceRegistry
        val bigDrop = ItemDropEntity(Vec3(8.5, 5.0, 8.5), itemId = "tessellate:stone", count = 192)
        val saved = EntityPersistenceRegistry.serialize(bigDrop)
        val restored = EntityPersistenceRegistry.deserialize(saved) as? ItemDropEntity
        assertNotNull(restored)
        assertEquals(192, restored!!.count)
    }

    @Test
    fun `acceptance 2 five identical drops within 1_5 blocks fuse into one entity and distinct or far drops stay separate`() {
        val engine = TessellateEngine(context)
        val scene = engine.worldScene
        try {
            scene.world.clearEntities()
            scene.player.posX = 50.0
            scene.player.posZ = 50.0

            // Spawn 5 identical stone drops within 1.5 blocks of (8.5, 8.0, 8.5)
            val nearbyDrops = listOf(
                ItemDropEntity(Vec3(8.2, 8.0, 8.5), "tessellate:stone"),
                ItemDropEntity(Vec3(8.5, 8.0, 8.5), "tessellate:stone"),
                ItemDropEntity(Vec3(8.8, 8.0, 8.6), "tessellate:stone"),
                ItemDropEntity(Vec3(9.1, 8.0, 8.5), "tessellate:stone"),
                ItemDropEntity(Vec3(9.3, 8.0, 8.7), "tessellate:stone")
            )
            // 1 different item type nearby + 1 identical item further than 1.5 blocks
            val dirtNearby = ItemDropEntity(Vec3(8.5, 8.0, 8.5), "tessellate:dirt")
            val farStone = ItemDropEntity(Vec3(12.0, 8.0, 8.5), "tessellate:stone")

            (nearbyDrops + dirtNearby + farStone).forEach { scene.world.spawnEntity(it) }

            repeat(3) {
                scene.update(1f / 60f)
            }

            val survivingDrops = scene.world.entities.filterIsInstance<ItemDropEntity>().filter { !it.isRemoved }
            assertEquals("5 identical nearby + 1 dirt + 1 far stone = 3 surviving entities", 3, survivingDrops.size)

            val mergedStone = survivingDrops.first { it.itemId.equals("tessellate:stone", true) && it.position.x < 10.0 }
            assertEquals(5, mergedStone.count)
            assertTrue(survivingDrops.any { it === dirtNearby && it.count == 1 })
            assertTrue(survivingDrops.any { it === farStone && it.count == 1 })
        } finally {
            scene.destroySession()
        }
    }

    @Test
    fun `nhphp merge caps candidate checks per entity per tick to 5 and supports 192+ simulation stack pickup`() {
        val engine = TessellateEngine(context)
        val scene = engine.worldScene
        try {
            scene.world.clearEntities()
            scene.player.posX = 50.0
            scene.player.posZ = 50.0

            // Place 12 non-matching alternating or tightly packed drops within dx <= 1.5
            for (i in 0 until 12) {
                val id = if (i % 2 == 0) "tessellate:stone" else "tessellate:dirt"
                scene.world.spawnEntity(ItemDropEntity(Vec3(8.0 + i * 0.05, 8.0, 8.5), id))
            }
            scene.mergeNearbyItemDrops()
            // Each of the <= 12 entities may check at most 5 nearby candidates -> total <= 12 * 5
            assertTrue(
                "Total merge candidate checks (${scene.lastMergeCandidateChecks}) must respect max 5 checks per entity",
                scene.lastMergeCandidateChecks <= 12 * 5
            )

            // Unlimited simulation stack (192 items in 1 entity) fills multiple inventory slots on pickup
            scene.world.clearEntities()
            val megaDrop = ItemDropEntity(Vec3(8.5, 6.0, 8.5), "tessellate:stone", count = 192)
            scene.world.spawnEntity(megaDrop)
            scene.player.posX = 8.5
            scene.player.posY = 6.0
            scene.player.posZ = 8.5
            scene.checkItemPickups()

            assertTrue(megaDrop.isRemoved)
            assertEquals(192, scene.player.inventory.getTotalCount("tessellate:stone"))
        } finally {
            scene.destroySession()
        }
    }

    @Test
    fun `gpu instancing builder caps visual stack layers at 64 for 192+ stacks with offset spinning transforms`() {
        val renderer = EntityRenderer()
        val pipeline = TexturePipeline(context)
        for (id in TextureConstants.ALL_BLOCK_IDS) {
            pipeline.loadTexture(id, TextureConstants.getAssetPath(id))
        }
        pipeline.createAtlasBitmap().recycle()

        val world = World(chunksX = 1, chunksY = 1, chunksZ = 1)
        val megaDrop = ItemDropEntity(Vec3(8.5, 8.0, 8.5), itemId = "tessellate:stone", count = 192)
        megaDrop.tick(world, 0.5f) // Advance rotation & sine bobbing

        assertEquals(64, EntityRenderer.computeRenderLayerCount(192))
        assertEquals(1, EntityRenderer.computeRenderLayerCount(1))

        val totalInstances = renderer.buildInstancedDropData(
            visibleEntities = listOf(megaDrop),
            texturePipeline = pipeline,
            world = world,
            useAtlasUvs = true
        )

        assertEquals("192 simulation stack must emit strictly 64 GPU instances", 64, totalInstances)
        assertEquals(64, renderer.lastRenderedInstanceCount)

        val first = FloatArray(12)
        val second = FloatArray(12)
        renderer.getStagingInstanceValues(0, first)
        renderer.getStagingInstanceValues(1, second)

        // Offset positions & Y rotations must differ between layer 0 and layer 1
        assertNotEquals(first[0], second[0], 1e-5f)
        assertNotEquals(first[3], second[3], 1e-5f)
        assertTrue("Atlas UV span must be valid", first[10] > first[8])
    }

    @Test
    fun `acceptance 3-4 native memory pool preallocates 50 buffers, flood gc reclaims 1 per tick safely, and debug toggle switches cleanly`() {
        val warnings = mutableListOf<String>()
        val pool = NativeBufferPool(
            capacity = 50,
            defaultBufferBytes = 4096,
            onWarning = { warnings.add(it) }
        )
        assertFalse(pool.isEnabled)
        assertNull("Disabled pool must return null for JVM heap fallback", pool.borrowBuffer(256))

        // Enable pool -> pre-allocates strictly 50 DirectByteBuffers
        pool.setEnabled(true)
        assertTrue(pool.isInitialized)
        assertEquals(50, pool.availableCount)
        assertEquals(0, pool.inFlightCount)

        val borrowedList = mutableListOf<ByteBuffer>()
        repeat(5) { idx ->
            val buf = pool.borrowBuffer(512)
            assertNotNull(buf)
            assertTrue("Pooled buffer must be direct native memory", buf!!.isDirect)
            pool.markUploaded(buf, uploadedFrameIndex = 10L + idx)
            borrowedList.add(buf)
        }
        assertEquals(45, pool.availableCount)
        assertEquals(5, pool.inFlightCount)

        // Safety guard: same frame index must NOT reclaim buffers still in GPU use
        assertFalse(pool.floodGcTick(currentFrameIndex = 10L))
        assertEquals(45, pool.availableCount)

        // Continuous Flood GC: strictly 1 buffer reclaimed per tick when currentFrame > uploadedFrame
        assertTrue(pool.floodGcTick(currentFrameIndex = 11L)) // reclaims frame 10
        assertEquals(46, pool.availableCount)
        assertEquals(4, pool.inFlightCount)

        assertFalse("Frame 11 uploaded == current 11 must wait", pool.floodGcTick(currentFrameIndex = 11L))
        assertTrue(pool.floodGcTick(currentFrameIndex = 20L)) // reclaims ONLY 1 (frame 11), NOT a batch sweep!
        assertEquals(47, pool.availableCount)
        assertEquals(3, pool.inFlightCount)

        // Exhaust remaining 47 buffers -> 51st borrow invokes warning callback and falls back cleanly
        while (pool.availableCount > 0) {
            val b = pool.borrowBuffer(256)
            assertNotNull(b)
            pool.markUploaded(b!!, 100L)
        }
        assertEquals(0, pool.availableCount)
        val exhausted = pool.borrowBuffer(256)
        assertNull("Exhausted pool must return null for JVM fallback", exhausted)
        assertEquals(1L, pool.exhaustedWarningCount)
        assertEquals(1L, pool.fallbackCount)
        assertTrue(warnings.any { it.contains("NativeBufferPool exhausted") })

        // Verify Debug Options toggle UI & persistence wiring
        val engine = TessellateEngine(context)
        engine.onSurfaceChanged(1920, 1080)
        try {
            engine.settingsRegistry.setValue("tessellate:enable_debug_options", true)
            engine.setAppState(AppState.DEBUG_OPTIONS)
            val screen = engine.uiRenderer.settingsScreen
            screen.selectCategory(VanillaSettingsRegistrar.CAT_DEBUG_RENDERING)

            val row = screen.getVisibleRows().firstOrNull { it.definition.id == "tessellate:debug_native_memory_pooling" }
            assertNotNull("Use Native Memory Pooling toggle must appear in Debug Rendering", row)
            assertEquals("Use Native Memory Pooling", row!!.definition.label)
            assertFalse(engine.worldScene.worldRenderer.useNativeMemoryPooling)

            // Toggle ON
            val tapX = row.actionButton!!.rect.centerX()
            val tapY = row.actionButton!!.rect.centerY()
            val down = android.view.MotionEvent.obtain(0L, SystemClock.uptimeMillis(), android.view.MotionEvent.ACTION_DOWN, tapX, tapY, 0)
            val up = android.view.MotionEvent.obtain(0L, SystemClock.uptimeMillis() + 20, android.view.MotionEvent.ACTION_UP, tapX, tapY, 0)
            engine.onTouchEvent(down)
            engine.onTouchEvent(up)
            down.recycle()
            up.recycle()

            assertTrue(engine.currentSettings.useNativeMemoryPooling)
            assertTrue(engine.worldScene.worldRenderer.useNativeMemoryPooling)
            assertEquals(50, engine.worldScene.worldRenderer.nativeBufferPool.availableCount)

            // Toggle OFF -> game keeps running cleanly falling back to JVM staging
            engine.settingsRegistry.setValue("tessellate:debug_native_memory_pooling", false)
            assertFalse(engine.worldScene.worldRenderer.useNativeMemoryPooling)
            val pipeline = TexturePipeline(context)
            engine.worldScene.worldRenderer.updateMeshes(pipeline, uploadToGpu = false)
        } finally {
            engine.worldScene.destroySession()
            pool.release()
        }
    }

    @Test
    fun `parallel chunk mesher in core bounds threads and emits raw FloatArray ChunkMeshOutput via ConcurrentLinkedQueue`() {
        val expectedWorkers = (Runtime.getRuntime().availableProcessors() - 1).coerceAtLeast(1)
        val mesher = ParallelChunkMesher()
        assertEquals(expectedWorkers, mesher.workerThreadCount)

        val world = World(chunksX = 1, chunksY = 1, chunksZ = 1)
        val chunk = world.getChunk(0, 0, 0)!!
        chunk.setBlock(4, 4, 4, BlockType.STONE)
        chunk.markDirty()

        val pipeline = TexturePipeline(context)
        for (id in TextureConstants.ALL_BLOCK_IDS) {
            pipeline.loadTexture(id, TextureConstants.getAssetPath(id))
        }
        pipeline.createAtlasBitmap().recycle()

        val mesh = ChunkMesh(chunk)
        try {
            assertTrue(mesher.submitDirtyChunk(chunk, world, pipeline, forceRebuild = true))

            val deadlineMs = System.currentTimeMillis() + 5000L
            var completed: ChunkMeshOutput? = null
            while (completed == null && System.currentTimeMillis() < deadlineMs) {
                completed = mesher.pollCompletedMesh()
                if (completed == null) {
                    Thread.sleep(10)
                }
            }
            assertNotNull("Core parallel mesher must push raw FloatArray output to ConcurrentLinkedQueue", completed)
            assertEquals(chunk, completed!!.chunk)
            assertTrue("Worker output must contain raw FloatArray vertex data", completed.opaqueVertices.isNotEmpty())
            assertFalse(chunk.needsMeshRebuild)

            mesh.applyMeshOutput(completed, pipeline)
            assertTrue("ChunkMesh must apply core FloatArray geometry cleanly", mesh.indexCount > 0)
        } finally {
            mesher.shutdown()
        }
    }
}

// --- Merged from Tdd023FarLandsAndFilteringTest.kt (5 tests) ---
/**
 * Verification test suite for TDD-023: Far Lands Fix (Precision, Camera-Relative Rendering,
 * Mipmapping/Anisotropic Filtering Settings, & /fpptest Command).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd023FarLandsAndFilteringTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AndroidRegistryBootstrap.initialize(context = context, forceReinitialize = true)
        SettingsManager.resolveSettingsFile(context).delete()
        WorldSaveManager.getSavesRootDir(context).deleteRecursively()
    }

    @After
    fun tearDown() {
        SettingsManager.resolveSettingsFile(context).delete()
        WorldSaveManager.getSavesRootDir(context).deleteRecursively()
    }

    // =========================================================================
    // 1. CPU 64-BIT DOUBLE PRECISION & NOISE / PHYSICS / RAYCAST AT EXTREME COORDS
    // =========================================================================

    @Test
    fun `acceptance 1 player walks smoothly with double precision at 16 million blocks`() {
        val world = World(
            session = WorldSession("Far16M", GameMode.CREATIVE, WorldType.FLAT, 42L),
            renderDistance = 1,
            heightChunks = 8
        )
        try {
            val baseX = 16_000_000
            val baseZ = 16_000_000
            val cx = baseX shr 4
            val cz = baseZ shr 4
            for (dx in -1..1) {
                for (dz in -1..1) {
                    world.ensureChunkColumnLoadedSync(cx + dx, cz + dz)
                }
            }

            // Flat world grass floor is at Y=11 (WorldGenRegistry.FLAT_GRASS_Y) -> player stands cleanly at Y=12.0
            val player = Player(posX = baseX + 0.5, posY = 12.0, posZ = baseZ + 0.5)
            player.yaw = 90f // +X
            player.pitch = 0f

            val startX = player.posX
            repeat(10) {
                player.update(0.016f, world, moveForward = 1f, moveStrafe = 0f, crouchInput = false)
            }
            val moved = player.posX - startX
            assertTrue("Player must walk smoothly at 16M blocks (moved=$moved)", moved > 0.4)
            assertTrue("Player must remain grounded on flat terrain at 16M", player.isGrounded)
            assertEquals(12.0, player.posY, 1e-4)

            // Verify PerlinNoise retains fine sub-block Double variation at 16M and 500M
            val n1 = PerlinNoise.noise2D(seed = 1337L, x = 16_000_000.0 * 0.015, z = 16_000_000.0 * 0.015)
            val n2 = PerlinNoise.noise2D(seed = 1337L, x = 16_000_001.0 * 0.015, z = 16_000_000.0 * 0.015)
            assertNotEquals("PerlinNoise at 16M must vary across adjacent blocks", n1, n2, 1e-9)

            val heights500M = (0 until 32).map { dx ->
                SurfacePass.computeSurfaceY(1337L, 500_000_000 + dx, 24)
            }.toSet()
            assertTrue("Terrain heights at 500M blocks must still vary naturally", heights500M.size > 1)

            // Verify raycast hits block placed in air at 16,000,000+
            val targetPos = BlockPos(baseX + 3, 13, baseZ)
            assertTrue(world.setBlock(targetPos, BlockType.STONE))
            val hit = world.raycast(
                originX = baseX + 0.5,
                originY = 13.5,
                originZ = baseZ + 0.5,
                dirX = 1.0,
                dirY = 0.0,
                dirZ = 0.0,
                maxDistance = 6.0
            )
            assertNotNull("Raycast must succeed at 16M blocks", hit)
            assertEquals(targetPos, hit!!.blockPos)
        } finally {
            world.shutdownStreaming()
        }
    }

    @Test
    fun `extreme positive and negative chunk coordinates store blocks independently without key collision`() {
        val world = World(
            session = WorldSession("ExtremeKeys", GameMode.CREATIVE, WorldType.FLAT, 99L),
            renderDistance = 1,
            heightChunks = 8
        )
        try {
            val coords = listOf(
                0 to 0,
                1_000_000 to 1_000_000,
                -1_000_000 to -1_000_000,
                31_250_000 to 0,
                -31_250_000 to 0
            )
            val blocks = listOf(
                BlockType.STONE,
                BlockType.DIRT,
                BlockType.SAND,
                BlockType.OAK_LOG,
                BlockType.COBBLESTONE
            )
            coords.forEachIndexed { idx, (cx, cz) ->
                world.ensureChunkColumnLoadedSync(cx, cz)
                assertTrue(world.setBlock(BlockPos(cx * 16 + 3, 20, cz * 16 + 7), blocks[idx]))
            }
            coords.forEachIndexed { idx, (cx, cz) ->
                assertEquals(
                    "Chunk ($cx, $cz) must preserve its own block without key collision",
                    blocks[idx],
                    world.getBlock(BlockPos(cx * 16 + 3, 20, cz * 16 + 7))
                )
            }
        } finally {
            world.shutdownStreaming()
        }
    }

    // =========================================================================
    // 2. CAMERA-RELATIVE RENDERING AT ~500 MILLION BLOCKS
    // =========================================================================

    @Test
    fun `acceptance 2 camera-relative rendering keeps GPU viewMatrix at origin and chunk or entity offsets local at 500M`() {
        val extremeX = 522_816_000.5 // ~522.8M blocks (far past 32-bit float precision limit)
        val extremeZ = 24.5
        val eyeY = 13.62 // Standing eye height above FLAT_GRASS_Y (11)

        val camera = Camera3D(fovDegrees = 65f, nearPlane = 0.1f, farPlane = 180f)
        camera.updateProjection(16f / 9f)
        camera.setFirstPersonView(extremeX, eyeY, extremeZ, playerPitch = 0f, playerYaw = 90f) // looking +X

        // Double eye coordinates retain exact fractional 0.5 offset where Float would snap by 32+ blocks
        assertEquals(extremeX, camera.eyeX, 1e-9)
        assertEquals(eyeY, camera.eyeY, 1e-9)
        assertEquals(extremeZ, camera.eyeZ, 1e-9)

        // Compare viewMatrix against an identical orientation at (0, 0, 0) -> must match exactly!
        val originCam = Camera3D(fovDegrees = 65f, nearPlane = 0.1f, farPlane = 180f)
        originCam.updateProjection(16f / 9f)
        originCam.setFirstPersonView(0.0, 0.0, 0.0, playerPitch = 0f, playerYaw = 90f)
        for (i in 0 until 16) {
            assertEquals(
                "Camera-relative viewMatrix[$i] at 522M must equal origin viewMatrix[$i]",
                originCam.viewMatrix[i],
                camera.viewMatrix[i],
                1e-5f
            )
        }

        // Camera-relative frustum culling & chunk origin subtraction at 522M blocks
        val world = World(
            session = WorldSession("Far522M", GameMode.CREATIVE, WorldType.FLAT, 7L),
            renderDistance = 1,
            heightChunks = 8
        )
        try {
            val baseCx = (522_816_000L shr 4)
            val baseCz = (24L shr 4)
            world.ensureChunkColumnLoadedSync(baseCx + 1, baseCz)
            world.ensureChunkColumnLoadedSync(baseCx - 1, baseCz)

            val pipeline = TexturePipeline(context)
            val renderer = WorldRenderer(world)
            renderer.updateMeshes(pipeline, uploadToGpu = false)

            val visible = renderer.computeVisibleChunks(
                camera.viewProjectionMatrix,
                camera.eyeX,
                camera.eyeY,
                camera.eyeZ
            )
            assertTrue("Chunk ahead (+X) at 522M must pass camera-relative frustum culling", visible.any { it.chunk.chunkX == baseCx + 1L })
            assertFalse("Chunk behind (-X) at 522M must be frustum culled", visible.any { it.chunk.chunkX == baseCx - 1L })

            val frontMesh = visible.first { it.chunk.chunkX == baseCx + 1L }
            val relOriginX = (frontMesh.originX - camera.eyeX).toFloat()
            val relOriginY = (frontMesh.originY - camera.eyeY).toFloat()
            val relOriginZ = (frontMesh.originZ - camera.eyeZ).toFloat()
            assertTrue("Camera-relative chunk originX must be small local float ($relOriginX)", abs(relOriginX) < 64f)
            assertTrue("Camera-relative chunk originY must be small local float ($relOriginY)", abs(relOriginY) < 128f)
            assertTrue("Camera-relative chunk originZ must be small local float ($relOriginZ)", abs(relOriginZ) < 64f)

            // Verify exact sub-block precision is preserved in the local float offset
            val expectedRelX = ((baseCx + 1) * 16.0 - extremeX).toFloat()
            assertEquals(expectedRelX, relOriginX, 1e-5f)

            // Verify EntityRenderer instancing outputs small camera-relative entity coordinates at 522M
            val drop = ItemDropEntity(Vec3(extremeX + 2.25, 5.0, extremeZ - 1.5), itemId = "tessellate:stone")
            val entityRenderer = EntityRenderer()
            val count = entityRenderer.buildInstancedDropData(
                visibleEntities = listOf(drop),
                texturePipeline = pipeline,
                world = world,
                useAtlasUvs = true,
                cameraX = camera.eyeX,
                cameraY = camera.eyeY,
                cameraZ = camera.eyeZ
            )
            assertEquals(1, count)
            val instance = FloatArray(12)
            entityRenderer.getStagingInstanceValues(0, instance)
            assertEquals(2.25f, instance[0], 1e-4f)
            assertEquals(-1.5f, instance[2], 1e-4f)
        } finally {
            world.shutdownStreaming()
        }
    }

    // =========================================================================
    // 3. MIPMAPPING & ANISOTROPIC FILTERING + SETTINGS MENU
    // =========================================================================

    @Test
    fun `texture pipeline configures mipmapping and anisotropic filtering and settings toggles persist`() {
        assertEquals(GLES30.GL_LINEAR_MIPMAP_LINEAR, TexturePipeline.ATLAS_MIN_FILTER)
        assertEquals("GL_EXT_texture_filter_anisotropic", TexturePipeline.EXT_TEXTURE_FILTER_ANISOTROPIC)
        assertEquals(8.0f, TexturePipeline.TARGET_ANISOTROPY, 1e-4f)

        val pipeline = TexturePipeline(context)
        assertTrue(pipeline.mipmappingEnabled)
        assertTrue(pipeline.anisotropicFilteringEnabled)
        assertEquals(GLES30.GL_LINEAR_MIPMAP_LINEAR, pipeline.computeEffectiveAtlasMinFilter())

        // Disabling mipmapping switches atlas min filter to non-mipmapped filter mode
        pipeline.mipmappingEnabled = false
        pipeline.filterMode = TextureFilterMode.NEAREST
        assertEquals(GLES30.GL_NEAREST, pipeline.computeEffectiveAtlasMinFilter())
        pipeline.filterMode = TextureFilterMode.LINEAR
        assertEquals(GLES30.GL_LINEAR, pipeline.computeEffectiveAtlasMinFilter())

        // Anisotropy calculation clamps to hardware max cleanly when supported
        val supportedField = TexturePipeline::class.java.getDeclaredField("isAnisotropicSupported").apply {
            isAccessible = true
        }
        supportedField.setBoolean(pipeline, true)
        assertEquals(8.0f, pipeline.computeEffectiveAnisotropy(16.0f), 1e-4f)
        assertEquals(4.0f, pipeline.computeEffectiveAnisotropy(4.0f), 1e-4f)
        pipeline.anisotropicFilteringEnabled = false
        assertEquals(1.0f, pipeline.computeEffectiveAnisotropy(16.0f), 1e-4f)

        // Settings menu integration & persistence
        val engine = TessellateEngine(context)
        awaitJob(engine.initialSettingsLoadJob)
        engine.onSurfaceChanged(1920, 1080)
        try {
            assertTrue(engine.currentSettings.mipmapping)
            assertTrue(engine.currentSettings.anisotropicFiltering)
            assertTrue(engine.texturePipeline.mipmappingEnabled)
            assertTrue(engine.texturePipeline.anisotropicFilteringEnabled)

            engine.openSettingsFrom(AppState.MENU)
            val screen = engine.uiRenderer.settingsScreen
            screen.selectCategory(VanillaSettingsRegistrar.CAT_VIDEO)
            val videoIds = screen.getVisibleRows().map { it.definition.id }
            assertTrue("Mipmapping toggle must appear in Video settings", videoIds.contains("tessellate:mipmapping"))
            assertTrue("Anisotropic Filtering toggle must appear in Video settings", videoIds.contains("tessellate:anisotropic_filtering"))

            assertTrue(engine.settingsRegistry.setValue("tessellate:mipmapping", false).isValid)
            assertTrue(engine.settingsRegistry.setValue("tessellate:anisotropic_filtering", false).isValid)
            assertFalse(engine.texturePipeline.mipmappingEnabled)
            assertFalse(engine.texturePipeline.anisotropicFilteringEnabled)
            engine.settingsManager.lastSaveJob?.let { awaitJob(it) }
        } finally {
            engine.worldScene.destroySession()
        }

        val restarted = TessellateEngine(context)
        awaitJob(restarted.initialSettingsLoadJob)
        try {
            assertFalse(restarted.currentSettings.mipmapping)
            assertFalse(restarted.currentSettings.anisotropicFiltering)
            assertFalse(restarted.texturePipeline.mipmappingEnabled)
            assertFalse(restarted.texturePipeline.anisotropicFilteringEnabled)
        } finally {
            restarted.worldScene.destroySession()
        }
    }

    // =========================================================================
    // 4. DEBUG COMMAND /fpptest
    // =========================================================================

    @Test
    fun `fpptest command multiplies 1 or 2 axes by 32676 and rejects invalid arguments`() {
        assertNotNull("fpptest command must be loaded from commands/fpptest.json", CommandRegistry.get("fpptest"))

        val engine = TessellateEngine(context)
        awaitJob(engine.initialSettingsLoadJob)
        try {
            val player = engine.worldScene.player
            player.posX = 100.0
            player.posY = 70.0
            player.posZ = -50.0
            player.updateBoundingBox()

            // Single axis X
            val resX = engine.executeCommand("/fpptest X")
            assertTrue("Expected /fpptest X to succeed: ${resX.message}", resX.success)
            assertEquals(100.0 * 32676.0, player.posX, 1e-6)
            assertEquals(70.0, player.posY, 1e-6)
            assertEquals(-50.0, player.posZ, 1e-6)
            assertEquals(player.posX, engine.camera.eyeX, 1e-6)

            // Reset and test two axes (lowercase x z)
            player.posX = 16.0
            player.posY = 70.0
            player.posZ = -10.0
            val resXZ = engine.executeCommand("/fpptest x z")
            assertTrue("Expected /fpptest x z to succeed: ${resXZ.message}", resXZ.success)
            assertEquals(16.0 * 32676.0, player.posX, 1e-6)
            assertEquals(70.0, player.posY, 1e-6)
            assertEquals(-10.0 * 32676.0, player.posZ, 1e-6)

            // Y axis stays multiplied without being clamped to world height in infinite mode
            val resY = engine.executeCommand("/fpptest Y")
            assertTrue(resY.success)
            assertEquals(70.0 * 32676.0, player.posY, 1e-6)

            // Error cases leave player unchanged
            val snapX = player.posX
            val snapY = player.posY
            val snapZ = player.posZ
            assertFalse(engine.executeCommand("/fpptest").success)
            assertFalse(engine.executeCommand("/fpptest W").success)
            assertFalse(engine.executeCommand("/fpptest X X").success)
            assertFalse(engine.executeCommand("/fpptest X Y Z").success)
            assertEquals(snapX, player.posX, 1e-9)
            assertEquals(snapY, player.posY, 1e-9)
            assertEquals(snapZ, player.posZ, 1e-9)
        } finally {
            engine.worldScene.destroySession()
        }
    }

    private fun awaitJob(job: Job, timeoutMs: Long = 5000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!job.isCompleted && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(5)
        }
        ShadowLooper.idleMainLooper()
        assertTrue("Expected coroutine Job to finish within ${timeoutMs}ms", job.isCompleted)
    }
}
