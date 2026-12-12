package com.nitrous.tessellate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.entity.ItemDropEntity
import com.nitrous.tessellate.item.Item
import com.nitrous.tessellate.item.ItemRegistry
import com.nitrous.tessellate.item.ItemType
import com.nitrous.tessellate.item.ToolMaterial
import com.nitrous.tessellate.item.ToolMaterialRegistry
import com.nitrous.tessellate.player.Player
import com.nitrous.tessellate.registry.AndroidRegistryBootstrap
import com.nitrous.tessellate.registry.Identifier
import com.nitrous.tessellate.scene.WorldScene
import com.nitrous.tessellate.world.BlockPos
import com.nitrous.tessellate.world.BlockType
import com.nitrous.tessellate.world.Direction
import com.nitrous.tessellate.world.RaycastHit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Verification test suite for TDD-026B: Mining Math & The Tier Gate.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd026bMiningMathAndTierGateTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "content").deleteRecursively()
        AndroidRegistryBootstrap.initialize(context = context, forceReinitialize = true)
    }

    @After
    fun tearDown() {
        File(context.filesDir, "content").deleteRecursively()
        AndroidRegistryBootstrap.initialize(context = context, forceReinitialize = true)
    }

    @Test
    fun `empty hand fallback constants are defined and used for non-tool items`() {
        assertEquals(0.0f, Player.HAND_MINING_POWER, 0.0001f)
        assertEquals(1.0f, Player.HAND_MINING_SPEED, 0.0001f)
        assertEquals(0.0f, WorldScene.HAND_MINING_POWER, 0.0001f)
        assertEquals(1.0f, WorldScene.HAND_MINING_SPEED, 0.0001f)

        val scene = WorldScene()
        val dirtPos = BlockPos(10, 5, 10)
        scene.world.setBlock(dirtPos, BlockType.DIRT) // hardness = 0.5f, requiredPower = 0.0f
        val hit = RaycastHit(dirtPos, BlockType.DIRT, Direction.UP, 2.0f)

        // Holding a non-tool block item falls back to hand speed 1.0f and power 0.0f
        scene.selectedItem = ItemRegistry.RUBIDIUM_INGOT
        assertTrue(scene.startMining(dirtPos))
        assertFalse(scene.updateMining(0.25f, hit))
        assertEquals(0.5f, scene.miningProgress, 0.001f)

        assertTrue(scene.updateMining(0.25f, hit))
        assertEquals(BlockType.AIR, scene.world.getBlock(dirtPos))
        val drops = scene.world.entities.filterIsInstance<ItemDropEntity>()
        assertEquals(1, drops.size)
        assertEquals("Tessellate:dirt", drops[0].itemId)
    }

    @Test
    fun `empty hand on stone takes 10x penalty (15 seconds) and drops nothing`() {
        val scene = WorldScene()
        scene.world.clearEntities()
        scene.selectedItem = ItemRegistry.AIR // Empty hand: power = 0.0f, speed = 1.0f

        val stonePos = BlockPos(12, 5, 12)
        scene.world.setBlock(stonePos, BlockType.STONE) // hardness = 1.5f, requiredPower = 1.0f
        val hit = RaycastHit(stonePos, BlockType.STONE, Direction.NORTH, 2.0f)

        assertTrue(scene.startMining(stonePos))

        // At 1.5s, underpowered effectiveSpeed = 1.0 * 0.1 = 0.1 -> progress = 1.5 / 15.0 = 0.1f (not broken!)
        assertFalse(scene.updateMining(1.5f, hit))
        assertEquals(0.1f, scene.miningProgress, 0.001f)
        assertEquals(BlockType.STONE, scene.world.getBlock(stonePos))

        // Remaining 13.5s (15.0s total) breaks Stone to AIR, but spawns NO drops
        assertTrue(scene.updateMining(13.5f, hit))
        assertEquals(BlockType.AIR, scene.world.getBlock(stonePos))
        assertTrue(
            "Empty hand breaking Stone must not spawn any drops",
            scene.world.entities.filterIsInstance<ItemDropEntity>().isEmpty()
        )
    }

    @Test
    fun `wooden pickaxe meets stone tier gate, mines at wood speed, and spawns drop`() {
        val scene = WorldScene()
        scene.world.clearEntities()
        val woodPickaxe = Item(
            identifier = Identifier.of("test", "wooden_pickaxe"),
            displayName = "Wooden Pickaxe",
            maxStackSize = 1,
            itemType = ItemType.TOOL,
            toolType = "pickaxe",
            material = ToolMaterialRegistry.WOOD // miningPower = 1.0f, miningSpeed = 2.0f
        )
        scene.selectedItem = woodPickaxe

        val stonePos = BlockPos(14, 5, 14)
        scene.world.setBlock(stonePos, BlockType.STONE) // hardness = 1.5f, requiredPower = 1.0f
        val hit = RaycastHit(stonePos, BlockType.STONE, Direction.UP, 2.0f)

        // Break time = 1.5 / 2.0 = 0.75s
        assertTrue(scene.startMining(stonePos))
        assertFalse(scene.updateMining(0.375f, hit))
        assertEquals(0.5f, scene.miningProgress, 0.001f)

        assertTrue(scene.updateMining(0.375f, hit))
        assertEquals(BlockType.AIR, scene.world.getBlock(stonePos))

        val drops = scene.world.entities.filterIsInstance<ItemDropEntity>()
        assertEquals(1, drops.size)
        assertEquals("Tessellate:stone", drops[0].itemId)
    }

    @Test
    fun `diamond pickaxe mines stone cleanly with float speed formula`() {
        val scene = WorldScene()
        scene.world.clearEntities()
        val diamondPickaxe = Item(
            identifier = Identifier.of("test", "diamond_pickaxe"),
            displayName = "Diamond Pickaxe",
            maxStackSize = 1,
            itemType = ItemType.TOOL,
            toolType = "pickaxe",
            material = ToolMaterialRegistry.DIAMOND // miningPower = 2.5f, miningSpeed = 5.84f
        )
        scene.selectedItem = diamondPickaxe

        val stonePos = BlockPos(15, 5, 15)
        scene.world.setBlock(stonePos, BlockType.STONE) // hardness = 1.5f, requiredPower = 1.0f
        val hit = RaycastHit(stonePos, BlockType.STONE, Direction.UP, 2.0f)

        // With diamond.json speed 5.84f: breakDuration = 1.5f / 5.84f = ~0.25685s
        assertTrue(scene.startMining(stonePos))
        assertFalse(scene.updateMining(0.128f, hit))
        assertEquals(0.128f / (1.5f / 5.84f), scene.miningProgress, 0.005f)
        assertTrue(scene.updateMining(0.130f, hit))
        assertEquals(BlockType.AIR, scene.world.getBlock(stonePos))
        assertEquals(1, scene.world.entities.filterIsInstance<ItemDropEntity>().size)

        // Verify exact 1.5 / 6.5 = 0.23077s behavior for a speed-6.5 tool as well
        val speed65Tool = Item(
            identifier = Identifier.of("test", "speed65_pickaxe"),
            displayName = "Speed 6.5 Pickaxe",
            maxStackSize = 1,
            itemType = ItemType.TOOL,
            toolType = "pickaxe",
            material = ToolMaterial(
                identifier = Identifier.of("test", "speed65"),
                hslShift = listOf(0, 0, 0),
                miningPower = 2.5f,
                miningSpeed = 6.5f,
                durability = 1000
            )
        )
        scene.world.clearEntities()
        scene.selectedItem = speed65Tool
        val stonePos2 = BlockPos(16, 5, 15)
        scene.world.setBlock(stonePos2, BlockType.STONE)
        val hit2 = RaycastHit(stonePos2, BlockType.STONE, Direction.UP, 2.0f)

        assertTrue(scene.startMining(stonePos2))
        assertFalse(scene.updateMining(0.22f, hit2))
        assertTrue(scene.updateMining(0.015f, hit2)) // 0.235s > 0.2308s
        assertEquals(BlockType.AIR, scene.world.getBlock(stonePos2))
        assertEquals(1, scene.world.entities.filterIsInstance<ItemDropEntity>().size)
    }

    @Test
    fun `underpowered iron pickaxe breaks sapphire ore 10x slower with no drop while diamond harvests it`() {
        val scene = WorldScene()
        scene.world.clearEntities()

        val sapphirePos = BlockPos(18, 5, 18)
        scene.world.setBlock(sapphirePos, BlockType.SAPPHIRE_ORE) // hardness = 4.0f, requiredPower = 2.5f
        val hit = RaycastHit(sapphirePos, BlockType.SAPPHIRE_ORE, Direction.UP, 2.0f)

        // Iron pickaxe: power = 2.0f (< 2.5f), speed = 4.28f -> effectiveSpeed = 0.428f
        scene.selectedItem = ItemRegistry.IRON_PICKAXE
        assertTrue(scene.startMining(sapphirePos))
        // After 4.0 / 4.28 = 0.935s (what full speed would take), progress is only ~0.10f
        assertFalse(scene.updateMining(4.0f / 4.28f, hit))
        assertEquals(0.1f, scene.miningProgress, 0.005f)

        // Finish full 10x underpowered break duration
        assertTrue(scene.updateMining(9.0f * (4.0f / 4.28f) + 0.01f, hit))
        assertEquals(BlockType.AIR, scene.world.getBlock(sapphirePos))
        assertTrue(
            "Underpowered Iron Pickaxe must not drop Sapphire Ore",
            scene.world.entities.filterIsInstance<ItemDropEntity>().isEmpty()
        )

        // Now mine Sapphire Ore with Diamond power (2.5f >= 2.5f)
        val sapphirePos2 = BlockPos(19, 5, 18)
        scene.world.setBlock(sapphirePos2, BlockType.SAPPHIRE_ORE)
        val hit2 = RaycastHit(sapphirePos2, BlockType.SAPPHIRE_ORE, Direction.UP, 2.0f)
        scene.selectedItem = Item(
            identifier = Identifier.of("test", "diamond_pickaxe"),
            displayName = "Diamond Pickaxe",
            maxStackSize = 1,
            itemType = ItemType.TOOL,
            toolType = "pickaxe",
            material = ToolMaterialRegistry.DIAMOND
        )

        assertTrue(scene.startMining(sapphirePos2))
        assertTrue(scene.updateMining(4.0f / 5.84f + 0.01f, hit2))
        assertEquals(BlockType.AIR, scene.world.getBlock(sapphirePos2))
        val drops = scene.world.entities.filterIsInstance<ItemDropEntity>()
        assertEquals(1, drops.size)
        assertEquals("Tessellate:sapphire_ore", drops[0].itemId)
    }

    @Test
    fun `zero effective speed guard prevents NaN crashes and uses 9999s fallback duration`() {
        val scene = WorldScene()
        scene.world.clearEntities()
        val zeroSpeedTool = Item(
            identifier = Identifier.of("test", "zero_speed_tool"),
            displayName = "Broken Pickaxe",
            maxStackSize = 1,
            itemType = ItemType.TOOL,
            toolType = "pickaxe",
            material = ToolMaterial(
                identifier = Identifier.of("test", "broken"),
                hslShift = listOf(0, 0, 0),
                miningPower = 1.0f,
                miningSpeed = 0.0f,
                durability = 10
            )
        )
        scene.selectedItem = zeroSpeedTool

        val stonePos = BlockPos(10, 5, 10)
        scene.world.setBlock(stonePos, BlockType.STONE)
        val hit = RaycastHit(stonePos, BlockType.STONE, Direction.UP, 2.0f)

        assertTrue(scene.startMining(stonePos))
        assertFalse(scene.updateMining(1.0f, hit))
        assertTrue(scene.miningProgress.isFinite())
        assertFalse(scene.miningProgress.isNaN())
        assertEquals(1.0f / 9999f, scene.miningProgress, 0.0001f)
        assertEquals(BlockType.STONE, scene.world.getBlock(stonePos))
    }

    @Test
    fun `creative mode instaMine breaks high-tier blocks in 1 tick and allows drop even empty-handed`() {
        val scene = WorldScene()
        scene.world.clearEntities()
        scene.selectedItem = ItemRegistry.AIR // Empty hand
        scene.player.isInstaMine = true

        val rubidiumPos = BlockPos(20, 5, 20)
        scene.world.setBlock(rubidiumPos, BlockType.RUBIDIUM_ORE) // hardness = 4.5f, requiredPower = 3.0f
        val hit = RaycastHit(rubidiumPos, BlockType.RUBIDIUM_ORE, Direction.UP, 2.0f)

        assertTrue(scene.startMining(rubidiumPos))
        assertTrue(scene.updateMining(0.001f, hit))
        assertEquals(BlockType.AIR, scene.world.getBlock(rubidiumPos))

        val drops = scene.world.entities.filterIsInstance<ItemDropEntity>()
        assertEquals(1, drops.size)
        assertEquals("Tessellate:rubidium_ore", drops[0].itemId)
    }
}
