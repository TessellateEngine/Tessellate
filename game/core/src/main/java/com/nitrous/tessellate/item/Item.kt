package com.nitrous.tessellate.item

import com.nitrous.tessellate.registry.Identifier
import com.nitrous.tessellate.world.BlockType

/**
 * High-level categorization of item behaviors and types.
 */
enum class ItemType {
    BLOCK,      // Placeable voxel block
    TOOL,       // Harvesting or utility tool
    MATERIAL,   // Crafting or raw resource material
    DEBUG,      // Debug-specific utility
    STANDARD    // General gameplay item
}

/**
 * Texture keys for composite/layered tool rendering.
 */
data class ToolTextures(
    val base: String = "",
    val head: String = ""
)

/**
 * Registrable item definition mapping a namespaced identifier to display metadata, stack limits,
 * an optional placeable voxel block, and optional tool metadata.
 *
 * Encapsulates:
 * - Namespaced identifier ("namespace:path")
 * - User-facing display name
 * - Maximum stack size (default 64)
 * - Optional associated voxel block for placeable items
 * - Item behavior category
 * - Optional tool type, resolved [ToolMaterial], and layered [ToolTextures]
 */
open class Item(
    val identifier: Identifier,
    val displayName: String,
    val maxStackSize: Int = 64,
    val associatedBlock: BlockType? = null,
    val itemType: ItemType = if (associatedBlock != null) ItemType.BLOCK else ItemType.STANDARD,
    val toolType: String? = null,
    val material: ToolMaterial? = null,
    val textures: ToolTextures? = null
) {
    /** True if this item can be placed in the world as a voxel block */
    val isPlaceable: Boolean
        get() = associatedBlock != null && associatedBlock != BlockType.AIR

    /** True if this item represents a voxel block */
    val isBlock: Boolean
        get() = associatedBlock != null

    /** True if this item is a harvesting tool */
    val isTool: Boolean
        get() = itemType == ItemType.TOOL

    override fun toString(): String = identifier.toCanonicalString()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Item) return false
        return identifier == other.identifier
    }

    override fun hashCode(): Int = identifier.hashCode()
}

/**
 * Specialized Item representing a placeable voxel block.
 */
class BlockItem(
    identifier: Identifier,
    displayName: String,
    val block: BlockType,
    maxStackSize: Int = 64
) : Item(
    identifier = identifier,
    displayName = displayName,
    maxStackSize = maxStackSize,
    associatedBlock = block,
    itemType = ItemType.BLOCK
)
