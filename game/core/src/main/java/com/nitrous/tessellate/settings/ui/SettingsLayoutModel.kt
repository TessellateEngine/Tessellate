package com.nitrous.tessellate.settings.ui

import kotlin.math.roundToInt

/**
 * RSO-style integer screen geometry (`Dim2i`-equivalent, TDD-034.5 §0.1).
 */
data class Dim2i(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int
) {
    val right: Int get() = x + width
    val bottom: Int get() = y + height
    val centerX: Int get() = x + width / 2
    val centerY: Int get() = y + height / 2
    val isEmpty: Boolean get() = width <= 0 || height <= 0

    fun contains(px: Int, py: Int): Boolean =
        !isEmpty && px >= x && px < right && py >= y && py < bottom

    fun containsFloat(px: Float, py: Float): Boolean =
        !isEmpty && px >= x && px < right && py >= y && py < bottom
}

/**
 * Configurable metrics separating visual row height from touch target bounds (TDD-034.5.1 §1 & §2).
 *
 * Defaults satisfy:
 * - `OPTION_ROW_HEIGHT`: compact RSO-like visual row (36px)
 * - `CONTROL_INTERACTION_BOUNDS`: >= 48dp on Android (`>= 44px` on desktop)
 * - `OPTION_ROW_SPACING`: accommodates overflow with zero neighbor target overlap
 */
data class SettingsLayoutMetrics(
    val tabRailPercent: Int = 26,
    val tabRailMinWidth: Int = 180,
    val pageFrameMinWidth: Int = 340,
    val frameMinWidth: Int = 520,
    val frameMaxWidth: Int = 1120,
    val frameMinHeight: Int = 340,
    val frameMaxHeight: Int = 720,
    val tabHeaderHeight: Int = 28,
    val tabHeight: Int = 48,
    val tabHeaderPadding: Int = 8,
    val optionGroupLabelHeight: Int = 22,
    val optionGroupLabelTopOffset: Int = 6,
    val optionGroupPadding: Int = 6,
    val optionRowHeight: Int = 40,
    val controlInteractionBounds: Int = 48,
    val optionRowSpacing: Int = 10,
    val overlayMinTouchSize: Int = 48,
    val searchBarHeight: Int = 48,
    val scrollbarWidth: Int = 8,
    val minScrollbarThumbHeight: Int = 18,
    val framePadding: Int = 14,
    val checkboxVisualSize: Int = 18,
    val labelFontScale: Float = 1.25f,
    val isMobileTouch: Boolean = true
) {
    /** Effective vertical stride guaranteeing adjacent interaction bounds never overlap. */
    val effectiveRowStride: Int
        get() = maxOf(optionRowHeight + optionRowSpacing, controlInteractionBounds)

    /** Effective minimum interactive target size for the active platform. */
    val enforcedMinTouchTarget: Int
        get() = if (isMobileTouch) maxOf(controlInteractionBounds, 48) else maxOf(controlInteractionBounds, 44)

    /** Effective minimum interactive target size for small reset/undo overlays. */
    val enforcedOverlayTouchTarget: Int
        get() = if (isMobileTouch) maxOf(overlayMinTouchSize, 48) else maxOf(overlayMinTouchSize, 44)
}

/**
 * Independent scroll state for either the tab rail or the option page (TDD-034.5.1 §3.1).
 */
class SectionScrollState {
    var offset: Int = 0
        private set
    var contentHeight: Int = 0
        private set
    var viewportHeight: Int = 0
        private set

    val maxOffset: Int
        get() = (contentHeight - viewportHeight).coerceAtLeast(0)

    val isScrollbarVisible: Boolean
        get() = contentHeight > viewportHeight && viewportHeight > 0

    fun updateBounds(contentHeight: Int, viewportHeight: Int) {
        this.contentHeight = contentHeight.coerceAtLeast(0)
        this.viewportHeight = viewportHeight.coerceAtLeast(0)
        clamp()
    }

    fun setOffset(newOffset: Int): Int {
        offset = newOffset
        return clamp()
    }

    fun scrollBy(delta: Int): Int = setOffset(offset + delta)

    fun clamp(): Int {
        offset = if (contentHeight <= viewportHeight) 0 else offset.coerceIn(0, maxOffset)
        return offset
    }

    /** Scrollbar thumb height = viewportHeight * (viewportHeight / contentHeight), min enforced. */
    fun thumbHeight(minThumbHeight: Int = 16): Int {
        if (!isScrollbarVisible) return 0
        val raw = (viewportHeight.toFloat() * (viewportHeight.toFloat() / contentHeight.toFloat())).roundToInt()
        return raw.coerceIn(minThumbHeight.coerceAtMost(viewportHeight), viewportHeight)
    }

    /** Scrollbar thumb top offset = (offset / contentHeight) * trackHeight, clamped inside track. */
    fun thumbPosition(trackHeight: Int = viewportHeight, minThumbHeight: Int = 16): Int {
        if (!isScrollbarVisible || contentHeight <= 0 || trackHeight <= 0) return 0
        val thumbH = thumbHeight(minThumbHeight)
        val rawPos = ((offset.toFloat() / contentHeight.toFloat()) * trackHeight.toFloat()).roundToInt()
        return rawPos.coerceIn(0, (trackHeight - thumbH).coerceAtLeast(0))
    }

