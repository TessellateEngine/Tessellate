package com.nitrous.tessellate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nitrous.tessellate.item.ItemRegistry
import com.nitrous.tessellate.item.ItemType
import com.nitrous.tessellate.item.ToolMaterial
import com.nitrous.tessellate.item.ToolMaterialRegistry
import com.nitrous.tessellate.registry.AndroidRegistryBootstrap
import com.nitrous.tessellate.registry.CborRegistryCache
import com.nitrous.tessellate.registry.ContentLoadException
import com.nitrous.tessellate.registry.GameRegistries
import com.nitrous.tessellate.registry.Identifier
import com.nitrous.tessellate.registry.RegistryBootstrap
import com.nitrous.tessellate.registry.RegistryCacheSnapshot
import com.nitrous.tessellate.registry.RegistryFrozenException
import com.nitrous.tessellate.world.BlockRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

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
