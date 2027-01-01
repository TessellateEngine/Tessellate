// Total tests in this file: 20
package com.nitrous.tessellate

import android.content.Context
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.command.CommandConsole
import com.nitrous.tessellate.command.CommandRegistry
import com.nitrous.tessellate.command.JsonCommand
import com.nitrous.tessellate.core.AppState
import com.nitrous.tessellate.core.SceneMode
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.entity.Entity
import com.nitrous.tessellate.entity.ItemDropEntity
import com.nitrous.tessellate.item.ItemStack
import com.nitrous.tessellate.math.AABB
import com.nitrous.tessellate.math.Vec3
import com.nitrous.tessellate.modding.ModPackageFormat
import com.nitrous.tessellate.modding.ModScanner
import com.nitrous.tessellate.player.Player
import com.nitrous.tessellate.registry.AndroidRegistryBootstrap
import com.nitrous.tessellate.registry.CommandDefinitionJson
import com.nitrous.tessellate.registry.RegistryFrozenException
import com.nitrous.tessellate.save.EntityPersistenceRegistry
import com.nitrous.tessellate.save.TmcfContainerStore
import com.nitrous.tessellate.save.TmcfFormat
import com.nitrous.tessellate.save.TmcfPos
import com.nitrous.tessellate.save.TmcfReadOutcome
import com.nitrous.tessellate.save.WorldSaveData
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.scene.WorldScene
import com.nitrous.tessellate.settings.GameSettings
import com.nitrous.tessellate.settings.SettingsManager
import com.nitrous.tessellate.storage.AndroidWorldStorage
import com.nitrous.tessellate.storage.WorldStorage
import com.nitrous.tessellate.texture.TextureConstants
import com.nitrous.tessellate.texture.TexturePipeline
import com.nitrous.tessellate.ui.CreateWorldField
import com.nitrous.tessellate.ui.UiLayoutLoader
import com.nitrous.tessellate.ui.model.UiLayoutParser
import com.nitrous.tessellate.world.BlockPos
import com.nitrous.tessellate.world.BlockType
import com.nitrous.tessellate.world.Chunk
import com.nitrous.tessellate.world.ChunkPos
import com.nitrous.tessellate.world.Direction
import com.nitrous.tessellate.world.GameMode
import com.nitrous.tessellate.world.RaycastHit
import com.nitrous.tessellate.world.World
import com.nitrous.tessellate.world.WorldRenderer
import com.nitrous.tessellate.world.WorldSession
import com.nitrous.tessellate.world.WorldType
import com.nitrous.tessellate.worldgen.BasePass
import com.nitrous.tessellate.worldgen.CavePass
import com.nitrous.tessellate.worldgen.OrePass
import com.nitrous.tessellate.worldgen.StructoidSizeChunks
import com.nitrous.tessellate.worldgen.SurfacePass
import com.nitrous.tessellate.worldgen.TreeFeaturePass
import com.nitrous.tessellate.worldgen.WorldGenRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.floor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

