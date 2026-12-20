package com.nitrous.tessellate.optimization

/**
 * Positioned glyph entry produced by text layout and reused identically across frames.
 * Kerning is out of scope for the current monospace default font (no kerning data).
 */
data class PositionedGlyph(
    val codePoint: Int,
    val x: Float,
    val y: Float,
    val advance: Float
)

data class CachedTextLayout(
    val text: String,
    val totalWidth: Float,
    val glyphs: List<PositionedGlyph>,
    val staticGeometryCached: Boolean = true
)

/**
 * Bounded LRU per-string text layout & static geometry cache (TDD-034b Section 1.4).
 *
 * - Default cap: **512 entries** (evicts least-recently-used).
 * - Invalidates cleanly on font change, scale change, or atlas change.
 * - Dynamic text is **not** cached by default, and becomes cacheable only after remaining
 *   unchanged for [dynamicStabilityMs] (default **5 000 ms**).
 * - Gated OFF by default until benchmark confirmation passes.
 */
class TextLayoutCache(
    val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    val dynamicStabilityMs: Long = DEFAULT_DYNAMIC_STABILITY_MS,
    var enabled: Boolean = false,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private data class CacheKey(
        val text: String,
        val fontVersion: Int,
        val scaleKey: Int,
        val atlasVersion: Int
    )

    private class DynamicTrackerEntry(
        var lastText: String,
        var stableSinceMs: Long
    )

    private var fontVersion: Int = 0
    private var scaleVersion: Int = 0
    private var atlasVersion: Int = 0

    var hits: Long = 0L
        private set
    var misses: Long = 0L
        private set
    var evictions: Long = 0L
        private set
    var dynamicDeferredCount: Long = 0L
        private set
    var dynamicPromotedCount: Long = 0L
        private set

    private val lru = object : LinkedHashMap<CacheKey, CachedTextLayout>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, CachedTextLayout>?): Boolean {
            val shouldEvict = size > maxEntries.coerceAtLeast(1)
            if (shouldEvict) {
                evictions++
            }
            return shouldEvict
        }
    }

    private val dynamicTrackers = HashMap<String, DynamicTrackerEntry>()

    val size: Int get() = lru.size

    fun invalidateOnFontChange() {
        fontVersion++
        lru.clear()
        dynamicTrackers.clear()
    }

    fun invalidateOnScaleChange() {
        scaleVersion++
        lru.clear()
        dynamicTrackers.clear()
    }

    fun invalidateOnAtlasChange() {
        atlasVersion++
        lru.clear()
        dynamicTrackers.clear()
    }

    fun clear() {
        lru.clear()
        dynamicTrackers.clear()
        hits = 0L
        misses = 0L
        evictions = 0L
        dynamicDeferredCount = 0L
        dynamicPromotedCount = 0L
    }

    /**
     * Resolves a layout for [text].
     *
     * @param isDynamic When `true`, skips caching until the same [dynamicSlotId] holds the exact
     *   same [text] for at least [dynamicStabilityMs] (5 seconds).
     */
    fun getOrLayout(
        text: String,
        isDynamic: Boolean = false,
        dynamicSlotId: String = text,
        scaleKey: Int = scaleVersion,
        layoutBuilder: (String) -> CachedTextLayout
    ): CachedTextLayout {
        if (!enabled) {
            misses++
            return layoutBuilder(text)
        }

        val now = clockMs()
        if (isDynamic) {
            val tracker = dynamicTrackers[dynamicSlotId]
            if (tracker == null || tracker.lastText != text) {
                dynamicTrackers[dynamicSlotId] = DynamicTrackerEntry(lastText = text, stableSinceMs = now)
                dynamicDeferredCount++
                misses++
                return layoutBuilder(text)
            }
            if ((now - tracker.stableSinceMs) < dynamicStabilityMs) {
                dynamicDeferredCount++
                misses++
                return layoutBuilder(text)
            }
            // Stable for >= 5 seconds -> eligible to cache!
            val key = CacheKey(text, fontVersion, scaleKey, atlasVersion)
            val cached = lru[key]
            if (cached != null) {
                hits++
                return cached
            }
            dynamicPromotedCount++
            misses++
            val built = layoutBuilder(text)
            lru[key] = built
            return built
        }

        val key = CacheKey(text, fontVersion, scaleKey, atlasVersion)
        val cached = lru[key]
        if (cached != null) {
            hits++
            return cached
        }
        misses++
        val built = layoutBuilder(text)
        lru[key] = built
        return built
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 512
        const val DEFAULT_DYNAMIC_STABILITY_MS = 5_000L
    }
}
