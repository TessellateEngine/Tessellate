// Total tests in this file: 25
package com.nitrous.tessellate

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.core.AppState
import com.nitrous.tessellate.core.FrameProfiler
import com.nitrous.tessellate.core.SceneMode
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.entity.Entity
import com.nitrous.tessellate.entity.EntityRenderer
import com.nitrous.tessellate.entity.ItemDropEntity
import com.nitrous.tessellate.item.Item
import com.nitrous.tessellate.item.ItemRegistry
import com.nitrous.tessellate.item.ItemType
import com.nitrous.tessellate.item.ToolMaterial
import com.nitrous.tessellate.item.ToolMaterialRegistry
import com.nitrous.tessellate.item.ToolTextures
import com.nitrous.tessellate.math.Matrix4
import com.nitrous.tessellate.math.Vec3
import com.nitrous.tessellate.player.Player
import com.nitrous.tessellate.registry.AndroidRegistryBootstrap
import com.nitrous.tessellate.registry.CborRegistryCache
import com.nitrous.tessellate.registry.ContentLoadException
import com.nitrous.tessellate.registry.GameRegistries
import com.nitrous.tessellate.registry.Identifier
import com.nitrous.tessellate.registry.RegistryBootstrap
import com.nitrous.tessellate.registry.RegistryCacheSnapshot
import com.nitrous.tessellate.registry.RegistryFrozenException
import com.nitrous.tessellate.scene.WorldScene
import com.nitrous.tessellate.settings.GameSettings
import com.nitrous.tessellate.settings.SettingsManager
import com.nitrous.tessellate.settings.VanillaSettingsRegistrar
import com.nitrous.tessellate.texture.HslColorUtil
import com.nitrous.tessellate.texture.TextureConstants
import com.nitrous.tessellate.texture.TexturePipeline
import com.nitrous.tessellate.ui.TexturedUiRenderer
import com.nitrous.tessellate.ui.UiBatchRenderer
import com.nitrous.tessellate.world.BlockPos
import com.nitrous.tessellate.world.BlockRegistry
import com.nitrous.tessellate.world.BlockType
import com.nitrous.tessellate.world.Direction
import com.nitrous.tessellate.world.RaycastHit
import com.nitrous.tessellate.world.World
import com.nitrous.tessellate.karmi.Moshi
import com.nitrous.tessellate.karmi.kotlin.reflect.KotlinJsonAdapterFactory
import java.io.File
import kotlin.math.abs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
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

