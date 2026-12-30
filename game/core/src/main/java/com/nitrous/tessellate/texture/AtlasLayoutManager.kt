package com.nitrous.tessellate.texture

/**
 * Three-atlas 1024×1024 architecture + separate animated texture tracking (TDD-035.5b §7).
 *
 * Replaces a single monolithic 4096×4096 atlas (64 MB RGBA8) with three static 1024×1024
 * atlases (12 MB RGBA8 total ≈ 5.33× less VRAM) plus separate dynamic animated textures.
 */
enum class AtlasDomain(val sizePx: Int, val displayName: String) {
    BLOCKS_ITEMS_STATIC(AtlasLayoutManager.ATLAS_DIMENSION_PX, "Blocks & Items (Static)"),
    UI_HUD(AtlasLayoutManager.ATLAS_DIMENSION_PX, "UI (HUD)"),
    GUI_MENUS(AtlasLayoutManager.ATLAS_DIMENSION_PX, "GUI (Inventory & Menus)")
}

data class AtlasMemoryComparison(
    val threeAtlasBytes: Long,
    val single4096AtlasBytes: Long
) {
    val reductionFactor: Double
        get() = if (threeAtlasBytes > 0L) single4096AtlasBytes.toDouble() / threeAtlasBytes.toDouble() else 0.0
}

/**
 * Reusable static-slot batch cache distinguishing unchanged static item slots (cached)
 * from animated/selected slots (always dynamic).
 */
class StaticSlotBatchCache {
    private var lastSignature: Long = Long.MIN_VALUE
    private var hasBuiltOnce: Boolean = false

    var cacheHits: Long = 0L
        private set
    var rebuilds: Long = 0L
        private set

    fun shouldRebuild(signature: Long): Boolean {
        if (hasBuiltOnce && signature == lastSignature) {
            cacheHits++
            return false
        }
        hasBuiltOnce = true
        lastSignature = signature
        rebuilds++
        return true
    }

    fun invalidate() {
        hasBuiltOnce = false
        lastSignature = Long.MIN_VALUE
    }
}

/**
 * Shared item-texture handle cache reused between the hotbar and inventory screen
 * so opening the inventory rebuilds its view hierarchy without re-resolving or
 * duplicating item textures (TDD-035.5b §6 & §7).
 */
class SharedItemTextureCache {
    private val handleCache = HashMap<String, Int>(64)

    var lookupHits: Long = 0L
        private set
    var lookupMisses: Long = 0L
        private set

    val cachedCount: Int get() = handleCache.size

    fun getOrResolve(itemId: String, resolver: (String) -> Int): Int {
        val existing = handleCache[itemId]
        if (existing != null) {
            lookupHits++
            return existing
        }
        lookupMisses++
        val resolved = resolver(itemId)
        if (resolved != 0) {
            handleCache[itemId] = resolved
        }
        return resolved
    }

    fun clear() {
        handleCache.clear()
        lookupHits = 0L
        lookupMisses = 0L
    }
}

object AtlasLayoutManager {
    const val ATLAS_DIMENSION_PX: Int = 1024
    const val MONOLITHIC_4096_PX: Int = 4096
    const val BYTES_PER_PIXEL_RGBA8: Long = 4L

    fun memoryComparison(): AtlasMemoryComparison {
        val one1024 = ATLAS_DIMENSION_PX.toLong() * ATLAS_DIMENSION_PX.toLong() * BYTES_PER_PIXEL_RGBA8
        val three = one1024 * AtlasDomain.entries.size.toLong()
        val mono4096 = MONOLITHIC_4096_PX.toLong() * MONOLITHIC_4096_PX.toLong() * BYTES_PER_PIXEL_RGBA8
        return AtlasMemoryComparison(
            threeAtlasBytes = three,
            single4096AtlasBytes = mono4096
        )
    }

    /**
     * Classifies a texture ID into one of the three static atlases, or `null` if animated
     * (animated textures are kept separate from static atlases).
     */
    fun classifyDomain(textureId: String, isAnimated: Boolean): AtlasDomain? {
        if (isAnimated) return null
        val lower = textureId.lowercase()
        return when {
            lower.contains("inventory") || lower.contains("gui_menu") || lower.contains("crafting") ->
                AtlasDomain.GUI_MENUS
            lower.startsWith("ui_") || lower.startsWith("proto_contr") || lower == "proto_base_contr" || lower.contains("font") ->
                AtlasDomain.UI_HUD
            else -> AtlasDomain.BLOCKS_ITEMS_STATIC
        }
    }
}