// --- Merged from Tdd013AtomicLasagnaTest.kt (7 tests) ---
/**
 * Verification test suite for TDD-013: The Atomic Lasagna (Infinite World, Structoids, & Mod Commands).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd013AtomicLasagnaTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AndroidRegistryBootstrap.initialize(context = context, forceReinitialize = true)
    }

    @After
    fun tearDown() {
        AndroidRegistryBootstrap.initialize(context = context, forceReinitialize = true)
    }

    // =========================================================================
    // ACCEPTANCE TEST 1: VANILLA ATOMIC LASAGNA PASSES, HILLS, CAVES, ORES, TREES
    // =========================================================================

    @Test
    fun `vanilla worldgen passes register sorted by priority and freeze cleanly`() {
        assertTrue(WorldGenRegistry.isFrozen)
        val passes = WorldGenRegistry.getPasses()
        assertEquals(
            listOf(0, 10, 30, 40, 50, 60),
            passes.map { it.priority }
        )
        assertTrue(passes[0] is BasePass)
        assertTrue(passes[1] is SurfacePass)
        assertTrue(passes[2] is CavePass)
        assertTrue(passes[4] is OrePass)
        assertTrue(passes[5] is TreeFeaturePass)

        assertThrows(RegistryFrozenException::class.java) {
            WorldGenRegistry.register(BasePass(id = "mod:late_pass", priority = 99))
        }
    }

    @Test
    fun `infinite world generates rolling hills with grass dirt stone ore caves and oak trees`() {
        val world = World(seed = 1337L, renderDistance = 4, heightChunks = 8)
        try {
            assertTrue(world.isInfinite)
            assertEquals(128, world.sizeY)

            val surfaceY = SurfacePass.computeSurfaceY(world.seed, 24, 24)
            assertTrue("Surface Y=$surfaceY must be in 40..80", surfaceY in 40..80)

            val player = Player()
            player.spawnAtSurface(world, 24.5, 24.5)
            assertTrue("Player must spawn atop terrain hill/tree >= 40", player.posY >= 40.0)

            var foundGrass = false
            var foundDirt = false
            var foundStone = false
            var foundOreCobblestone = false
            var foundCaveAirBelowSurface = false
            var foundOakLog = false
            var foundLeaves = false

            for (cx in 0..4) {
                for (cz in 0..4) {
                    world.ensureChunkColumnLoadedSync(cx, cz)
                }
            }

            for (wx in 0 until 80) {
                for (wz in 0 until 80) {
                    val colSurface = SurfacePass.computeSurfaceY(world.seed, wx, wz)
                    for (wy in 10 until 90) {
                        val b = world.getBlock(wx, wy, wz)
                        when (b) {
                            BlockType.GRASS -> foundGrass = true
                            BlockType.DIRT -> foundDirt = true
                            BlockType.STONE -> foundStone = true
                            BlockType.COBBLESTONE -> foundOreCobblestone = true
                            BlockType.OAK_LOG -> foundOakLog = true
                            BlockType.LEAVES -> foundLeaves = true
                            BlockType.AIR -> {
                                if (wy < colSurface - 6 && wy < CavePass.MAX_CAVE_Y) {
                                    foundCaveAirBelowSurface = true
                                }
                            }
                        }
                    }
                }
            }

            assertTrue("Must contain grass surface blocks", foundGrass)
            assertTrue("Must contain dirt sub-surface layers", foundDirt)
            assertTrue("Must contain stone bedrock layers", foundStone)
            assertTrue("Must contain cobblestone ore replacements", foundOreCobblestone)
            assertTrue("Must contain carved underground caves below Y=60", foundCaveAirBelowSurface)
            assertTrue("Must spawn oak_log tree trunks", foundOakLog)
            assertTrue("Must spawn 3x3 leaves canopies", foundLeaves)

            var verifiedFullTree = false
            outer@ for (wx in 2 until 78) {
                for (wz in 2 until 78) {
                    val rootY = SurfacePass.computeSurfaceY(world.seed, wx, wz)
                    if (world.getBlock(wx, rootY, wz) == BlockType.GRASS &&
                        world.getBlock(wx, rootY + 1, wz) == BlockType.OAK_LOG
                    ) {
                        var trunkCount = 0
                        for (ty in (rootY + 1)..(rootY + 6)) {
                            if (world.getBlock(wx, ty, wz) == BlockType.OAK_LOG) trunkCount++
                        }
                        val hasCanopy = world.getBlock(wx + 1, rootY + trunkCount, wz) == BlockType.LEAVES &&
                            world.getBlock(wx - 1, rootY + trunkCount, wz + 1) == BlockType.LEAVES &&
                            world.getBlock(wx, rootY + trunkCount + 1, wz) == BlockType.LEAVES
                        if (trunkCount in 4..6 && hasCanopy) {
                            verifiedFullTree = true
                            break@outer
                        }
                    }
                }
            }
            assertTrue("Trees must have 4-6 block oak_log trunk and 3x3 leaves canopy", verifiedFullTree)
        } finally {
            world.shutdownStreaming()
        }
    }

    // =========================================================================
    // ACCEPTANCE TEST 2: INFINITE WALKING & ASYNC CHUNK STREAMING
    // =========================================================================

    @Test
    fun `infinite world streams chunks asynchronously on Dispatchers Default and unloads distant chunks`() = runBlocking {
        val world = World(seed = 1337L, renderDistance = 4, heightChunks = 8)
        val renderer = WorldRenderer(world)
        val pipeline = TexturePipeline(context)
        for (id in TextureConstants.ALL_BLOCK_IDS) {
            pipeline.loadTexture(id, TextureConstants.getAssetPath(id))
        }
        pipeline.createAtlasBitmap().recycle()

        try {
            val initialJob = world.streamChunksAround(
                playerX = 24.5,
                playerZ = 24.5,
                meshPrebuilder = pipeline,
                ioDispatcher = Dispatchers.Default,
                forceCheck = true
            )
            assertNotNull(initialJob)
            initialJob!!.join()

            assertEquals((2 * 4 + 1) * (2 * 4 + 1) * 8, world.getLoadedChunkCount())
            assertTrue(world.asyncGeneratedChunksCount.get() > 0)
            renderer.updateMeshes(pipeline, uploadToGpu = false)
            assertEquals(world.getLoadedChunkCount(), renderer.getChunkMeshes().size)

            val player = Player(posX = 400.5, posY = 90.0, posZ = -200.5)
            player.update(deltaTime = 0.05f, world = world, moveForward = 1f, moveStrafe = 0f, crouchInput = false)
            assertTrue("Infinite world must NOT clamp player posX to 48", player.posX > 395.0)
            assertTrue("Infinite world must NOT clamp player posZ to >= 0", player.posZ < -195.0)

            val moveJob = world.streamChunksAround(
                playerX = player.posX,
                playerZ = player.posZ,
                meshPrebuilder = pipeline,
                ioDispatcher = Dispatchers.Default
            )
            assertNotNull(moveJob)
            moveJob!!.join()

            assertNull("Old chunk (0, 0, 0) must unload outside renderDistance", world.getChunk(0, 0, 0))
            val farCx = floor(player.posX).toInt() shr 4
            val farCz = floor(player.posZ).toInt() shr 4
            assertNotNull("Far chunk ($farCx, 3, $farCz) must be streamed in", world.getChunk(farCx, 3, farCz))
            assertEquals((2 * 4 + 1) * (2 * 4 + 1) * 8, world.getLoadedChunkCount())

            renderer.updateMeshes(pipeline, uploadToGpu = false)
            assertEquals(world.getLoadedChunkCount(), renderer.getChunkMeshes().size)
        } finally {
            world.shutdownStreaming()
        }
    }

    // =========================================================================
    // ACCEPTANCE TEST 3: /instamine COMMAND & INSTANT PUNCH BREAKING
    // =========================================================================

    @Test
    fun `instamine command toggles instant breaking and breaks stone on first punch`() {
        val engine = TessellateEngine(context)
        val scene = engine.worldScene
        try {
            assertFalse(scene.player.isInstaMine)

            val enableResult = engine.executeCommand("/instamine")
            assertTrue(enableResult.success)
            assertTrue(scene.player.isInstaMine)

            val stonePos = BlockPos(24, 65, 22)
            scene.world.setBlock(stonePos, BlockType.STONE)
            val hit = RaycastHit(stonePos, BlockType.STONE, Direction.SOUTH, 2.0f)

            assertTrue(scene.startMining(stonePos))
            val brokeInstantly = scene.updateMining(deltaTimeSeconds = 0.001f, currentHit = hit)
            assertTrue("Stone (hardness 1.5f) must break in 1 tick under /instamine", brokeInstantly)
            assertEquals(BlockType.AIR, scene.world.getBlock(stonePos))

            val tapStonePos = BlockPos(24, 65, 21)
            scene.world.setBlock(tapStonePos, BlockType.STONE)
            scene.player.posX = 24.5
            scene.player.posY = 64.0
            scene.player.posZ = 24.5
            scene.player.yaw = 0f
            scene.player.pitch = 0f
            engine.camera.setFirstPersonView(scene.player.posX, scene.player.eyeY, scene.player.posZ, 0f, 0f)
            scene.updateCameraRaycast(engine.camera)
            assertEquals(tapStonePos, scene.currentTargetHit?.blockPos)

            engine.setAppState(AppState.PLAYING)
            engine.switchSceneMode(SceneMode.WORLD)
            engine.touchController.onSurfaceChanged(1920, 1080)

            val t0 = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, 960f, 540f, 0)
            engine.onTouchEvent(down)
            down.recycle()
            val up = MotionEvent.obtain(t0, t0 + 35, MotionEvent.ACTION_UP, 960f, 540f, 0)
            engine.onTouchEvent(up)
            up.recycle()

            assertEquals("Punch tap under /instamine must break stone immediately", BlockType.AIR, scene.world.getBlock(tapStonePos))

            val disableResult = engine.executeCommand("/instamine")
            assertTrue(disableResult.success)
            assertFalse(scene.player.isInstaMine)
        } finally {
            scene.release()
        }
    }

    // =========================================================================
    // ACCEPTANCE TEST 4: STRUCTOID CARVING + NHPHP EMPTY CHUNK OPTIMIZATION
    // =========================================================================

    @Test
    fun `structoid Ch1x1x1 carves terrain hole and skips air-only chunks via NHPHP optimization`() {
        val parsed = StructoidSizeChunks.parse("Ch2x4x2")
        assertEquals(StructoidSizeChunks(2, 4, 2), parsed)

        val structoidJson = """
            {
              "id": "tessellate:test_hole_ch1",
              "origin_chunk_x": 1,
              "origin_chunk_y": 2,
              "origin_chunk_z": 1,
              "size_chunks": "Ch1x1x1",
              "carve_all": true
            }
        """.trimIndent()

        AndroidRegistryBootstrap.initialize(
            context = context,
            extraStructoidJsons = listOf(structoidJson),
            forceReinitialize = true
        )

        val world = World(seed = 1337L, renderDistance = 2, heightChunks = 8)
        try {
            for (lx in 0 until Chunk.SIZE) {
                for (ly in 0 until Chunk.SIZE) {
                    for (lz in 0 until Chunk.SIZE) {
                        assertEquals(
                            "Structoid Ch1x1x1 must carve chunk (1,2,1) block ($lx,$ly,$lz) to AIR",
                            BlockType.AIR,
                            world.getBlock(16 + lx, 32 + ly, 16 + lz)
                        )
                    }
                }
            }

            assertEquals(BlockType.STONE, world.getBlock(5, 35, 20))

            assertTrue(
                "StructoidPass must skip air-only sky chunks via NHPHP optimization",
                WorldGenRegistry.structoidPass.skippedEmptyChunksCount.get() > 0
            )
            assertTrue(
                "StructoidPass must have carved intersecting non-empty chunk (1,2,1)",
                WorldGenRegistry.structoidPass.carvedChunksCount.get() >= 1
            )
        } finally {
            world.shutdownStreaming()
        }
    }

    // =========================================================================
    // ACCEPTANCE TEST 5: DATA-DRIVEN COMMAND REGISTRY & MOD WORLDGEN PASS INJECTION
    // =========================================================================

    @Test
    fun `data driven command registry parses base and mod json commands cleanly`() {
        assertTrue(CommandRegistry.isFrozen)
        assertNotNull(CommandRegistry.get("give"))
        assertNotNull(CommandRegistry.get("clear"))
        assertNotNull(CommandRegistry.get("spawn"))
        assertNotNull(CommandRegistry.get("instamine"))

        assertThrows(RegistryFrozenException::class.java) {
            CommandRegistry.register(
                JsonCommand(
                    CommandDefinitionJson(name = "late")
                )
            )
        }

        val modCommandJson = """
            {
              "name": "sparkle",
              "description": "Dummy mod command verifying JSON parsing",
              "usage": "/sparkle",
              "action": "dummy_mod_action",
              "response": "Sparkles deployed across the Atomic Lasagna!"
            }
        """.trimIndent()

        AndroidRegistryBootstrap.initialize(
            context = context,
            extraCommandJsons = listOf(modCommandJson),
            forceReinitialize = true
        )

        val scene = WorldScene()
        try {
            val registered = CommandRegistry.get("sparkle")
            assertNotNull(registered)
            val result = CommandConsole.execute("/sparkle", scene)
            assertTrue(result.success)
            assertEquals("Sparkles deployed across the Atomic Lasagna!", result.message)
        } finally {
            scene.release()
        }
    }

    @Test
    fun `mod worldgen pass json injects by priority offset before freezing`() {
        val modPassJson = """
            {
              "id": "testmod:glass_crust",
              "priority": 10,
              "priority_offset": 5,
              "operation": "fill_layer",
              "block_id": "tessellate:glass",
              "replace_block_id": "tessellate:grass",
              "min_y": 40,
              "max_y": 80,
              "chance": 1.0
            }
        """.trimIndent()

        AndroidRegistryBootstrap.initialize(
            context = context,
            extraWorldGenPassJsons = listOf(modPassJson),
            forceReinitialize = true
        )

        val passes = WorldGenRegistry.getPasses()
        val modPass = passes.find { it.id == "testmod:glass_crust" }
        assertNotNull(modPass)
        assertEquals(15, modPass!!.priority)
        assertEquals(listOf(0, 10, 15, 30, 40, 50, 60), passes.map { it.priority })

        val world = World(seed = 1337L, renderDistance = 1, heightChunks = 8)
        try {
            var foundGlassSurface = false
            for (wx in 0..31) {
                for (wz in 0..31) {
                    val sy = SurfacePass.computeSurfaceY(world.seed, wx, wz)
                    if (world.getBlock(wx, sy, wz) == BlockType.GLASS) {
                        foundGlassSurface = true
                        break
                    }
                }
                if (foundGlassSurface) break
            }
            assertTrue("Mod pass at priority 15 must transform grass surface to glass", foundGlassSurface)
        } finally {
            world.shutdownStreaming()
        }
    }
}

// --- Merged from Tdd014WorldCreationAndSessionTest.kt (5 tests) ---
/**
 * Verification test suite for TDD-014: World Creation Menu & Session Routing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd014WorldCreationAndSessionTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AndroidRegistryBootstrap.initialize(context = context, forceReinitialize = true)
        WorldSaveManager.getSavesRootDir(context).deleteRecursively()
    }

    @Test
    fun `acceptance test 1-4 full menu flow creates Lasagna World with seed 12345 then quits and creates Flat world`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val engine = activity.surfaceView!!.engine
        engine.onSurfaceChanged(1920, 1080)
        ShadowLooper.idleMainLooper()

        try {
            // 1. Open App -> Main Menu -> Singleplayer -> World Select -> Create New World
            assertEquals(AppState.MENU, engine.currentAppState)
            assertEquals(View.GONE, activity.createWorldNameEditText.visibility)
            assertEquals(View.GONE, activity.createWorldSeedEditText.visibility)

            var t0 = SystemClock.uptimeMillis()
            val spBtn = engine.uiRenderer.singleplayerButton
            tapButton(engine, spBtn.rect.centerX(), spBtn.rect.centerY(), t0)
            ShadowLooper.idleMainLooper()
            assertEquals(AppState.WORLD_SELECT, engine.currentAppState)

            // Verify World Select starts empty when no worlds saved yet, with Create New World and Back
            val wsScreen = engine.uiRenderer.worldSelectScreen
            assertTrue(wsScreen.existingWorlds.isEmpty())
            assertEquals("Create New World", wsScreen.createNewWorldButton.label)
            assertEquals("Delete World", wsScreen.deleteWorldButton.label)
            assertEquals("Back", wsScreen.backButton.label)

            t0 += 100
            tapButton(engine, wsScreen.createNewWorldButton.rect.centerX(), wsScreen.createNewWorldButton.rect.centerY(), t0)
            ShadowLooper.idleMainLooper()
            assertEquals(AppState.CREATE_WORLD, engine.currentAppState)

            // Verify Create World defaults and native EditText overlay visibility
            val cwScreen = engine.uiRenderer.createWorldScreen
            assertEquals("New World", cwScreen.worldName)
            assertEquals(GameMode.SURVIVAL, cwScreen.gamemode)
            assertEquals(WorldType.DEFAULT, cwScreen.worldType)
            assertEquals("", cwScreen.seedText)
            assertEquals(View.VISIBLE, activity.createWorldNameEditText.visibility)
            assertEquals(View.VISIBLE, activity.createWorldSeedEditText.visibility)
            assertEquals("New World", activity.createWorldNameEditText.text.toString())

            // 2. Set Name: "Lasagna World", Mode: Survival, Type: Default, Seed: "12345"
            activity.createWorldNameEditText.setText("Lasagna World")
            activity.createWorldSeedEditText.setText("12345")
            assertEquals("Lasagna World", cwScreen.worldName)
            assertEquals("12345", cwScreen.seedText)

            t0 += 100
            tapButton(engine, cwScreen.createButton.rect.centerX(), cwScreen.createButton.rect.centerY(), t0)
            awaitAppState(engine, AppState.PLAYING)

            // 3. Verify PLAYING, WorldSession passed to World, and terrain uses seed 12345
            assertEquals(AppState.PLAYING, engine.currentAppState)
            assertFalse(engine.isPaused)
            assertEquals(View.GONE, activity.createWorldNameEditText.visibility)
            assertEquals(View.GONE, activity.createWorldSeedEditText.visibility)
            assertEquals(View.VISIBLE, activity.consoleToggleButton.visibility)

            val firstWorld = engine.worldScene.world
            val firstSession = engine.worldScene.currentSession
            assertNotNull(firstSession)
            assertEquals("Lasagna World", firstSession!!.name)
            assertEquals(GameMode.SURVIVAL, firstSession.gamemode)
            assertEquals(WorldType.DEFAULT, firstSession.worldType)
            assertEquals(12345L, firstSession.seed)
            assertEquals(12345L, firstWorld.seed)
            assertEquals(firstSession, firstWorld.session)

            val expectedSurface = SurfacePass.computeSurfaceY(12345L, 24, 24)
            assertTrue("Default surface Y=$expectedSurface must be in 40..80", expectedSurface in 40..80)
            assertFalse(firstWorld.getBlock(24, expectedSurface, 24) == BlockType.AIR)

            val otherSeedSurface = SurfacePass.computeSurfaceY(999999L, 24, 24)
            // Verify world generation genuinely varies by seed
            val anyDiff = (0..40).any { x ->
                SurfacePass.computeSurfaceY(12345L, x, 24) != SurfacePass.computeSurfaceY(999999L, x, 24)
            }
            assertTrue("Different seeds must produce different terrain heightmaps", anyDiff)

            // 4. Open Pause Menu -> Save and Quit -> World Select -> Create Flat World
            engine.setPaused(true)
            ShadowLooper.idleMainLooper()
            assertTrue(engine.isPaused)
            assertEquals(View.GONE, activity.consoleToggleButton.visibility)

            val pauseScreen = engine.uiRenderer.pauseScreen
            t0 += 100
            tapButton(engine, pauseScreen.saveAndQuitButton.rect.centerX(), pauseScreen.saveAndQuitButton.rect.centerY(), t0)
            awaitAppState(engine, AppState.WORLD_SELECT)

            assertEquals(AppState.WORLD_SELECT, engine.currentAppState)
            assertFalse(engine.isPaused)
            assertTrue("Previous World must be destroyed on Save and Quit", firstWorld.isDestroyed)
            assertNull(engine.worldScene.currentSession)
            assertEquals(0, firstWorld.getLoadedChunkCount())

            // Create a new world with Type: Flat
            t0 += 100
            tapButton(engine, wsScreen.createNewWorldButton.rect.centerX(), wsScreen.createNewWorldButton.rect.centerY(), t0)
            ShadowLooper.idleMainLooper()
            assertEquals(AppState.CREATE_WORLD, engine.currentAppState)

            // Toggle World Type from Default -> Flat
            t0 += 100
            tapButton(engine, cwScreen.worldTypeButton.rect.centerX(), cwScreen.worldTypeButton.rect.centerY(), t0)
            assertEquals(WorldType.FLAT, cwScreen.worldType)
            assertEquals("Flat", cwScreen.worldTypeButton.label)

            t0 += 100
            tapButton(engine, cwScreen.createButton.rect.centerX(), cwScreen.createButton.rect.centerY(), t0)
            awaitAppState(engine, AppState.PLAYING)

            assertEquals(AppState.PLAYING, engine.currentAppState)
            val flatWorld = engine.worldScene.world
            assertEquals(WorldType.FLAT, flatWorld.session.worldType)

            // Verify every column across spawn area has exact flat height & grass/dirt/stone layers
            val sampleCoords = listOf(0 to 0, 15 to 15, 24 to 24, 35 to 40)
            for ((wx, wz) in sampleCoords) {
                assertEquals(
                    "Flat world surface at ($wx, $wz) must equal FLAT_GRASS_Y",
                    WorldGenRegistry.FLAT_GRASS_Y,
                    flatWorld.getSurfaceHeight(wx, wz)
                )
                assertEquals(BlockType.GRASS, flatWorld.getBlock(wx, WorldGenRegistry.FLAT_GRASS_Y, wz))
                assertEquals(BlockType.DIRT, flatWorld.getBlock(wx, WorldGenRegistry.FLAT_GRASS_Y - 1, wz))
                assertEquals(BlockType.STONE, flatWorld.getBlock(wx, 0, wz))
                assertEquals(BlockType.AIR, flatWorld.getBlock(wx, WorldGenRegistry.FLAT_GRASS_Y + 1, wz))
            }
        } finally {
            engine.worldScene.destroySession()
        }
    }

    @Test
    fun `gamemode and world type toggles cycle through all values and Creative enables instamine`() {
        val engine = TessellateEngine(context)
        engine.onSurfaceChanged(1920, 1080)
        try {
            engine.openCreateWorldScreen()
            val cw = engine.uiRenderer.createWorldScreen

            assertEquals(GameMode.SURVIVAL, cw.gamemode)
            assertEquals(WorldType.DEFAULT, cw.worldType)

            val t0 = SystemClock.uptimeMillis()
            tapButton(engine, cw.gamemodeButton.rect.centerX(), cw.gamemodeButton.rect.centerY(), t0)
            assertEquals(GameMode.CREATIVE, cw.gamemode)
            assertEquals("Creative", cw.gamemodeButton.label)

            tapButton(engine, cw.gamemodeButton.rect.centerX(), cw.gamemodeButton.rect.centerY(), t0 + 100)
            assertEquals(GameMode.SURVIVAL, cw.gamemode)

            // Toggle to Creative again
            tapButton(engine, cw.gamemodeButton.rect.centerX(), cw.gamemodeButton.rect.centerY(), t0 + 200)
            assertEquals(GameMode.CREATIVE, cw.gamemode)

            // Cycle WorldType: Default -> Flat -> Debug -> Default
            tapButton(engine, cw.worldTypeButton.rect.centerX(), cw.worldTypeButton.rect.centerY(), t0 + 300)
            assertEquals(WorldType.FLAT, cw.worldType)
            tapButton(engine, cw.worldTypeButton.rect.centerX(), cw.worldTypeButton.rect.centerY(), t0 + 400)
            assertEquals(WorldType.DEBUG, cw.worldType)
            assertEquals("Debug", cw.worldTypeButton.label)

            // Create Creative + Debug world
            tapButton(engine, cw.createButton.rect.centerX(), cw.createButton.rect.centerY(), t0 + 500)
            awaitAppState(engine, AppState.PLAYING)
            assertEquals(AppState.PLAYING, engine.currentAppState)
            assertTrue(engine.worldScene.player.isInstaMine)
            assertNotNull(engine.worldScene.player.inventory.getSlot(0))
            assertEquals(WorldType.DEBUG, engine.worldScene.world.session.worldType)
        } finally {
            engine.worldScene.destroySession()
        }
    }

    @Test
    fun `seed parsing handles blank random, integer strings, and alphanumeric hashes`() {
        assertEquals(12345L, WorldSession.parseSeed(" 12345 "))
        assertEquals(-42L, WorldSession.parseSeed("-42"))
        assertEquals("lasagna".hashCode().toLong(), WorldSession.parseSeed("lasagna"))
        assertEquals(777L, WorldSession.parseSeed("   ") { 777L })
        assertNotEquals(
            WorldSession.parseSeed("seed_a"),
            WorldSession.parseSeed("seed_b")
        )
    }

    @Test
    fun `navigation cancel, back, pause resume, and settings round-trip work cleanly`() {
        val engine = TessellateEngine(context)
        engine.onSurfaceChanged(1920, 1080)
        try {
            val t0 = SystemClock.uptimeMillis()

            // MENU -> WORLD_SELECT -> CREATE_WORLD -> Cancel -> WORLD_SELECT -> Back -> MENU
            tapButton(engine, engine.uiRenderer.singleplayerButton.rect.centerX(), engine.uiRenderer.singleplayerButton.rect.centerY(), t0)
            assertEquals(AppState.WORLD_SELECT, engine.currentAppState)

            val ws = engine.uiRenderer.worldSelectScreen
            tapButton(engine, ws.createNewWorldButton.rect.centerX(), ws.createNewWorldButton.rect.centerY(), t0 + 100)
            assertEquals(AppState.CREATE_WORLD, engine.currentAppState)

            val cw = engine.uiRenderer.createWorldScreen
            tapButton(engine, cw.cancelButton.rect.centerX(), cw.cancelButton.rect.centerY(), t0 + 200)
            assertEquals(AppState.WORLD_SELECT, engine.currentAppState)

            tapButton(engine, ws.backButton.rect.centerX(), ws.backButton.rect.centerY(), t0 + 300)
            assertEquals(AppState.MENU, engine.currentAppState)

            // Create a world then quit to World Select and relaunch it via Play button
            tapButton(engine, engine.uiRenderer.singleplayerButton.rect.centerX(), engine.uiRenderer.singleplayerButton.rect.centerY(), t0 + 400)
            tapButton(engine, ws.createNewWorldButton.rect.centerX(), ws.createNewWorldButton.rect.centerY(), t0 + 450)
            cw.worldName = "Test World"
            tapButton(engine, cw.createButton.rect.centerX(), cw.createButton.rect.centerY(), t0 + 500)
            awaitAppState(engine, AppState.PLAYING)
            assertEquals(AppState.PLAYING, engine.currentAppState)
            assertEquals("Test World", engine.worldScene.currentSession?.name)

            engine.saveAndQuitToWorldSelect()
            assertEquals(AppState.WORLD_SELECT, engine.currentAppState)
            assertTrue(ws.existingWorlds.any { it.worldName == "Test World" })
            tapButton(engine, ws.playSelectedButton.rect.centerX(), ws.playSelectedButton.rect.centerY(), t0 + 550)
            awaitAppState(engine, AppState.PLAYING)
            assertEquals(AppState.PLAYING, engine.currentAppState)
            assertEquals("Test World", engine.worldScene.currentSession?.name)

            // Pause freezes entities
            val drop = ItemDropEntity(Vec3(24.5, 90.0, 24.5))
            engine.worldScene.world.spawnEntity(drop)
            val startY = drop.position.y
            engine.setPaused(true)
            engine.onDrawFrame()
            assertEquals(startY, drop.position.y, 1e-4)

            // Pause -> Settings -> Back returns to PLAYING (paused)
            val ps = engine.uiRenderer.pauseScreen
            tapButton(engine, ps.settingsButton.rect.centerX(), ps.settingsButton.rect.centerY(), t0 + 600)
            assertEquals(AppState.SETTINGS, engine.currentAppState)

            val ss = engine.uiRenderer.settingsScreen
            tapButton(engine, ss.backButton.rect.centerX(), ss.backButton.rect.centerY(), t0 + 700)
            assertEquals(AppState.PLAYING, engine.currentAppState)
            assertTrue(engine.isPaused)

            // Resume unpauses
            tapButton(engine, ps.resumeButton.rect.centerX(), ps.resumeButton.rect.centerY(), t0 + 800)
            assertEquals(AppState.PLAYING, engine.currentAppState)
            assertFalse(engine.isPaused)
        } finally {
            engine.worldScene.destroySession()
        }
    }

    @Test
    fun `create world and console text fields use app font styling and sync focus and cursor`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val engine = activity.surfaceView!!.engine
        engine.onSurfaceChanged(1920, 1080)
        ShadowLooper.idleMainLooper()

        try {
            val silkscreen = androidx.core.content.res.ResourcesCompat.getFont(context, R.font.silkscreen)
            assertNotNull("Bundled Silkscreen pixel font resource must load", silkscreen)

            engine.openCreateWorldScreen()
            ShadowLooper.idleMainLooper()

            val cw = engine.uiRenderer.createWorldScreen
            // Native EditTexts stay visually transparent so BitmapFontRenderer renders app-font glyphs
            assertEquals(android.graphics.Color.TRANSPARENT, activity.createWorldNameEditText.currentTextColor)
            assertEquals(android.graphics.Color.TRANSPARENT, activity.createWorldSeedEditText.currentTextColor)
            assertFalse(activity.createWorldNameEditText.isCursorVisible)
            assertFalse(activity.createWorldSeedEditText.isCursorVisible)
            assertEquals(silkscreen, activity.consoleInputEditText.typeface)

            activity.createWorldNameEditText.requestFocus()
            activity.createWorldNameEditText.setText("Pixel World")
            activity.createWorldNameEditText.setSelection(5)
            assertEquals(CreateWorldField.WORLD_NAME, cw.focusedField)
            assertEquals("Pixel World", cw.worldName)
            assertEquals(5, cw.cursorIndex)

            activity.createWorldSeedEditText.requestFocus()
            activity.createWorldSeedEditText.setText("4242")
            activity.createWorldSeedEditText.setSelection(4)
            assertEquals(CreateWorldField.SEED, cw.focusedField)
            assertEquals("4242", cw.seedText)
            assertEquals(4, cw.cursorIndex)

            engine.setAppState(AppState.WORLD_SELECT)
            ShadowLooper.idleMainLooper()
            assertEquals(CreateWorldField.NONE, cw.focusedField)
        } finally {
            engine.worldScene.destroySession()
        }
    }

    private fun awaitAppState(engine: TessellateEngine, targetState: AppState, timeoutMs: Long = 5000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (engine.currentAppState != targetState && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            if (engine.rendererInitialized) {
                engine.onDrawFrame()
            }
            Thread.sleep(5)
        }
        ShadowLooper.idleMainLooper()
        assertEquals("Expected AppState $targetState within ${timeoutMs}ms", targetState, engine.currentAppState)
    }

    private fun tapButton(engine: TessellateEngine, x: Float, y: Float, t0: Long) {
        val down = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, x, y, 0)
        assertTrue(engine.onTouchEvent(down))
        down.recycle()
        val up = MotionEvent.obtain(t0, t0 + 30, MotionEvent.ACTION_UP, x, y, 0)
        assertTrue(engine.onTouchEvent(up))
        up.recycle()
    }
}

// --- Merged from Tdd015SaveSystemAndPersistenceTest.kt (5 tests) ---
/**
 * Verification test suite for TDD-015: Full Save System, Entity Persistence, & Power User Access.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd015SaveSystemAndPersistenceTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AndroidRegistryBootstrap.initialize(context = context, forceReinitialize = true)
        WorldSaveManager.getSavesRootDir(context).deleteRecursively()
        SettingsManager.resolveSettingsFile(context).delete()
    }

    @Test
    fun `acceptance test 1-3 directory layout, block placement, item drop, and inventory persist across quit and reload`() {
        val baseFilesDir = WorldSaveManager.getBaseFilesDir(context)
        assertEquals(context.getExternalFilesDir(null) ?: context.filesDir, baseFilesDir)

        val engine = TessellateEngine(context)
        engine.onSurfaceChanged(1920, 1080)

        try {
            // Save settings -> stored under external files/settings.json
            val customSettings = GameSettings(renderDistance = 5, sensitivity = 0.30f, fov = 82f, soundVolume = 0.6f)
            awaitJob(engine.settingsManager.saveSettings(customSettings))
            assertEquals(File(baseFilesDir, "settings.json").absolutePath, engine.settingsManager.settingsFile.absolutePath)
            assertTrue(File(baseFilesDir, "settings.json").exists())

            // Create a Flat Survival world named "Bakery Save"
            val session = WorldSession(
                name = "Bakery Save",
                gamemode = GameMode.SURVIVAL,
                worldType = WorldType.FLAT,
                seed = 98765L
            )
            engine.startWorldSession(session)

            val scene = engine.worldScene
            // Place a glass block above the flat surface at (24, 5, 24)
            assertTrue(scene.world.setBlock(24, 5, 24, BlockType.GLASS))

            // Drop a cobblestone item entity in chunk (1, 0, 1) -> world (22.5, 5.0, 22.5)
            val droppedItem = ItemDropEntity(
                position = Vec3(22.5, 5.0, 22.5),
                itemId = "tessellate:cobblestone"
            ).apply {
                velocity.set(0.5, 1.25, -0.25)
            }
            scene.world.spawnEntity(droppedItem)

            // Modify player position, look orientation, and hotbar inventory
            scene.player.posX = 28.25
            scene.player.posY = 5.0
            scene.player.posZ = 27.75
            scene.player.yaw = 132.5f
            scene.player.pitch = -18.0f
            scene.player.inventory.setSlot(0, ItemStack("tessellate:stone", 17))
            scene.player.inventory.setSlot(4, ItemStack("tessellate:dirt", 42))
            scene.player.inventory.selectSlot(4)

            // Save and Quit -> WORLD_SELECT
            engine.saveAndQuitToWorldSelect()
            assertEquals(AppState.WORLD_SELECT, engine.currentAppState)

            // Verify power-user directory structure: files/saves/Bakery Save/{level.json, regions/, entities/}
            val worldDir = File(baseFilesDir, "saves/Bakery Save")
            assertTrue(worldDir.exists() && worldDir.isDirectory)
            assertTrue(File(worldDir, "level.json").exists())
            val tmcfFile = File(worldDir, "regions/${TmcfFormat.encodeFilename(TmcfPos.fromChunkPos(ChunkPos(1, 0, 1)))}")
            assertTrue(tmcfFile.exists())
            assertTrue(File(worldDir, "entities/c_1_0_1.json").exists())
        } finally {
            engine.worldScene.destroySession()
        }

        // Simulate fresh app restart with brand-new TessellateEngine
        val restartedEngine = TessellateEngine(context)
        restartedEngine.onSurfaceChanged(1920, 1080)
        try {
            restartedEngine.setAppState(AppState.WORLD_SELECT)
            val wsScreen = restartedEngine.uiRenderer.worldSelectScreen
            assertEquals(1, wsScreen.existingWorlds.size)
            assertEquals("Bakery Save", wsScreen.existingWorlds[0].worldName)

            val t0 = SystemClock.uptimeMillis()
            tapButton(restartedEngine, wsScreen.playSelectedButton.rect.centerX(), wsScreen.playSelectedButton.rect.centerY(), t0)
            awaitAppState(restartedEngine, AppState.PLAYING)
            assertEquals(AppState.PLAYING, restartedEngine.currentAppState)

            val loadedScene = restartedEngine.worldScene
            // Verify placed block, dropped entity, inventory, and player transform restored
            assertEquals(BlockType.GLASS, loadedScene.world.getBlock(24, 5, 24))
            assertEquals(28.25, loadedScene.player.posX, 1e-4)
            assertEquals(5.0, loadedScene.player.posY, 1e-4)
            assertEquals(27.75, loadedScene.player.posZ, 1e-4)
            assertEquals(132.5f, loadedScene.player.yaw, 1e-4f)
            assertEquals(-18.0f, loadedScene.player.pitch, 1e-4f)
            assertEquals(4, loadedScene.player.inventory.selectedSlot)
            assertEquals("tessellate:stone", loadedScene.player.inventory.getSlot(0)?.itemId)
            assertEquals(17, loadedScene.player.inventory.getSlot(0)?.count)
            assertEquals("tessellate:dirt", loadedScene.player.inventory.getSlot(4)?.itemId)
            assertEquals(42, loadedScene.player.inventory.getSlot(4)?.count)

            val restoredDrops = loadedScene.world.entities.filterIsInstance<ItemDropEntity>()
            assertEquals(1, restoredDrops.size)
            val restoredDrop = restoredDrops.first()
            assertEquals("tessellate:cobblestone", restoredDrop.itemId)
            assertEquals(22.5, restoredDrop.position.x, 1e-4)
            assertEquals(5.0, restoredDrop.position.y, 1e-4)
            assertEquals(22.5, restoredDrop.position.z, 1e-4)
            assertEquals(0.5, restoredDrop.velocity.x, 1e-4)
        } finally {
            restartedEngine.worldScene.destroySession()
        }
    }

    @Test
    fun `chunk binary format saves raw 4096 bytes and omits 100 percent air chunks`() {
        val engine = TessellateEngine(context)
        engine.onSurfaceChanged(1920, 1080)
        try {
            engine.startWorldSession(
                WorldSession(
                    name = "AirOptWorld",
                    gamemode = GameMode.CREATIVE,
                    worldType = WorldType.FLAT,
                    seed = 111L
                )
            )
            val worldDir = File(WorldSaveManager.getSavesRootDir(context), "AirOptWorld")

            // Place a single stone block in chunk (1, 5, 1) -> world (20, 82, 20)
            engine.worldScene.world.setBlock(20, 82, 20, BlockType.STONE)
            engine.saveAndQuitToWorldSelect()

            val tmcfStore = TmcfContainerStore(File(worldDir, "regions"))
            val tmcfFile = tmcfStore.fileFor(TmcfPos.fromChunkPos(ChunkPos(1, 0, 1)))
            assertTrue(tmcfFile.exists())
            assertTrue(tmcfFile.length() > 0)

            // Y=0 has stone/dirt/grass -> saved in .tmcf container
            assertTrue(tmcfStore.readChunk(ChunkPos(1, 0, 1)) is TmcfReadOutcome.Valid)

            // Y=5 had one stone block -> saved in .tmcf container
            assertTrue(tmcfStore.readChunk(ChunkPos(1, 5, 1)) is TmcfReadOutcome.Valid)

            // Y=7 is 100% air -> must NOT be saved
            assertTrue("100% air chunk must NOT be saved to disk", tmcfStore.readChunk(ChunkPos(1, 7, 1)) is TmcfReadOutcome.Missing)

            // Reload and clear the single block at (20, 82, 20) -> stale chunk record must be deleted
            val savedData = WorldSaveManager.listSavedWorlds(context).first { it.worldName == "AirOptWorld" }
            engine.loadSavedWorld(savedData)
            assertEquals(BlockType.STONE, engine.worldScene.world.getBlock(20, 82, 20))
            engine.worldScene.world.setBlock(20, 82, 20, BlockType.AIR)
            engine.saveAndQuitToWorldSelect()

            assertTrue("Chunk mined to 100% air must be removed from .tmcf", tmcfStore.readChunk(ChunkPos(1, 5, 1)) is TmcfReadOutcome.Missing)
        } finally {
            engine.worldScene.destroySession()
        }
    }

    @Test
    fun `async chunk unload and reload preserves modded GasVolume GasAmount entity data`() {
        val gasTypeId = "testmod:gas_volume"
        EntityPersistenceRegistry.register(gasTypeId) { saved ->
            GasVolumeEntity(Vec3(saved.x, saved.y, saved.z))
        }

        val engine = TessellateEngine(context)
        engine.onSurfaceChanged(1920, 1080)
        try {
            val worldDir = WorldSaveManager.resolveNewWorldFolder(context, "AsyncStreamWorld")
            val storage = com.nitrous.tessellate.save.WorldSaveStorage(worldDir)
            val world = World(
                session = WorldSession("AsyncStreamWorld", GameMode.SURVIVAL, WorldType.FLAT, 42L),
                renderDistance = 2,
                saveStorage = storage
            )

            // Spawn modded GasVolume entity at chunk (0, 1, 0) -> world (4.5, 20.0, 4.5)
            val gas = GasVolumeEntity(Vec3(4.5, 20.0, 4.5), gasAmount = 73.5f)
            world.spawnEntity(gas)
            // Place marker block in chunk (0, 1, 0) -> world (4, 20, 4)
            world.setBlock(4, 20, 4, BlockType.COBBLESTONE)

            // Walk player far away to (160, 160) -> chunk (10, 10), outside renderDistance=2 from (0, 0)
            val farJob = world.streamChunksAround(playerX = 160.0, playerZ = 160.0, forceCheck = true)
            farJob?.let { awaitJob(it) }
            storage.awaitPendingWritesBlocking()

            // Chunk (0, 1, 0) must be unloaded and removed from active world memory
            assertFalse(world.hasChunk(0, 1, 0))
            assertTrue("Modded entity in unloaded chunk must be removed from active list", world.entities.none { it === gas })
            assertTrue(File(worldDir, "regions/${TmcfFormat.encodeFilename(TmcfPos.fromChunkPos(ChunkPos(0, 1, 0)))}").exists())
            assertTrue(File(worldDir, "entities/c_0_1_0.json").exists())

            // Walk back near (8, 8) -> chunk (0, 1, 0) reloads asynchronously with block & GasVolume entity!
            val returnJob = world.streamChunksAround(playerX = 8.0, playerZ = 8.0, forceCheck = true)
            returnJob?.let { awaitJob(it) }

            assertTrue(world.hasChunk(0, 1, 0))
            assertEquals(BlockType.COBBLESTONE, world.getBlock(4, 20, 4))
            val restoredGas = world.entities.filterIsInstance<GasVolumeEntity>().firstOrNull()
            assertNotNull("GasVolume entity must respawn when chunk reloads", restoredGas)
            assertEquals(73.5f, restoredGas!!.gasAmount, 1e-4f)
            assertEquals(4.5, restoredGas.position.x, 1e-4)
            world.destroy()
        } finally {
            EntityPersistenceRegistry.unregister(gasTypeId)
            engine.worldScene.destroySession()
        }
    }

    @Test
    fun `pause save and 5-minute autosave persist level metadata cleanly`() {
        val engine = TessellateEngine(context)
        engine.onSurfaceChanged(1920, 1080)
        try {
            engine.startWorldSession(
                WorldSession("AutoSaveWorld", GameMode.SURVIVAL, WorldType.FLAT, 555L)
            )
            val scene = engine.worldScene
            val storage = scene.saveStorage!!

            // Move player & pause -> triggers async save
            scene.player.posX = 31.0
            engine.setPaused(true)
            storage.lastSaveJob?.let { awaitJob(it) }
            assertEquals(31.0, storage.loadLevelData()!!.playerX, 1e-4)

            // Unpause, move player again, and advance update by 300s (5 minutes) -> triggers Autosave
            engine.setPaused(false)
            scene.player.posZ = 39.5
            scene.update(300.0f)
            storage.lastSaveJob?.let { awaitJob(it) }
            assertEquals(39.5, storage.loadLevelData()!!.playerZ, 1e-4)
        } finally {
            engine.worldScene.destroySession()
        }
    }

    @Test
    fun `acceptance test 4 delete world button removes world folder from disk and updates UI list`() {
        val engine = TessellateEngine(context)
        engine.onSurfaceChanged(1920, 1080)
        try {
            engine.startWorldSession(WorldSession("DoomedWorld", GameMode.SURVIVAL, WorldType.FLAT, 77L))
            val worldDir = File(WorldSaveManager.getSavesRootDir(context), "DoomedWorld")
            engine.saveAndQuitToWorldSelect()

            assertTrue(worldDir.exists())
            val ws = engine.uiRenderer.worldSelectScreen
            assertEquals(1, ws.existingWorlds.size)
            assertEquals("DoomedWorld", ws.selectedWorld?.worldName)
            assertTrue(ws.deleteWorldButton.enabled)

            val t0 = SystemClock.uptimeMillis()
            tapButton(engine, ws.deleteWorldButton.rect.centerX(), ws.deleteWorldButton.rect.centerY(), t0)

            assertFalse("Delete World must recursively delete save folder", worldDir.exists())
            assertTrue(ws.existingWorlds.isEmpty())
            assertFalse(ws.deleteWorldButton.enabled)
            assertFalse(ws.playSelectedButton.enabled)
        } finally {
            engine.worldScene.destroySession()
        }
    }

    private fun awaitAppState(engine: TessellateEngine, targetState: AppState, timeoutMs: Long = 5000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (engine.currentAppState != targetState && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            if (engine.rendererInitialized) {
                engine.onDrawFrame()
            }
            Thread.sleep(5)
        }
        ShadowLooper.idleMainLooper()
        assertEquals("Expected AppState $targetState within ${timeoutMs}ms", targetState, engine.currentAppState)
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

    private fun tapButton(engine: TessellateEngine, x: Float, y: Float, t0: Long) {
        val down = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, x, y, 0)
        assertTrue(engine.onTouchEvent(down))
        down.recycle()
        val up = MotionEvent.obtain(t0, t0 + 30, MotionEvent.ACTION_UP, x, y, 0)
        assertTrue(engine.onTouchEvent(up))
        up.recycle()
    }

    private class GasVolumeEntity(
        position: Vec3,
        var gasAmount: Float = 0f
    ) : Entity(
        position = position,
        boundingBox = AABB(position.x, position.y, position.z, position.x + 1.0, position.y + 1.0, position.z + 1.0)
    ) {
        override val typeId: String = "testmod:gas_volume"

        override fun writeExtraData(): Map<String, Any?> = mapOf("GasAmount" to gasAmount)

        override fun readExtraData(data: Map<String, Any?>) {
            val raw = data["GasAmount"]
            gasAmount = when (raw) {
                is Number -> raw.toFloat()
                is String -> raw.toFloatOrNull() ?: 0f
                else -> 0f
            }
        }

        override fun updateBoundingBox() {
            boundingBox.set(position.x, position.y, position.z, position.x + 1.0, position.y + 1.0, position.z + 1.0)
        }
    }
}

// --- Merged from Tdd029Phase2StorageAndUiSplitTest.kt (3 tests) ---
/**
 * Verification test suite for TDD-029 Phase 2: Storage Abstraction, UI Layout Split, & ModManifest Split.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd029Phase2StorageAndUiSplitTest {

    private lateinit var context: Context
    private val cleanupFiles = mutableListOf<File>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, UiLayoutLoader.LAYOUT_FILE_NAME).delete()
    }

    @After
    fun tearDown() {
        File(context.filesDir, UiLayoutLoader.LAYOUT_FILE_NAME).delete()
        cleanupFiles.forEach { it.deleteRecursively() }
        cleanupFiles.clear()
    }

    @Test
    fun androidWorldStorage_resolvesUnderFilesDirAndWorksWithWorldSaveManager() {
        val storage: WorldStorage = AndroidWorldStorage(context)
        val savesRoot = File(context.filesDir, WorldSaveManager.SAVES_DIR_NAME)

        val worldDir = storage.resolveWorldDirectory("Phase2_Test_World")
        cleanupFiles.add(worldDir)

        assertEquals(File(savesRoot, "Phase2_Test_World").canonicalPath, worldDir.canonicalPath)

        // Traversal attempt is sanitized inside context.filesDir/saves
        val traversalDir = storage.resolveWorldDirectory("../../escape:world")
        cleanupFiles.add(traversalDir)
        assertTrue(traversalDir.canonicalPath.startsWith(savesRoot.canonicalPath + File.separator))

        // WorldSaveManager accepts the resolved File directly and persists level.json
        val saveManager = WorldSaveManager(worldDir)
        val saveData = WorldSaveData(
            worldName = "Phase2 Test World",
            seed = 42L,
            gamemode = GameMode.CREATIVE,
            worldType = WorldType.FLAT,
            playerX = 0.0,
            playerY = 70.0,
            playerZ = 0.0,
            playerYaw = 0f,
            playerPitch = 0f,
            folderName = worldDir.name
        )
        assertTrue(saveManager.saveLevelDataSync(saveData))
        assertTrue(File(worldDir, WorldSaveManager.LEVEL_FILE_NAME).isFile)

        val reloaded = WorldSaveManager.parseLevelData(File(worldDir, WorldSaveManager.LEVEL_FILE_NAME))
        assertNotNull(reloaded)
        assertEquals("Phase2 Test World", reloaded!!.worldName)
        assertEquals(42L, reloaded.seed)
    }

    @Test
    fun uiLayoutLoader_delegatesToCoreUiLayoutParserForAssetsAndOverrides() {
        val assetLayout = UiLayoutLoader.load(context)
        assertEquals(176f, assetLayout.inventory.panelWidth, 1e-4f)

        val overrideJson = """
            {
              "inventory": {
                "panelWidth": 222.0,
                "panelHeight": 199.0
              }
            }
        """.trimIndent()
        val overrideFile = File(context.filesDir, UiLayoutLoader.LAYOUT_FILE_NAME)
        overrideFile.writeText(overrideJson)

        val loadedOverride = UiLayoutLoader.load(context)
        val directParsed = UiLayoutParser.parseJson(overrideJson)
        assertNotNull(directParsed)
        assertEquals(directParsed!!.inventory.panelWidth, loadedOverride.inventory.panelWidth, 1e-4f)
        assertEquals(222f, loadedOverride.inventory.panelWidth, 1e-4f)
        assertEquals(199f, loadedOverride.inventory.panelHeight, 1e-4f)
    }

    @Test
    fun modScanner_parsesArchiveManifestIntoCoreModManifest() {
        val zipFile = File(context.cacheDir, "tdd029_phase2_sample.tmod")
        cleanupFiles.add(zipFile)

        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("manifest.yml"))
            zos.write(
                """
                    id: core_split_mod
                    name: Core Split Mod
                    version: 1.2.3
                    author: Tessellate
                    description: Verifies ModManifest lives in :core
                    dependencies:
                      - base_api
                """.trimIndent().toByteArray(Charsets.UTF_8)
            )
            zos.closeEntry()
        }
        zipFile.writeBytes(baos.toByteArray())

        val pkg = ModScanner.scanArchiveMod(zipFile, ModPackageFormat.TMOD)
        assertNotNull(pkg.manifest)
        val manifest = pkg.manifest!!
        assertEquals("core_split_mod", manifest.id)
        assertEquals("Core Split Mod", manifest.name)
        assertEquals("1.2.3", manifest.version)
        assertEquals(listOf("base_api"), manifest.dependencies)
    }
}
