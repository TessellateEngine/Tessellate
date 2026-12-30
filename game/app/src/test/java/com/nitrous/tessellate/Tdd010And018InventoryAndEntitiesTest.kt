// Total tests in this file: 20
package com.nitrous.tessellate

import android.content.Context
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.view.MotionEvent
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.core.AppState
import com.nitrous.tessellate.core.SceneMode
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.entity.Entity
import com.nitrous.tessellate.entity.ItemDropEntity
import com.nitrous.tessellate.item.Inventory
import com.nitrous.tessellate.item.ItemRegistry
import com.nitrous.tessellate.item.ItemStack
import com.nitrous.tessellate.item.RecipeRegistry
import com.nitrous.tessellate.math.AABB
import com.nitrous.tessellate.math.Vec3
import com.nitrous.tessellate.registry.AndroidRegistryBootstrap
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.scene.WorldScene
import com.nitrous.tessellate.settings.SettingsManager
import com.nitrous.tessellate.texture.TextureConstants
import com.nitrous.tessellate.ui.InventoryScreen
import com.nitrous.tessellate.ui.UiLayoutLoader
import com.nitrous.tessellate.world.BlockPos
import com.nitrous.tessellate.world.BlockType
import com.nitrous.tessellate.world.Direction
import com.nitrous.tessellate.world.GameMode
import com.nitrous.tessellate.world.RaycastHit
import com.nitrous.tessellate.world.World
import com.nitrous.tessellate.world.WorldSession
import com.nitrous.tessellate.world.WorldType
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlinx.coroutines.Job
import org.junit.After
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
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowSystemClock

