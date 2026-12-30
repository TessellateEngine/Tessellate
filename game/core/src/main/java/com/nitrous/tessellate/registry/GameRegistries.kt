package com.nitrous.tessellate.registry

import com.nitrous.tessellate.item.Item
import com.nitrous.tessellate.item.ItemRegistry
import com.nitrous.tessellate.item.ToolMaterial
import com.nitrous.tessellate.item.ToolMaterialRegistry
import com.nitrous.tessellate.world.BlockRegistry
import com.nitrous.tessellate.world.BlockType

/**
 * Type alias for backward compatibility.
 */
typealias ItemDefinition = Item

/**
 * Central registry repository for Tessellate runtime.
 *
 * Guarantees that built-in namespaces:
 * - "Debug" (Debug-related content)
 * - "Tessellate" (Vanilla game content)
 * - "prototesselate" (Migrated prototype content)
 * - "Developer" (Developer-specific content)
 * are always registered and available in all builds, including release builds.
 */
object GameRegistries {
    /** Global Block Registry delegating to [BlockRegistry] */
    val BLOCKS: ContentRegistry<BlockType>
        get() {
            RegistryBootstrap.ensureInitialized()
            return BlockRegistry.internalRegistry
        }

    /** Global Item Registry delegating to [ItemRegistry] */
    val ITEMS: ContentRegistry<Item>
        get() = ItemRegistry.internalRegistry

    /** Global Recipe Registry delegating to [RecipeRegistry] */
    val RECIPES: ContentRegistry<com.nitrous.tessellate.item.CraftingRecipe>
        get() = com.nitrous.tessellate.item.RecipeRegistry.internalRegistry

    /** Global Tool Material Registry delegating to [ToolMaterialRegistry] */
    val TOOL_MATERIALS: ContentRegistry<ToolMaterial>
        get() = ToolMaterialRegistry.internalRegistry

    /** Global Attribute Registry delegating to [AttributeRegistry] */
    val ATTRIBUTES: ContentRegistry<com.nitrous.tessellate.player.attribute.Attribute>
        get() = com.nitrous.tessellate.player.attribute.AttributeRegistry.internalRegistry

    /**
     * Freezes all core game registries.
     */
    fun freezeAll() {
        com.nitrous.tessellate.player.attribute.AttributeRegistry.freeze()
        ToolMaterialRegistry.freeze()
        BlockRegistry.freeze()
        ItemRegistry.internalRegistry.freeze()
        com.nitrous.tessellate.item.RecipeRegistry.freeze()
        com.nitrous.tessellate.worldgen.WorldGenRegistry.freeze()
        RegistryBootstrap.freezeCommandDelegate()
    }

    /**
     * Resolves an identifier across known content registries.
     */
    fun findBlock(identifierOrString: String): BlockType? {
        val id = Identifier.parseOrNull(identifierOrString) ?: return null
        return BLOCKS.get(id)
    }

    /**
     * Resolves an item across known content registries.
     */
    fun findItem(identifierOrString: String): Item? {
        val id = Identifier.parseOrNull(identifierOrString) ?: return null
        return ITEMS.get(id)
    }

    /**
     * Resolves a tool material across known content registries.
     */
    fun findMaterial(identifierOrString: String): ToolMaterial? {
        val id = Identifier.parseOrNull(identifierOrString) ?: return null
        return TOOL_MATERIALS.get(id)
    }

    /**
     * Resolves an attribute across known content registries.
     */
    fun findAttribute(identifierOrString: String): com.nitrous.tessellate.player.attribute.Attribute? {
        val id = Identifier.parseOrNull(identifierOrString) ?: return null
        return ATTRIBUTES.get(id)
    }
}