// --- Merged from Tdd026aToolMaterialRegistryTest.kt (6 tests) ---
/**
 * Verification test suite for TDD-026A: Tool Material Data Model & Registries.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd026aToolMaterialRegistryTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val contentDir = File(context.filesDir, "content")
        if (contentDir.exists()) {
            contentDir.deleteRecursively()
        }
        AndroidRegistryBootstrap.initialize(context = context, forceReinitialize = true)
    }

    @After
    fun tearDown() {
        val contentDir = File(context.filesDir, "content")
        if (contentDir.exists()) {
            contentDir.deleteRecursively()
        }
        AndroidRegistryBootstrap.initialize(context = context, forceReinitialize = true)
    }

    @Test
    fun `material JSONs load and register in ToolMaterialRegistry and freeze on startup`() {
        assertEquals(7, ToolMaterialRegistry.size)
        assertTrue(ToolMaterialRegistry.isFrozen)
        assertTrue(GameRegistries.TOOL_MATERIALS.isFrozen)

        val wood = ToolMaterialRegistry.get("tessellate:wood")!!
        assertEquals(listOf(30, 45, -18), wood.hslShift)
        assertEquals(1.0f, wood.miningPower, 0.001f)
        assertEquals(2.0f, wood.miningSpeed, 0.001f)
        assertEquals(60, wood.durability)

        val stone = ToolMaterialRegistry.get("tessellate:stone")!!
        assertEquals(1.25f, stone.miningPower, 0.001f)
        assertEquals(2.72f, stone.miningSpeed, 0.001f)
        assertEquals(131, stone.durability)

        val copper = ToolMaterialRegistry.get("tessellate:copper")!!
        assertEquals(listOf(30, 80, -10), copper.hslShift)
        assertEquals(1.5f, copper.miningPower, 0.001f)
        assertEquals(3.5f, copper.miningSpeed, 0.001f)
        assertEquals(180, copper.durability)

        val iron = ToolMaterialRegistry.get("tessellate:iron")!!
        assertEquals(2.0f, iron.miningPower, 0.001f)
        assertEquals(4.28f, iron.miningSpeed, 0.001f)
        assertEquals(250, iron.durability)

        val gold = ToolMaterialRegistry.get("tessellate:gold")!!
        assertEquals(2.0f, gold.miningPower, 0.001f)
        assertEquals(5.06f, gold.miningSpeed, 0.001f)
        assertEquals(64, gold.durability)

        val diamond = ToolMaterialRegistry.get("tessellate:diamond")!!
        assertEquals(2.5f, diamond.miningPower, 0.001f)
        assertEquals(5.84f, diamond.miningSpeed, 0.001f)
        assertEquals(1561, diamond.durability)

        val tungsten = ToolMaterialRegistry.get("tessellate:tungsten")!!
        assertEquals(3.0f, tungsten.miningPower, 0.001f)
        assertEquals(6.62f, tungsten.miningSpeed, 0.001f)
        assertEquals(2048, tungsten.durability)

        assertThrows(RegistryFrozenException::class.java) {
            ToolMaterialRegistry.register(
                ToolMaterial(
                    identifier = Identifier.of("mod", "late_alloy"),
                    hslShift = listOf(10, 20, 30),
                    miningPower = 4.0f,
                    miningSpeed = 8.0f,
                    durability = 3000
                )
            )
        }
    }

    @Test
    fun `blocks expose required_power and new ore blocks load with matching block items`() {
        val stone = BlockRegistry.get("tessellate:stone")!!
        assertEquals(1.5f, stone.hardness, 0.001f)
        assertEquals(1.0f, stone.requiredPower, 0.001f)

        val dirt = BlockRegistry.get("tessellate:dirt")!!
        assertEquals(0.5f, dirt.hardness, 0.001f)
        assertEquals(0.0f, dirt.requiredPower, 0.001f)

        val oakLog = BlockRegistry.get("tessellate:oak_log")!!
        assertEquals(2.0f, oakLog.hardness, 0.001f)
        assertEquals(0.0f, oakLog.requiredPower, 0.001f)

        val cobblestone = BlockRegistry.get("tessellate:cobblestone")!!
        assertEquals(2.0f, cobblestone.hardness, 0.001f)
        assertEquals(1.0f, cobblestone.requiredPower, 0.001f)

        val expectedOres = listOf(
            Triple("tessellate:coal_ore", 2.5f, 1.0f),
            Triple("tessellate:copper_ore", 3.0f, 1.5f),
            Triple("tessellate:iron_ore", 3.5f, 2.0f),
            Triple("tessellate:sapphire_ore", 4.0f, 2.5f),
            Triple("tessellate:rubidium_ore", 4.5f, 3.0f)
        )
        for ((oreId, expectedHardness, expectedPower) in expectedOres) {
            val oreBlock = BlockRegistry.get(oreId)
            assertNotNull("Ore block $oreId should exist", oreBlock)
            assertEquals(expectedHardness, oreBlock!!.hardness, 0.001f)
            assertEquals(expectedPower, oreBlock.requiredPower, 0.001f)
            assertNotNull("BlockItem for $oreId should exist", ItemRegistry.getItemForBlock(oreBlock))
        }
    }

    @Test
    fun `tool item resolves its material tool_type and layered textures`() {
        val copperPickaxe = ItemRegistry.get("tessellate:copper_pickaxe")!!
        assertEquals(ItemType.TOOL, copperPickaxe.itemType)
        assertTrue(copperPickaxe.isTool)
        assertEquals(1, copperPickaxe.maxStackSize)
        assertEquals("pickaxe", copperPickaxe.toolType)
        assertEquals(ToolMaterialRegistry.COPPER, copperPickaxe.material)
        assertEquals(1.5f, copperPickaxe.material!!.miningPower, 0.001f)
        assertEquals(3.5f, copperPickaxe.material!!.miningSpeed, 0.001f)
        assertEquals(180, copperPickaxe.material!!.durability)
        assertEquals("tool_stick", copperPickaxe.textures?.base)
        assertEquals("tool_pickaxe_head", copperPickaxe.textures?.head)

        val ironPickaxe = ItemRegistry.get("tessellate:iron_pickaxe")!!
        assertEquals(ItemType.TOOL, ironPickaxe.itemType)
        assertEquals(ToolMaterialRegistry.IRON, ironPickaxe.material)
        assertEquals("pickaxe", ironPickaxe.toolType)
        assertEquals("tool_stick", ironPickaxe.textures?.base)
        assertEquals("tool_pickaxe_head", ironPickaxe.textures?.head)
    }

    @Test
    fun `tool item referencing missing or omitted material throws ContentLoadException`() {
        val unknownMaterialTool = """
            {
              "id": "brokenmod:mythril_pickaxe",
              "display_name": "Mythril Pickaxe",
              "item_type": "TOOL",
              "tool_type": "pickaxe",
              "material": "brokenmod:non_existent_material",
              "textures": {
                "base": "tool_stick",
                "head": "tool_pickaxe_head"
              }
            }
        """.trimIndent()

        assertThrows(ContentLoadException::class.java) {
            AndroidRegistryBootstrap.initialize(
                context = context,
                extraItemJsons = listOf(unknownMaterialTool),
                forceReinitialize = true
            )
        }

        val missingMaterialFieldTool = """
            {
              "id": "brokenmod:bare_pickaxe",
              "display_name": "Bare Pickaxe",
              "item_type": "TOOL",
              "tool_type": "pickaxe"
            }
        """.trimIndent()

        assertThrows(ContentLoadException::class.java) {
            AndroidRegistryBootstrap.initialize(
                context = context,
                extraItemJsons = listOf(missingMaterialFieldTool),
                forceReinitialize = true
            )
        }
    }

    @Test
    fun `changing a material JSON invalidates CBOR cache and forces rebuild`() {
        val contentDir = File(context.filesDir, "content")
        contentDir.deleteRecursively()
        val materialsDir = File(contentDir, "materials").apply { mkdirs() }
        val itemsDir = File(contentDir, "items").apply { mkdirs() }

        val matFile = File(materialsDir, "osmium.json")
        val toolFile = File(itemsDir, "osmium_pickaxe.json")

        matFile.writeText(
            """
            {
              "id": "testmod:osmium",
              "hsl_shift": [195, 70, 5],
              "mining_power": 2.2,
              "mining_speed": 4.5,
              "durability": 350
            }
            """.trimIndent()
        )
        toolFile.writeText(
            """
            {
              "id": "testmod:osmium_pickaxe",
              "display_name": "Osmium Pickaxe",
              "item_type": "TOOL",
              "tool_type": "pickaxe",
              "material": "testmod:osmium",
              "textures": {
                "base": "tool_stick",
                "head": "tool_pickaxe_head"
              }
            }
            """.trimIndent()
        )

        // Boot 1 builds CBOR cache from JSON; Boot 2 hits cache
        AndroidRegistryBootstrap.initialize(context = context, forceReinitialize = true)
        assertFalse(RegistryBootstrap.lastBootUsedCborCache)
        val firstHash = RegistryBootstrap.lastSourceHash

        AndroidRegistryBootstrap.initialize(context = context, forceReinitialize = true)
        assertTrue(RegistryBootstrap.lastBootUsedCborCache)
        assertEquals(350, ToolMaterialRegistry.get("testmod:osmium")!!.durability)

        // Modify material JSON -> invalidates SHA-256 hash
        matFile.writeText(
            """
            {
              "id": "testmod:osmium",
              "hsl_shift": [195, 70, 5],
              "mining_power": 2.8,
              "mining_speed": 6.1,
              "durability": 777
            }
            """.trimIndent()
        )

        AndroidRegistryBootstrap.initialize(context = context, forceReinitialize = false)
        assertFalse("Modifying material JSON must invalidate CBOR cache", RegistryBootstrap.lastBootUsedCborCache)
        assertTrue(RegistryBootstrap.lastJsonFilesParsedCount > 0)
        assertTrue(firstHash != RegistryBootstrap.lastSourceHash)

        val updated = ToolMaterialRegistry.get("testmod:osmium")!!
        assertEquals(2.8f, updated.miningPower, 0.001f)
        assertEquals(6.1f, updated.miningSpeed, 0.001f)
        assertEquals(777, updated.durability)
    }

    @Test
    fun `CBOR cache restoration recreates material tool and required_power data cleanly`() {
        val contentDir = File(context.filesDir, "content")
        contentDir.deleteRecursively()
        val cacheFile = File(contentDir, "data.cbor")

        // First boot parses JSON and writes version-2 data.cbor
        AndroidRegistryBootstrap.initialize(context = context, forceReinitialize = true)
        assertFalse(RegistryBootstrap.lastBootUsedCborCache)
        val snapshot = CborRegistryCache.readCache(cacheFile)
        assertNotNull(snapshot)
        assertEquals(3, RegistryCacheSnapshot.CURRENT_VERSION)
        assertEquals(RegistryCacheSnapshot.CURRENT_VERSION, snapshot!!.version)
        assertEquals(7, snapshot.materials.size)

        // Second boot restores solely from CBOR without parsing JSON
        AndroidRegistryBootstrap.initialize(context = context, forceReinitialize = true)
        assertTrue(RegistryBootstrap.lastBootUsedCborCache)
        assertEquals(0, RegistryBootstrap.lastJsonFilesParsedCount)

        // Verify restored ToolMaterialRegistry entries
        assertEquals(7, ToolMaterialRegistry.size)
        val copper = ToolMaterialRegistry.get("tessellate:copper")!!
        assertEquals(listOf(30, 80, -10), copper.hslShift)
        assertEquals(1.5f, copper.miningPower, 0.001f)
        assertEquals(3.5f, copper.miningSpeed, 0.001f)
        assertEquals(180, copper.durability)

        // Verify restored BlockType.requiredPower
        assertEquals(1.0f, BlockRegistry.STONE.requiredPower, 0.001f)
        assertEquals(2.5f, BlockRegistry.SAPPHIRE_ORE.requiredPower, 0.001f)
        assertEquals(3.0f, BlockRegistry.RUBIDIUM_ORE.requiredPower, 0.001f)

        // Verify restored Tool Item fields & resolved ToolMaterial
        val copperPickaxe = ItemRegistry.get("tessellate:copper_pickaxe")!!
        assertEquals(ItemType.TOOL, copperPickaxe.itemType)
        assertEquals("pickaxe", copperPickaxe.toolType)
        assertEquals(copper, copperPickaxe.material)
        assertEquals("tool_stick", copperPickaxe.textures?.base)
        assertEquals("tool_pickaxe_head", copperPickaxe.textures?.head)
    }
}

// --- Merged from Tdd026bMiningMathAndTierGateTest.kt (7 tests) ---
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

// --- Merged from Tdd026cComponentRenderingAndHslTintTest.kt (4 tests) ---
/**
 * Verification test suite for TDD-026C: Component Rendering & HSL Tint.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd026cComponentRenderingAndHslTintTest {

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
    fun `copper pickaxe in inventory shows untinted wooden stick and orange head without debug texture`() {
        val uiRenderer = TexturedUiRenderer(context, com.nitrous.tessellate.core.TessellateEngine(context))
        val copperId = "tessellate:copper_pickaxe"

        val resolvedPrimary = uiRenderer.resolveItemTextureId(copperId)
        assertNotEquals(
            "Tool item must not fall back to proto_debugbug",
            TextureConstants.PROTO_DEBUG_BUG,
            resolvedPrimary
        )
        assertEquals(TextureConstants.TOOL_STICK, resolvedPrimary)

        val layers = uiRenderer.resolveItemIconLayers(copperId)
        assertEquals("Tool icon must resolve to 2 layers (base + head)", 2, layers.size)

        val baseLayer = layers[0]
        assertEquals(TextureConstants.TOOL_STICK, baseLayer.textureId)
        assertEquals(0f, baseLayer.hslShiftH, 0.001f)
        assertEquals(0f, baseLayer.hslShiftS, 0.001f)
        assertEquals(0f, baseLayer.hslShiftL, 0.001f)

        val headLayer = layers[1]
        assertEquals(TextureConstants.TOOL_PICKAXE_HEAD, headLayer.textureId)
        assertEquals(30f, headLayer.hslShiftH, 0.001f)
        assertEquals(80f, headLayer.hslShiftS, 0.001f)
        assertEquals(-10f, headLayer.hslShiftL, 0.001f)

        // Load actual bundled tool_stick.png and tool_pickaxe_head.png assets and verify Copper HSL tinting
        assertTrue(TextureConstants.ALL_ASSET_IDS.contains(TextureConstants.TOOL_STICK))
        assertTrue(TextureConstants.ALL_ASSET_IDS.contains(TextureConstants.TOOL_PICKAXE_HEAD))

        val pipeline = TexturePipeline(context)
        assertTrue(
            "Bundled tool_stick.png must load cleanly from assets",
            pipeline.loadTexture(TextureConstants.TOOL_STICK, TextureConstants.getAssetPath(TextureConstants.TOOL_STICK))
        )
        assertTrue(
            "Bundled tool_pickaxe_head.png must load cleanly from assets",
            pipeline.loadTexture(TextureConstants.TOOL_PICKAXE_HEAD, TextureConstants.getAssetPath(TextureConstants.TOOL_PICKAXE_HEAD))
        )

        val decodeOpts = BitmapFactory.Options().apply { inScaled = false }
        val stickBmp = context.assets.open(TextureConstants.getAssetPath(TextureConstants.TOOL_STICK)).use {
            BitmapFactory.decodeStream(it, null, decodeOpts)
        }!!
        val headBmp = context.assets.open(TextureConstants.getAssetPath(TextureConstants.TOOL_PICKAXE_HEAD)).use {
            BitmapFactory.decodeStream(it, null, decodeOpts)
        }!!

        var stickOpaqueCount = 0
        for (y in 0 until stickBmp.height) {
            for (x in 0 until stickBmp.width) {
                val px = stickBmp.getPixel(x, y)
                if (Color.alpha(px) > 0) {
                    stickOpaqueCount++
                    val r = Color.red(px)
                    val g = Color.green(px)
                    val b = Color.blue(px)
                    assertTrue("Wooden stick pixels must be warm brown (R > G > B)", r > g && g > b)
                    val untinted = HslColorUtil.applyHslShiftColor(px, 0f, 0f, 0f)
                    assertEquals("Untinted stick color must remain exact", px, untinted)
                }
            }
        }
        assertTrue("Stick texture must contain wooden pixels", stickOpaqueCount > 10)

        var headOpaqueCount = 0
        for (y in 0 until headBmp.height) {
            for (x in 0 until headBmp.width) {
                val px = headBmp.getPixel(x, y)
                if (Color.alpha(px) > 0) {
                    headOpaqueCount++
                    val tinted = HslColorUtil.applyHslShiftColor(
                        px,
                        headLayer.hslShiftH,
                        headLayer.hslShiftS,
                        headLayer.hslShiftL
                    )
                    val r = Color.red(tinted)
                    val g = Color.green(tinted)
                    val b = Color.blue(tinted)
                    assertTrue(
                        "Copper HSL shift [30, 80, -10] must produce orange (R > G > B), got ($r,$g,$b)",
                        r > g && g > b
                    )
                }
            }
        }
        assertTrue("Pickaxe head texture must contain metallic pixels", headOpaqueCount > 10)

        stickBmp.recycle()
        headBmp.recycle()
    }

    @Test
    fun `diamond pickaxe in inventory shows untinted stick and cyan head`() {
        val diamondPickaxeJson = """
            {
              "id": "tessellate:diamond_pickaxe",
              "display_name": "Diamond Pickaxe",
              "item_type": "TOOL",
              "tool_type": "pickaxe",
              "material": "tessellate:diamond",
              "textures": {
                "base": "tool_stick",
                "head": "tool_pickaxe_head"
              }
            }
        """.trimIndent()
        AndroidRegistryBootstrap.initialize(
            context = context,
            extraItemJsons = listOf(diamondPickaxeJson),
            forceReinitialize = true
        )

        val uiRenderer = TexturedUiRenderer(context, com.nitrous.tessellate.core.TessellateEngine(context))
        val layers = uiRenderer.resolveItemIconLayers("tessellate:diamond_pickaxe")
        assertEquals(2, layers.size)
        assertEquals(TextureConstants.TOOL_STICK, layers[0].textureId)
        assertEquals(0f, layers[0].hslShiftH, 0.001f)
        assertEquals(TextureConstants.TOOL_PICKAXE_HEAD, layers[1].textureId)
        assertEquals(180f, layers[1].hslShiftH, 0.001f)
        assertEquals(85f, layers[1].hslShiftS, 0.001f)
        assertEquals(10f, layers[1].hslShiftL, 0.001f)

        val decodeOpts = BitmapFactory.Options().apply { inScaled = false }
        val headBmp = context.assets.open(TextureConstants.getAssetPath(TextureConstants.TOOL_PICKAXE_HEAD)).use {
            BitmapFactory.decodeStream(it, null, decodeOpts)
        }!!
        var checked = 0
        for (y in 0 until headBmp.height) {
            for (x in 0 until headBmp.width) {
                val px = headBmp.getPixel(x, y)
                if (Color.alpha(px) > 0) {
                    checked++
                    val tinted = HslColorUtil.applyHslShiftColor(
                        px,
                        layers[1].hslShiftH,
                        layers[1].hslShiftS,
                        layers[1].hslShiftL
                    )
                    val r = Color.red(tinted)
                    val g = Color.green(tinted)
                    val b = Color.blue(tinted)
                    assertTrue(
                        "Diamond HSL shift [180, 85, 10] must produce cyan (G > R and B > R), got ($r,$g,$b)",
                        g > r && b > r && abs(g - b) <= 2
                    )
                }
            }
        }
        assertTrue(checked > 10)
        headBmp.recycle()
    }

    @Test
    fun `batch renderer flushes between base stick and tinted head so tint never leaks`() {
        val uiRenderer = TexturedUiRenderer(context, com.nitrous.tessellate.core.TessellateEngine(context))
        val batcher = UiBatchRenderer()
        val ortho = Matrix4.create()
        Matrix4.ortho(ortho, 0f, 1280f, 720f, 0f, -1f, 1f)

        val handleMap = mapOf(
            TextureConstants.TOOL_STICK to 101,
            TextureConstants.TOOL_PICKAXE_HEAD to 102,
            TextureConstants.BLOCK_STONE to 103
        )

        batcher.begin(ortho)
        // Draw Copper Pickaxe followed immediately by a Stone block icon
        uiRenderer.emitItemIconToBatcher(
            batcher = batcher,
            resolveHandle = { id -> handleMap[id] ?: 999 },
            itemId = "tessellate:copper_pickaxe",
            x = 100f, y = 100f, width = 32f, height = 32f
        )
        uiRenderer.emitItemIconToBatcher(
            batcher = batcher,
            resolveHandle = { id -> handleMap[id] ?: 999 },
            itemId = "tessellate:stone",
            x = 140f, y = 100f, width = 32f, height = 32f
        )
        batcher.endFrame()

        val batches = batcher.lastFrameBatches
        assertEquals(
            "Stick (untinted), Head (HSL tinted), and following Stone (untinted) must flush into 3 separate batches",
            3,
            batches.size
        )

        // Batch 0: Wooden stick (untinted)
        assertEquals(101, batches[0].textureHandle)
        assertEquals(1, batches[0].quadCount)
        assertEquals(0f, batches[0].hslShiftX, 0.001f)
        assertEquals(0f, batches[0].hslShiftY, 0.001f)
        assertEquals(0f, batches[0].hslShiftZ, 0.001f)

        // Batch 1: Pickaxe head (Copper HSL shift)
        assertEquals(102, batches[1].textureHandle)
        assertEquals(1, batches[1].quadCount)
        assertEquals(30f, batches[1].hslShiftX, 0.001f)
        assertEquals(80f, batches[1].hslShiftY, 0.001f)
        assertEquals(-10f, batches[1].hslShiftZ, 0.001f)

        // Batch 2: Stone block (untinted — tint did not leak)
        assertEquals(103, batches[2].textureHandle)
        assertEquals(1, batches[2].quadCount)
        assertEquals(0f, batches[2].hslShiftX, 0.001f)
        assertEquals(0f, batches[2].hslShiftY, 0.001f)
        assertEquals(0f, batches[2].hslShiftZ, 0.001f)

        // Also verify same-handle HSL change forces a flush cleanly
        batcher.begin(ortho)
        batcher.pushTexturedQuad(200, 0f, 0f, 16f, 16f, 0f, 0f, 1f, 1f, 1f, 1f, 1f, 1f, hslShiftX = 0f, hslShiftY = 0f, hslShiftZ = 0f)
        batcher.pushTexturedQuad(200, 0f, 0f, 16f, 16f, 0f, 0f, 1f, 1f, 1f, 1f, 1f, 1f, hslShiftX = 30f, hslShiftY = 80f, hslShiftZ = -10f)
        batcher.pushTexturedQuad(200, 16f, 0f, 16f, 16f, 0f, 0f, 1f, 1f, 1f, 1f, 1f, 1f, hslShiftX = 0f, hslShiftY = 0f, hslShiftZ = 0f)
        batcher.endFrame()

        assertEquals("Even with identical texture handle, uHslShift transition must flush between quads", 3, batcher.lastFrameFlushCount)
    }

    @Test
    fun `first person hand resolves tool, block, and empty hand specs and shader exposes uHslShift`() {
        val copperPickaxe = ItemRegistry.get("tessellate:copper_pickaxe")!!
        val toolSpec = EntityRenderer.resolveFirstPersonHandSpec(copperPickaxe)
        assertEquals(EntityRenderer.FirstPersonHandMode.TOOL, toolSpec.mode)
        assertEquals(TextureConstants.TOOL_STICK, toolSpec.baseTextureId)
        assertEquals(TextureConstants.TOOL_PICKAXE_HEAD, toolSpec.headTextureId)
        assertEquals(30f, toolSpec.hslShiftH, 0.001f)
        assertEquals(80f, toolSpec.hslShiftS, 0.001f)
        assertEquals(-10f, toolSpec.hslShiftL, 0.001f)

        val stoneSpec = EntityRenderer.resolveFirstPersonHandSpec(ItemRegistry.STONE)
        assertEquals(EntityRenderer.FirstPersonHandMode.BLOCK, stoneSpec.mode)
        assertEquals(TextureConstants.BLOCK_STONE, stoneSpec.baseTextureId)
        assertNull(stoneSpec.headTextureId)
        assertEquals(0f, stoneSpec.hslShiftH, 0.001f)

        val emptySpec = EntityRenderer.resolveFirstPersonHandSpec(null)
        assertEquals(EntityRenderer.FirstPersonHandMode.EMPTY_HAND, emptySpec.mode)
        assertEquals(TextureConstants.PROTO_DIRT, emptySpec.baseTextureId)
        assertEquals(0.92f, emptySpec.tintR, 0.001f)
        assertEquals(0.72f, emptySpec.tintG, 0.001f)
        assertEquals(0.58f, emptySpec.tintB, 0.001f)

        val airSpec = EntityRenderer.resolveFirstPersonHandSpec(ItemRegistry.AIR)
        assertEquals(EntityRenderer.FirstPersonHandMode.EMPTY_HAND, airSpec.mode)

        val uiFrag = UiBatchRenderer.createFragmentShaderSource()
        assertTrue(uiFrag.contains("uniform vec3 uHslShift;"))
        assertTrue(uiFrag.contains("tessApplyHslShift"))

        val entityFrag = EntityRenderer.createEntityFragmentShaderSource()
        assertTrue(entityFrag.contains("uniform vec3 uHslShift;"))
        assertTrue(entityFrag.contains("tessApplyHslShift"))
    }
}

// --- Merged from Tdd026dR8AndZeroAllocationTest.kt (8 tests) ---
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
            File("game/app/proguard-rules.pro"),
            File("app/proguard-rules.pro")
        )
        val proguardFile = proguardCandidates.firstOrNull { it.exists() }
        assertNotNull("game/app/proguard-rules.pro must exist", proguardFile)

        val rulesText = proguardFile!!.readText()
        assertTrue(rulesText.contains("-keep class com.nitrous.tessellate.** { *; }"))
        assertTrue(rulesText.contains("-keep class com.nitrous.tessellate.karmi.** { *; }"))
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
            assertEquals("XYZ: 12.0 / 64.0 / -8.0", ui.cachedCoordText)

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
                assertEquals("XYZ: 12.0 / 64.0 / -8.0", ui.cachedCoordText)
            }

            // Tick 10 (even at only 160ms elapsed) triggers refresh #2
            assertTrue(ui.refreshThrottledHudTelemetry(force = false, nowMs = t0 + 160L, sceneMode = SceneMode.WORLD))
            assertEquals(2, ui.hudTelemetryUpdateCount)
            assertEquals("XYZ: 99.5 / 64.0 / -8.0", ui.cachedCoordText)

            // Elapsed >= 500ms triggers refresh #3 even before 10 ticks
            player.posX = 144.2
            assertFalse(ui.refreshThrottledHudTelemetry(force = false, nowMs = t0 + 176L, sceneMode = SceneMode.WORLD))
            assertTrue(ui.refreshThrottledHudTelemetry(force = false, nowMs = t0 + 660L, sceneMode = SceneMode.WORLD))
            assertEquals(3, ui.hudTelemetryUpdateCount)
            assertEquals("XYZ: 144.2 / 64.0 / -8.0", ui.cachedCoordText)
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

            assertTrue(engine.settingsRegistry.setValue("tessellate:misc_show_debug_tab", true).isValid)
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