// --- Merged from Tdd010InventoryAndPickupTest.kt (5 tests) ---
/**
 * Verification test suite for TDD-010: Inventory UI & Pickup Loop.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd010InventoryAndPickupTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val overrideLayout = File(context.filesDir, UiLayoutLoader.LAYOUT_FILE_NAME)
        if (overrideLayout.exists()) {
            overrideLayout.delete()
        }
    }

    // =========================================================================
    // 1. Asset & Data-Driven UI Layout (ui_layout.json + UI_gui_widgets.png)
    // =========================================================================

    @Test
    fun `ui widget atlas exists and ui_layout json loads hotbar background and selection UVs`() {
        assertTrue(TextureConstants.ALL_UI_IDS.contains(TextureConstants.UI_GUI_WIDGETS))
        assertTrue(TextureConstants.ALL_ASSET_IDS.contains(TextureConstants.UI_GUI_WIDGETS))

        val assetPath = TextureConstants.getAssetPath(TextureConstants.UI_GUI_WIDGETS)
        context.assets.open(assetPath).use { stream ->
            assertTrue("UI_gui_widgets.png must be non-empty", stream.available() > 0)
        }

        val layout = UiLayoutLoader.load(context)
        val bg = layout.hotbar.background
        val sel = layout.hotbar.selection

        assertEquals(0.0f, bg.u1, 1e-4f)
        assertEquals(0.0f, bg.v1, 1e-4f)
        assertEquals(182f / 256f, bg.u2, 1e-4f)
        assertEquals(22f / 256f, bg.v2, 1e-4f)

        assertEquals(0.0f, sel.u1, 1e-4f)
        assertEquals(22f / 256f, sel.v1, 1e-4f)
        assertEquals(24f / 256f, sel.u2, 1e-4f)
        assertEquals(46f / 256f, sel.v2, 1e-4f)

        assertTrue(layout.hotbar.sliceU > 0f)
        assertTrue(layout.hotbar.sliceV > 0f)
    }

    @Test
    fun `modder ui_layout json override in filesDir takes precedence over bundled asset`() {
        val overrideFile = File(context.filesDir, UiLayoutLoader.LAYOUT_FILE_NAME)
        overrideFile.writeText(
            """
            {
              "hotbar": {
                "background": { "u1": 0.1, "v1": 0.1, "u2": 0.8, "v2": 0.2 },
                "selection": { "u1": 0.05, "v1": 0.25, "u2": 0.15, "v2": 0.35 }
              }
            }
            """.trimIndent()
        )

        val engine = TessellateEngine(context)
        val loaded = engine.uiRenderer.uiLayout
        assertEquals(0.1f, loaded.hotbar.background.u1, 1e-4f)
        assertEquals(0.8f, loaded.hotbar.background.u2, 1e-4f)
        assertEquals(0.05f, loaded.hotbar.selection.u1, 1e-4f)
        assertEquals(0.35f, loaded.hotbar.selection.v2, 1e-4f)
    }

    // =========================================================================
    // 2. Inventory Data Structure (9 slots, ItemStack, default selectedSlot = 0)
    // =========================================================================

    @Test
    fun `player inventory has 9 slots defaults to slot 0 and stacks matching itemIds`() {
        val inventory = Inventory()
        assertEquals(9, inventory.size)
        assertEquals(0, inventory.selectedSlot)
        for (i in 0 until 9) {
            assertNull(inventory.getSlot(i))
        }

        // Case-insensitive matching stacks "tessellate:dirt" and "Tessellate:dirt" together
        assertEquals(0, inventory.addItem("tessellate:dirt", 1))
        assertEquals(0, inventory.addItem("Tessellate:dirt", 2))

        val slot0 = inventory.getSlot(0)
        assertNotNull(slot0)
        assertEquals(ItemStack("Tessellate:dirt", 3), slot0)
        assertNull(inventory.getSlot(1))

        // Different item goes into next empty slot
        assertEquals(0, inventory.addItem("tessellate:stone", 5))
        assertEquals(ItemStack("Tessellate:stone", 5), inventory.getSlot(1))

        // Overflow past maxStackSize (64) spills into slot 2
        assertEquals(0, inventory.addItem("tessellate:dirt", 63))
        assertEquals(64, inventory.getSlot(0)?.count)
        assertEquals(ItemStack("Tessellate:dirt", 2), inventory.getSlot(2))
    }

    // =========================================================================
    // 3. Pickup Loop: Mine Dirt -> Drop Entity -> Walk Over -> Stack 1 -> 2 -> 3
    // =========================================================================

    @Test
    fun `mining dirt spawns ItemDropEntity and walking over drops stacks 1 to 3 in slot 0`() {
        val engine = TessellateEngine(context)
        val scene = engine.worldScene
        scene.world.clearEntities()

        // Create a clean flat stone floor at y=5 and place 3 mineable dirt blocks at y=6
        for (x in 18..26) {
            for (z in 18..26) {
                scene.world.setBlock(x, 5, z, BlockType.STONE)
                for (y in 6..15) {
                    scene.world.setBlock(x, y, z, BlockType.AIR)
                }
            }
        }
        val dirtPositions = listOf(
            BlockPos(20, 6, 20),
            BlockPos(22, 6, 20),
            BlockPos(24, 6, 20)
        )
        dirtPositions.forEach { scene.world.setBlock(it, BlockType.DIRT) }

        // Place player away from dirt blocks at (21.5, 6.0, 24.5)
        scene.player.posX = 21.5
        scene.player.posY = 6.0
        scene.player.posZ = 24.5
        scene.player.updateBoundingBox()

        // Mine all 3 dirt blocks (dirt hardness = 0.5f)
        for (pos in dirtPositions) {
            val hit = RaycastHit(pos, BlockType.DIRT, Direction.SOUTH, 3.0f)
            assertTrue(scene.startMining(pos))
            assertTrue(scene.updateMining(0.55f, hit))
            assertEquals(BlockType.AIR, scene.world.getBlock(pos))
        }

        // Verify 3 tiny dirt ItemDropEntities spawned in the world
        val drops = scene.world.entities.filterIsInstance<ItemDropEntity>()
        assertEquals(3, drops.size)
        assertTrue(drops.all { it.itemId == "Tessellate:dirt" })

        // Let gravity settle the drops onto the y=6 floor
        repeat(45) {
            scene.update(1f / 60f)
        }
        assertEquals(0, scene.player.inventory.getTotalCount("tessellate:dirt"))

        // Walk player over drop #1, drop #2, drop #3 sequentially and verify count updates 1 -> 2 -> 3
        scene.player.posX = 20.5
        scene.player.posZ = 20.5
        scene.update(1f / 60f)
        assertTrue(drops[0].isRemoved)
        assertEquals(1, scene.player.inventory.getSlot(0)?.count)

        scene.player.posX = 22.5
        scene.player.posZ = 20.5
        scene.update(1f / 60f)
        assertTrue(drops[1].isRemoved)
        assertEquals(2, scene.player.inventory.getSlot(0)?.count)

        scene.player.posX = 24.5
        scene.player.posZ = 20.5
        scene.update(1f / 60f)
        assertTrue(drops[2].isRemoved)
        assertEquals(3, scene.player.inventory.getSlot(0)?.count)
        assertEquals(0, scene.world.entities.size)
        assertEquals(ItemRegistry.DIRT, scene.selectedItem)
    }

    // =========================================================================
    // 4. Touch Input: 9-Slot Hotbar Centered + Tap Slot 2 + Jump Button Works
    // =========================================================================

    @Test
    fun `centered 9-slot hotbar switches selectedSlot on tap without interfering with jump or camera`() {
        val engine = TessellateEngine(context)
        engine.setAppState(AppState.PLAYING)
        engine.switchSceneMode(SceneMode.WORLD)
        engine.touchController.onSurfaceChanged(1920, 1080)
        engine.uiRenderer.onSurfaceChanged(1920, 1080)

        val slots = engine.uiRenderer.getHotbarSlotRects()
        assertEquals(9, slots.size)
        assertEquals(0, engine.worldScene.player.inventory.selectedSlot)

        // Centered horizontally at the bottom of the screen
        val bounds = engine.uiRenderer.hotbarBoundsRect
        assertEquals(960f, bounds.centerX(), 1.0f)
        assertTrue(bounds.bottom <= 1080f)
        assertTrue(
            "Hotbar must not overlap left D-pad",
            bounds.left >= engine.touchController.dpadRect.right
        )
        assertTrue(
            "Hotbar must not overlap right Jump button",
            bounds.right <= engine.uiRenderer.jumpButtonRect.left
        )

        val initialYaw = engine.worldScene.player.yaw

        // Tap the second hotbar slot (index 1)
        val slot1 = slots[1]
        val t0 = SystemClock.uptimeMillis()
        val downSlot1 = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, slot1.centerX(), slot1.centerY(), 0)
        assertTrue(engine.onTouchEvent(downSlot1))
        downSlot1.recycle()

        val upSlot1 = MotionEvent.obtain(t0, t0 + 20, MotionEvent.ACTION_UP, slot1.centerX(), slot1.centerY(), 0)
        assertTrue(engine.onTouchEvent(upSlot1))
        upSlot1.recycle()

        assertEquals(1, engine.worldScene.player.inventory.selectedSlot)
        assertEquals(initialYaw, engine.worldScene.player.yaw, 1e-4f)

        // Tapping jump button still triggers player jump cleanly
        val player = engine.worldScene.player
        player.spawnAtSurface(engine.worldScene.world, 24.5, 24.5)
        assertTrue(player.isGrounded)

        val jumpRect = engine.uiRenderer.jumpButtonRect
        val downJump = MotionEvent.obtain(t0 + 50, t0 + 50, MotionEvent.ACTION_DOWN, jumpRect.centerX(), jumpRect.centerY(), 0)
        assertTrue(engine.onTouchEvent(downJump))
        downJump.recycle()

        assertTrue("Jump button must still make player jump", player.velY > 0.0)
        assertFalse(player.isGrounded)
    }
}

// --- Merged from Tdd018InventoryAndCraftingTest.kt (6 tests) ---
/**
 * Comprehensive verification test suite for TDD-018:
 * Inventory UI & 3x3 Crafting Loop, RecipeRegistry, Invisible 10th-Slot Hitbox,
 * Hotbar Alignment, World Pause under AppState.INVENTORY, Drag & Drop, and Persistence.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd018InventoryAndCraftingTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        cleanupFiles()
        AndroidRegistryBootstrap.initialize(context = context, forceReinitialize = true)
    }

    @After
    fun tearDown() {
        cleanupFiles()
    }

    private fun cleanupFiles() {
        SettingsManager.resolveSettingsFile(context).delete()
        WorldSaveManager.getSavesRootDir(context).deleteRecursively()
        File(context.filesDir, "content").deleteRecursively()
        File(WorldSaveManager.getBaseFilesDir(context), "mods").deleteRecursively()
    }

    @Test
    fun `recipe registry loads oak_planks json at startup, freezes, matches shapelessly, and supports mod recipes`() {
        assertTrue("RecipeRegistry must freeze after RegistryBootstrap", RecipeRegistry.isFrozen)
        val planksRecipe = RecipeRegistry.get("tessellate:oak_planks")
        assertNotNull("tessellate:oak_planks recipe must be loaded from assets/content/recipes/", planksRecipe)
        assertEquals(1, planksRecipe!!.ingredients.size)
        assertEquals("tessellate:oak_log", planksRecipe.ingredients[0].normalizedItemId)
        assertEquals(1, planksRecipe.ingredients[0].count)
        assertEquals("tessellate:oak_planks", planksRecipe.resultItemId.lowercase())
        assertEquals(4, planksRecipe.resultCount)
        assertNotNull("tessellate:oak_planks item must be registered", ItemRegistry.get("tessellate:oak_planks"))

        // Shapeless match across every one of the 9 crafting grid positions
        for (slotIdx in 0 until InventoryScreen.CRAFTING_GRID_SIZE) {
            val grid = arrayOfNulls<ItemStack>(InventoryScreen.CRAFTING_GRID_SIZE)
            grid[slotIdx] = ItemStack("tessellate:oak_log", 1)
            val matched = RecipeRegistry.findMatch(grid)
            assertEquals("Recipe should match shapelessly at slot $slotIdx", planksRecipe.identifier, matched?.identifier)
        }

        // Extraneous ingredient must NOT match shapeless recipe
        val pollutedGrid = arrayOfNulls<ItemStack>(InventoryScreen.CRAFTING_GRID_SIZE)
        pollutedGrid[0] = ItemStack("tessellate:oak_log", 1)
        pollutedGrid[4] = ItemStack("tessellate:dirt", 1)
        assertNull("Extra unrelated item in 3x3 grid must not match oak_planks", RecipeRegistry.findMatch(pollutedGrid))

        // Post-freeze registration must fail safely
        val postFreeze = runCatching {
            RecipeRegistry.register(planksRecipe.copy())
        }
        assertTrue("Registering into frozen RecipeRegistry must throw", postFreeze.isFailure)

        // Mod recipe JSON under filesDir/content/recipes/ loads cleanly on bootstrap
        val modRecipesDir = File(context.filesDir, "content/recipes").apply { mkdirs() }
        File(modRecipesDir, "cobble_to_stone.json").writeText(
            """
            {
              "id": "example:cobble_to_stone",
              "ingredients": [
                { "item": "tessellate:cobblestone", "count": 2 }
              ],
              "result": { "item": "tessellate:stone", "count": 1 }
            }
            """.trimIndent()
        )
        AndroidRegistryBootstrap.initialize(context = context, forceReinitialize = true)
        val modRecipe = RecipeRegistry.get("example:cobble_to_stone")
        assertNotNull("Custom recipe JSON must load during bootstrap", modRecipe)
        assertEquals("tessellate:stone", modRecipe!!.resultItemId.lowercase())
    }

    @Test
    fun `UI_gui_inventory png texture and ui_layout json inventory coordinates load accurately`() {
        assertTrue(TextureConstants.ALL_UI_IDS.contains(TextureConstants.UI_GUI_INVENTORY))
        val path = TextureConstants.getAssetPath(TextureConstants.UI_GUI_INVENTORY)
        assertEquals("textures/UI_gui_inventory.png", path)

        val bmp = context.assets.open(path).use { BitmapFactory.decodeStream(it) }
        assertNotNull("UI_gui_inventory.png must decode cleanly from assets", bmp)
        assertEquals(256, bmp!!.width)
        assertEquals(256, bmp.height)
        bmp.recycle()

        val layout = UiLayoutLoader.load(context).inventory
        assertEquals(176f, layout.panelWidth, 0.01f)
        assertEquals(166f, layout.panelHeight, 0.01f)
        assertEquals(3, layout.craftingGrid.rows)
        assertEquals(3, layout.craftingGrid.cols)
        assertEquals(3, layout.mainInventory.rows)
        assertEquals(9, layout.mainInventory.cols)
        assertEquals(1, layout.hotbar.rows)
        assertEquals(9, layout.hotbar.cols)
        assertTrue(layout.panel.u2 > layout.panel.u1 && layout.panel.v2 > layout.panel.v1)
        assertTrue(layout.slot.u2 > layout.slot.u1 && layout.slot.v2 > layout.slot.v1)
        assertTrue(layout.craftingOutput.slotSize > 0f && layout.craftingOutput.innerSize > 0f)
    }

    @Test
    fun `invisible 10th hotbar slot opens AppState INVENTORY, aligns hotbar, pauses 3D world, and scrim tap closes`() {
        val engine = TessellateEngine(context)
        awaitJob(engine.initialSettingsLoadJob)
        try {
            engine.startWorldSession(WorldSession("InvWorld", GameMode.SURVIVAL, WorldType.FLAT, 123L))
            engine.onSurfaceChanged(1920, 1080)

            val ui = engine.uiRenderer
            val hudHotbar = ui.getHotbarSlotRects()
            assertEquals(Inventory.HOTBAR_SIZE, hudHotbar.size)

            // Verify invisible 10th-slot hitbox sits right next to slot 8 & is NOT in visual button lists
            val slot8 = hudHotbar[8]
            val hotspot = ui.inventoryHotspotRect
            assertFalse("Invisible 10th hotbar slot hitbox must be computed", hotspot.isEmpty)
            assertEquals(slot8.right, hotspot.left, 1.0f)
            assertEquals(slot8.top, hotspot.top, 1.0f)
            assertEquals(slot8.bottom, hotspot.bottom, 1.0f)
            assertTrue("HUD mode must have no active menu buttons", ui.getActiveMenuButtons().isEmpty())

            // Tap invisible hitbox -> switches to AppState.INVENTORY
            tapPoint(engine, hotspot.centerX(), hotspot.centerY())
            assertEquals(AppState.INVENTORY, engine.currentAppState)

            // Verify inventory screen slot counts & HUD-aligned hotbar coordinates
            val invScreen = ui.inventoryScreen
            assertEquals(9, invScreen.getCraftingSlotRects().size)
            assertNotNull(invScreen.getCraftingOutputSlotRect())
            assertEquals(27, invScreen.getMainInventorySlotRects().size)
            val invHotbar = invScreen.getHotbarSlotRects()
            assertEquals(9, invHotbar.size)
            for (i in 0 until Inventory.HOTBAR_SIZE) {
                assertTrue(
                    "Inventory hotbar slot $i centerX must align with HUD hotbar slot",
                    abs(hudHotbar[i].centerX() - invHotbar[i].centerX()) <= 1.5f
                )
                assertTrue(
                    "Inventory hotbar slot $i centerY must align with HUD hotbar slot",
                    abs(hudHotbar[i].centerY() - invHotbar[i].centerY()) <= 1.5f
                )
            }

            // Verify 3D world and player physics pause while AppState.INVENTORY is open
            val player = engine.worldScene.player
            player.posY += 3.0
            player.velY = -1.0
            val frozenX = player.posX
            val frozenY = player.posY
            val frozenZ = player.posZ
            val drop = ItemDropEntity(position = Vec3(player.posX + 1.5, player.posY, player.posZ), itemId = "tessellate:dirt")
            engine.worldScene.world.spawnEntity(drop)
            val dropYBefore = drop.position.y

            repeat(5) {
                Thread.sleep(10L)
                engine.onDrawFrame()
            }
            assertEquals(frozenX, player.posX, 1e-5)
            assertEquals(frozenY, player.posY, 1e-5)
            assertEquals(frozenZ, player.posZ, 1e-5)
            assertEquals(dropYBefore, drop.position.y, 1e-5)
            assertEquals(0, drop.tickCount)

            // Put an item in crafting grid so we verify closing via scrim returns it safely
            invScreen.setCraftingGridSlot(0, ItemStack("tessellate:dirt", 3))

            val panel = invScreen.panelRect
            val outsideX = (panel.left * 0.5f).coerceAtLeast(4f)
            val outsideY = 20f
            assertFalse(panel.contains(outsideX, outsideY))

            // Double-tapping / bouncing right on the open-inventory hotspot or outside right after opening must NOT close
            tapPoint(engine, hotspot.centerX(), hotspot.centerY())
            assertEquals("Re-tapping open hotspot right away must keep inventory open", AppState.INVENTORY, engine.currentAppState)
            tapPoint(engine, outsideX, outsideY)
            assertEquals("Outside tap within open cooldown must not accidentally close inventory", AppState.INVENTORY, engine.currentAppState)

            // Advance past open cooldown; tapping on hotspot right edge or tight panel border must STILL keep inventory open
            ShadowSystemClock.advanceBy(InventoryScreen.OPEN_DISMISS_COOLDOWN_MS + 100L, TimeUnit.MILLISECONDS)
            tapPoint(engine, hotspot.right - 4f, hotspot.centerY())
            assertEquals("Re-tapping open hotspot outside panel border must not close inventory", AppState.INVENTORY, engine.currentAppState)
            tapPoint(engine, panel.left - 8f, panel.centerY())
            assertEquals("Grazing panel edge inside forgiving bezel must not close inventory", AppState.INVENTORY, engine.currentAppState)

            // Tapping well outside the safe bezel in darkened scrim after cooldown closes inventory cleanly
            tapPoint(engine, outsideX, outsideY)

            assertEquals(AppState.PLAYING, engine.currentAppState)
            assertNull(invScreen.getCraftingGridSlot(0))
            assertEquals("tessellate:dirt", player.inventory.getSlot(0)?.itemId?.lowercase())
            assertEquals(3, player.inventory.getSlot(0)?.count)
        } finally {
            engine.worldScene.destroySession()
        }
    }

    @Test
    fun `tap to pick and place, cursor tracking, stack merge, swap, and drag-and-drop move items across all slots`() {
        val engine = TessellateEngine(context)
        awaitJob(engine.initialSettingsLoadJob)
        try {
            engine.startWorldSession(WorldSession("DragWorld", GameMode.SURVIVAL, WorldType.FLAT, 456L))
            engine.onSurfaceChanged(1920, 1080)

            val playerInv = engine.worldScene.player.inventory
            assertEquals(Inventory.TOTAL_SIZE, playerInv.size) // 36 slots: 0..8 hotbar, 9..35 main

            playerInv.setSlot(0, ItemStack("tessellate:oak_log", 10))
            playerInv.setSlot(9, ItemStack("tessellate:dirt", 5)) // Main inventory index 0
            playerInv.setSlot(2, ItemStack("tessellate:stone", 3)) // Hotbar slot 2

            engine.openInventory()
            assertEquals(AppState.INVENTORY, engine.currentAppState)
            val invScreen = engine.uiRenderer.inventoryScreen
            val hotbarRects = invScreen.getHotbarSlotRects()
            val mainRects = invScreen.getMainInventorySlotRects()
            val craftRects = invScreen.getCraftingSlotRects()

            // 1. Tap-to-pick hotbar slot 0 -> item moves to held cursor stack
            tapPoint(engine, hotbarRects[0].centerX(), hotbarRects[0].centerY())
            assertNull(playerInv.getSlot(0))
            assertEquals("tessellate:oak_log", invScreen.heldItem?.itemId?.lowercase())
            assertEquals(10, invScreen.heldItem?.count)

            // 2. Move pointer across screen & tap empty main inventory slot 1 (inventory index 10) -> places item
            val targetMain1 = mainRects[1]
            tapPoint(engine, targetMain1.centerX(), targetMain1.centerY())
            assertNull(invScreen.heldItem)
            assertEquals("tessellate:oak_log", playerInv.getSlot(10)?.itemId?.lowercase())
            assertEquals(10, playerInv.getSlot(10)?.count)
            assertEquals(targetMain1.centerX(), invScreen.cursorX, 1f)

            // 3. Single-gesture Drag & Drop from main inventory slot 0 (dirt x5) -> hotbar slot 4
            val srcMain0 = mainRects[0]
            val dstHotbar4 = hotbarRects[4]
            val t0 = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, srcMain0.centerX(), srcMain0.centerY(), 0)
            engine.onTouchEvent(down)
            down.recycle()
            assertEquals("tessellate:dirt", invScreen.heldItem?.itemId?.lowercase())
            assertNull(playerInv.getSlot(9))

            val midX = (srcMain0.centerX() + dstHotbar4.centerX()) * 0.5f
            val midY = (srcMain0.centerY() + dstHotbar4.centerY()) * 0.5f
            val move = MotionEvent.obtain(t0, t0 + 25, MotionEvent.ACTION_MOVE, midX, midY, 0)
            engine.onTouchEvent(move)
            move.recycle()
            assertEquals(midX, invScreen.cursorX, 1f)
            assertEquals(midY, invScreen.cursorY, 1f)

            val up = MotionEvent.obtain(t0, t0 + 50, MotionEvent.ACTION_UP, dstHotbar4.centerX(), dstHotbar4.centerY(), 0)
            engine.onTouchEvent(up)
            up.recycle()
            assertNull(invScreen.heldItem)
            assertEquals("tessellate:dirt", playerInv.getSlot(4)?.itemId?.lowercase())
            assertEquals(5, playerInv.getSlot(4)?.count)

            // 4. Swap different items: pick stone x3 from hotbar 2 -> tap oak_log x10 in main 1 -> swaps cleanly
            tapPoint(engine, hotbarRects[2].centerX(), hotbarRects[2].centerY())
            assertEquals("tessellate:stone", invScreen.heldItem?.itemId?.lowercase())
            tapPoint(engine, targetMain1.centerX(), targetMain1.centerY())
            assertEquals("tessellate:stone", playerInv.getSlot(10)?.itemId?.lowercase())
            assertEquals(3, playerInv.getSlot(10)?.count)
            assertEquals("tessellate:oak_log", invScreen.heldItem?.itemId?.lowercase())
            assertEquals(10, invScreen.heldItem?.count)

            // Place held oak_log into crafting grid slot 4
            tapPoint(engine, craftRects[4].centerX(), craftRects[4].centerY())
            assertNull(invScreen.heldItem)
            assertEquals("tessellate:oak_log", invScreen.getCraftingGridSlot(4)?.itemId?.lowercase())
        } finally {
            engine.worldScene.destroySession()
        }
    }

    @Test
    fun `crafting loop turns oak_log in 3x3 grid into 4 oak_planks and consumes ingredient on output tap`() {
        val engine = TessellateEngine(context)
        awaitJob(engine.initialSettingsLoadJob)
        try {
            engine.startWorldSession(WorldSession("CraftWorld", GameMode.SURVIVAL, WorldType.FLAT, 789L))
            engine.onSurfaceChanged(1920, 1080)

            val playerInv = engine.worldScene.player.inventory
            playerInv.setSlot(0, ItemStack("tessellate:oak_log", 2))

            engine.openInventory()
            val invScreen = engine.uiRenderer.inventoryScreen
            val hotbarRects = invScreen.getHotbarSlotRects()
            val craftRects = invScreen.getCraftingSlotRects()
            val outputRect = invScreen.getCraftingOutputSlotRect()!!

            // Move 2x oak_log from hotbar 0 into crafting grid slot 4 (center)
            tapPoint(engine, hotbarRects[0].centerX(), hotbarRects[0].centerY())
            tapPoint(engine, craftRects[4].centerX(), craftRects[4].centerY())

            // Matched recipe preview appears in output slot
            val preview = invScreen.getCraftResultPreview()
            assertNotNull("3x3 grid with oak_log must match oak_planks recipe", preview)
            assertEquals("tessellate:oak_planks", preview!!.itemId.lowercase())
            assertEquals(4, preview.count)

            // First output tap: consumes 1 oak_log (leaving 1) and adds 4 oak_planks to inventory
            tapPoint(engine, outputRect.centerX(), outputRect.centerY())
            assertEquals(1, invScreen.getCraftingGridSlot(4)?.count)
            assertEquals(4, playerInv.getSlot(0)?.count)
            assertEquals("tessellate:oak_planks", playerInv.getSlot(0)?.itemId?.lowercase())
            assertNotNull("Second oak_log remaining in grid keeps preview active", invScreen.getCraftResultPreview())

            // Second output tap: consumes final oak_log and stacks total 8 oak_planks in inventory
            tapPoint(engine, outputRect.centerX(), outputRect.centerY())
            assertNull(invScreen.getCraftingGridSlot(4))
            assertNull(invScreen.getCraftResultPreview())
            assertEquals("tessellate:oak_planks", playerInv.getSlot(0)?.itemId?.lowercase())
            assertEquals(8, playerInv.getSlot(0)?.count)
        } finally {
            engine.worldScene.destroySession()
        }
    }

    @Test
    fun `36-slot inventory including main 27-slot storage persists cleanly across world save and reload`() {
        val session = WorldSession("InvPersistWorld", GameMode.SURVIVAL, WorldType.FLAT, 321L)
        val engine = TessellateEngine(context)
        awaitJob(engine.initialSettingsLoadJob)
        try {
            engine.startWorldSession(session)
            val inv = engine.worldScene.player.inventory
            inv.setSlot(3, ItemStack("tessellate:oak_log", 12))
            inv.setSlot(25, ItemStack("tessellate:oak_planks", 16))
            engine.saveAndQuitToWorldSelect()
        } finally {
            engine.worldScene.destroySession()
        }

        val reloadedEngine = TessellateEngine(context)
        awaitJob(reloadedEngine.initialSettingsLoadJob)
        try {
            val saves = WorldSaveManager.listSavedWorlds(context)
            val saved = saves.first { it.worldName == "InvPersistWorld" }
            reloadedEngine.loadSavedWorld(saved)

            val loadedInv = reloadedEngine.worldScene.player.inventory
            assertEquals("tessellate:oak_log", loadedInv.getSlot(3)?.itemId?.lowercase())
            assertEquals(12, loadedInv.getSlot(3)?.count)
            assertEquals("tessellate:oak_planks", loadedInv.getSlot(25)?.itemId?.lowercase())
            assertEquals(16, loadedInv.getSlot(25)?.count)
        } finally {
            reloadedEngine.worldScene.destroySession()
        }
    }

    private fun tapPoint(engine: TessellateEngine, x: Float, y: Float) {
        val t = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(t, t + 20, MotionEvent.ACTION_UP, x, y, 0)
        engine.onTouchEvent(down)
        engine.onTouchEvent(up)
        down.recycle()
        up.recycle()
    }

    private fun awaitJob(job: Job, timeoutMs: Long = 10_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!job.isCompleted && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(5)
        }
        ShadowLooper.idleMainLooper()
        assertTrue("Expected coroutine Job to finish within ${timeoutMs}ms", job.isCompleted)
    }
}

// --- Merged from EntityAndItemDropTest.kt (9 tests) ---
/**
 * Verification test suite for TDD-007 PRIME: Base Entity & ItemDrop.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EntityAndItemDropTest {

    // =========================================================================
    // 1. Math Primitives (Vec3)
    // =========================================================================

    @Test
    fun `vec3 supports basic position and velocity math operations`() {
        val pos = Vec3(1.0, 2.0, 3.0)
        val vel = Vec3(0.0, -4.0, 2.0)

        val next = pos + vel * 0.5
        assertEquals(1.0, next.x, 1e-4)
        assertEquals(0.0, next.y, 1e-4)
        assertEquals(4.0, next.z, 1e-4)

        val delta = next - pos
        assertEquals(0.0, delta.x, 1e-4)
        assertEquals(-2.0, delta.y, 1e-4)
        assertEquals(1.0, delta.z, 1e-4)

        pos.addLocal(vel * 0.25)
        assertEquals(1.0, pos.x, 1e-4)
        assertEquals(1.0, pos.y, 1e-4)
        assertEquals(3.5, pos.z, 1e-4)
    }

    // =========================================================================
    // 2. Base Entity Physics & Subclass Bounding-Box Ownership
    // =========================================================================

    @Test
    fun `base entity applies time-scaled gravity in seconds and updates subclass bounding box`() {
        val world = clearColumnWorld()
        val halfW = 0.5
        val height = 1.5

        val customEntity = object : Entity(
            position = Vec3(10.5, 12.0, 10.5),
            boundingBox = AABB(10.5 - halfW, 12.0, 10.5 - halfW, 10.5 + halfW, 12.0 + height, 10.5 + halfW)
        ) {
            override fun updateBoundingBox() {
                boundingBox.set(
                    position.x - halfW,
                    position.y,
                    position.z - halfW,
                    position.x + halfW,
                    position.y + height,
                    position.z + halfW
                )
            }
        }

        val dt = 0.25f
        customEntity.tick(world, dt)

        val expectedVy = -Entity.GRAVITY * dt.toDouble()
        val expectedY = 12.0 + expectedVy * dt.toDouble()
        assertEquals(expectedVy, customEntity.velocity.y, 1e-4)
        assertEquals(expectedY, customEntity.position.y, 1e-4)

        // Verify subclass owns its custom 1.0 x 1.5 x 1.0 dimensions
        assertEquals(1.0, customEntity.boundingBox.maxX - customEntity.boundingBox.minX, 1e-4)
        assertEquals(1.5, customEntity.boundingBox.maxY - customEntity.boundingBox.minY, 1e-4)
        assertEquals(1.0, customEntity.boundingBox.maxZ - customEntity.boundingBox.minZ, 1e-4)
        assertEquals(expectedY, customEntity.boundingBox.minY, 1e-4)
        assertEquals(expectedY + 1.5, customEntity.boundingBox.maxY, 1e-4)
    }

    // =========================================================================
    // 3. ItemDropEntity Hitbox & Collision
    // =========================================================================

    @Test
    fun `item drop entity has 0_25 cube hitbox centered horizontally and resting on position y`() {
        val drop = ItemDropEntity(Vec3(5.0, 10.0, 7.0))

        assertEquals(0.25, drop.boundingBox.maxX - drop.boundingBox.minX, 1e-4)
        assertEquals(0.25, drop.boundingBox.maxY - drop.boundingBox.minY, 1e-4)
        assertEquals(0.25, drop.boundingBox.maxZ - drop.boundingBox.minZ, 1e-4)
        assertEquals(4.875, drop.boundingBox.minX, 1e-4)
        assertEquals(5.125, drop.boundingBox.maxX, 1e-4)
        assertEquals(10.0, drop.boundingBox.minY, 1e-4)
        assertEquals(10.25, drop.boundingBox.maxY, 1e-4)
        assertEquals(6.875, drop.boundingBox.minZ, 1e-4)
        assertEquals(7.125, drop.boundingBox.maxZ, 1e-4)
    }

    @Test
    fun `item drop collides cleanly with solid block below and snaps to block top`() {
        val world = clearColumnWorld()
        // Solid 1-block floor at (10, 5, 10) -> top surface at Y = 6.0
        world.setBlock(10, 5, 10, BlockType.STONE)

        val drop = ItemDropEntity(Vec3(10.5, 8.0, 10.5))
        world.spawnEntity(drop)

        // Simulate 60Hz ticks for 1.5 seconds
        repeat(90) {
            world.tickEntities(1f / 60f)
        }

        assertEquals(6.0, drop.position.y, 1e-4)
        assertEquals(0.0, drop.velocity.y, 1e-4)
        assertEquals(6.0, drop.boundingBox.minY, 1e-4)
        assertEquals(6.25, drop.boundingBox.maxY, 1e-4)
    }

    @Test
    fun `item drop does not tunnel through 1-block thick floor under large timestep`() {
        val world = clearColumnWorld()
        world.setBlock(12, 10, 12, BlockType.GRASS) // Top is Y = 11.0

        val drop = ItemDropEntity(Vec3(12.5, 15.0, 12.5))
        // Large single timestep where unconstrained fall exceeds 1 block
        drop.tick(world, 1.0f)

        assertEquals(11.0, drop.position.y, 1e-4)
        assertEquals(0.0, drop.velocity.y, 1e-4)
    }

    @Test
    fun `item drop passes through air and custom non-solid blocks without colliding`() {
        val world = clearColumnWorld()
        // Place a STONE block at (8, 5, 8) and a solid floor much lower at (8, 1, 8)
        world.setBlock(8, 5, 8, BlockType.STONE)
        world.setBlock(8, 1, 8, BlockType.DIRT)

        // Subclass treats STONE as non-solid (only DIRT is solid) to verify isBlockSolid rule
        val passThroughDrop = object : ItemDropEntity(Vec3(8.5, 7.0, 8.5)) {
            override fun isBlockSolid(block: BlockType): Boolean {
                return block != BlockType.AIR && block != BlockType.STONE
            }
        }

        repeat(60) {
            passThroughDrop.tick(world, 1f / 60f)
        }

        // Should have passed cleanly through AIR and non-solid STONE (Y=5) and landed on DIRT (top Y=2.0)
        assertEquals(2.0, passThroughDrop.position.y, 1e-4)
        assertEquals(0.0, passThroughDrop.velocity.y, 1e-4)
    }

    // =========================================================================
    // 4. World Entity Iteration Safety & Lifecycle
    // =========================================================================

    @Test
    fun `removing entities during tick does not throw ConcurrentModificationException and prunes removed`() {
        val world = clearColumnWorld()
        world.setBlock(15, 2, 15, BlockType.STONE)

        lateinit var selfRemoving: Entity
        selfRemoving = object : ItemDropEntity(Vec3(15.5, 10.0, 15.5)) {
            override fun tick(world: World, deltaTime: Float) {
                super.tick(world, deltaTime)
                world.removeEntity(this)
            }
        }
        val survivor = ItemDropEntity(Vec3(15.5, 10.0, 15.5))

        world.spawnEntity(selfRemoving)
        world.spawnEntity(survivor)

        world.tickEntities(0.05f)

        assertTrue(selfRemoving.isRemoved)
        assertFalse(world.entities.contains(selfRemoving))
        assertEquals(1, world.entities.size)
        assertTrue(world.entities.contains(survivor))
    }

    @Test
    fun `spawning entity during tick defers its first tick until the next frame`() {
        val world = clearColumnWorld()
        var childTickCount = 0
        val child = object : ItemDropEntity(Vec3(20.5, 15.0, 20.5)) {
            override fun tick(world: World, deltaTime: Float) {
                childTickCount++
                super.tick(world, deltaTime)
            }
        }

        val spawner = object : ItemDropEntity(Vec3(20.5, 15.0, 20.5)) {
            var spawned = false
            override fun tick(world: World, deltaTime: Float) {
                super.tick(world, deltaTime)
                if (!spawned) {
                    spawned = true
                    world.spawnEntity(child)
                }
            }
        }

        val scene = WorldScene()
        scene.world.clearEntities()
        scene.world.spawnEntity(spawner)

        // Frame 1: spawner spawns child during tick -> child should be registered after iteration, 0 ticks yet
        scene.update(0.05f)
        assertEquals(0, childTickCount)
        assertTrue(scene.world.entities.contains(child))

        // Frame 2: child ticks once
        scene.update(0.05f)
        assertEquals(1, childTickCount)
    }

    // =========================================================================
    // 5. Debug ItemDrop Spawn Integration
    // =========================================================================

    @Test
    fun `spawnDebugItemDrop in world mode spawns ItemDropEntity ahead and above player`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val engine = TessellateEngine(context)
        engine.setAppState(AppState.PLAYING)
        engine.switchSceneMode(SceneMode.WORLD)
        engine.uiRenderer.onSurfaceChanged(1920, 1080)

        val scene = engine.worldScene
        scene.player.posX = 24.5
        scene.player.posY = 18.0
        scene.player.posZ = 24.5
        scene.player.yaw = 0f // Looking toward -Z
        scene.player.pitch = 0f
        engine.camera.setFirstPersonView(
            scene.player.posX,
            scene.player.eyeY,
            scene.player.posZ,
            scene.player.pitch,
            scene.player.yaw
        )
        scene.world.clearEntities()

        val drop = scene.spawnDebugItemDrop(engine.camera)

        assertEquals(1, scene.world.entities.size)
        assertTrue(scene.world.entities.first() === drop)
        // Expected: ~3 blocks along -Z from (24.5, eyeY, 24.5), ~5 blocks up
        assertEquals(24.5, drop.position.x, 1e-3)
        assertEquals(scene.player.eyeY + 5.0, drop.position.y, 1e-3)
        assertEquals(21.5, drop.position.z, 1e-3)
    }

    private fun clearColumnWorld(): World {
        val world = World(chunksX = 3, chunksY = 2, chunksZ = 3)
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