    /** Adjusts offset minimally so `[itemTop, itemBottom]` is visible in the viewport (focus scroll). */
    fun ensureVisible(itemTop: Int, itemBottom: Int): Int {
        if (contentHeight <= viewportHeight) {
            offset = 0
            return 0
        }
        val viewTop = offset
        val viewBottom = offset + viewportHeight
        if (itemTop < viewTop) {
            offset = itemTop
        } else if (itemBottom > viewBottom) {
            offset = itemBottom - viewportHeight
        }
        return clamp()
    }
}

/**
 * Result of computing the top-level responsive partition between rail and page.
 */
data class SettingsFramePartition(
    val frame: Dim2i,
    val searchBarRect: Dim2i,
    val collapsedRailSelectorRect: Dim2i,
    val railRect: Dim2i,
    val pageRect: Dim2i,
    val isRailCollapsed: Boolean,
    val isBelowFrameMinHeight: Boolean
)

/**
 * Computes RSO-style integer partitions with responsive floor enforcement (TDD-034.5 §0.2 & 034.5.1 §2).
 */
object SettingsLayoutCalculator {
    fun computePartition(
        frame: Dim2i,
        metrics: SettingsLayoutMetrics = SettingsLayoutMetrics()
    ): SettingsFramePartition {
        val searchHeight = metrics.searchBarHeight.coerceAtLeast(metrics.enforcedMinTouchTarget)
        val minCombinedWidth = metrics.tabRailMinWidth + metrics.pageFrameMinWidth
        val isCollapsed = frame.width < minCombinedWidth
        val isBelowMinH = frame.height < metrics.frameMinHeight

        val searchBarRect = Dim2i(
            x = frame.x,
            y = frame.y,
            width = frame.width,
            height = searchHeight.coerceAtMost(frame.height.coerceAtLeast(0))
        )

        val bodyTop = searchBarRect.bottom + metrics.optionGroupPadding
        val bodyHeight = (frame.bottom - bodyTop).coerceAtLeast(0)

        return if (isCollapsed) {
            val selectorH = metrics.enforcedMinTouchTarget.coerceAtMost(bodyHeight)
            val selectorRect = Dim2i(frame.x, bodyTop, frame.width, selectorH)
            val pageTop = selectorRect.bottom + metrics.optionGroupPadding
            val pageH = (frame.bottom - pageTop).coerceAtLeast(0)
            SettingsFramePartition(
                frame = frame,
                searchBarRect = searchBarRect,
                collapsedRailSelectorRect = selectorRect,
                railRect = Dim2i(frame.x, bodyTop, 0, 0),
                pageRect = Dim2i(frame.x, pageTop, frame.width, pageH),
                isRailCollapsed = true,
                isBelowFrameMinHeight = isBelowMinH
            )
        } else {
            val proportionalRailW = (frame.width * metrics.tabRailPercent) / 100
            val railW = proportionalRailW.coerceIn(
                metrics.tabRailMinWidth,
                (frame.width - metrics.pageFrameMinWidth).coerceAtLeast(metrics.tabRailMinWidth)
            )
            val railRect = Dim2i(frame.x, bodyTop, railW, bodyHeight)
            val pageX = railRect.right + metrics.framePadding
            val pageW = (frame.right - pageX).coerceAtLeast(metrics.pageFrameMinWidth.coerceAtMost(frame.width - railW))
            val pageRect = Dim2i(pageX, bodyTop, pageW.coerceAtLeast(0), bodyHeight)
            SettingsFramePartition(
                frame = frame,
                searchBarRect = searchBarRect,
                collapsedRailSelectorRect = Dim2i(0, 0, 0, 0),
                railRect = railRect,
                pageRect = pageRect,
                isRailCollapsed = false,
                isBelowFrameMinHeight = isBelowMinH
            )
        }
    }

    /**
     * Separates the visual row rect from its centered non-overlapping touch target rect.
     */
    fun computeRowBounds(
        x: Int,
        slotTopY: Int,
        width: Int,
        metrics: SettingsLayoutMetrics
    ): Pair<Dim2i, Dim2i> {
        val stride = metrics.effectiveRowStride
        val touchH = metrics.enforcedMinTouchTarget.coerceAtMost(stride)
        val visualH = metrics.optionRowHeight.coerceAtMost(touchH)
        val visualOffsetY = (touchH - visualH) / 2
        val touchBounds = Dim2i(x, slotTopY, width, touchH)
        val visualBounds = Dim2i(x, slotTopY + visualOffsetY, width, visualH)
        return visualBounds to touchBounds
    }

    /** Computes a floating dropdown popover rect outside the scroll viewport clip. */
    fun computePopoverRect(anchor: Dim2i, itemCount: Int, itemHeight: Int, frameBounds: Dim2i): Dim2i {
        val h = (itemCount * itemHeight).coerceAtLeast(itemHeight).coerceAtMost(frameBounds.height.coerceAtLeast(itemHeight))
        val spaceBelow = frameBounds.bottom - anchor.bottom
        val y = if (spaceBelow >= h) {
            anchor.bottom
        } else {
            (anchor.y - h).coerceAtLeast(frameBounds.y)
        }
        val clampedH = h.coerceAtMost((frameBounds.bottom - y).coerceAtLeast(0))
        return Dim2i(
            x = anchor.x.coerceIn(frameBounds.x, (frameBounds.right - anchor.width).coerceAtLeast(frameBounds.x)),
            y = y,
            width = anchor.width.coerceAtMost(frameBounds.width),
            height = clampedH
        )
    }
}
