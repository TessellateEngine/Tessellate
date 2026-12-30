package com.nitrous.tessellate.ui

import com.nitrous.tessellate.graphics.Shader
import com.nitrous.tessellate.settings.ui.Dim2i
import com.nitrous.tessellate.settings.ui.LaidOutGroupHeader
import com.nitrous.tessellate.settings.ui.SettingsTheme
import com.nitrous.tessellate.settings.ui.SettingsToast
import com.nitrous.tessellate.settings.ui.SettingsUiSnapshot
import com.nitrous.tessellate.settings.ui.ThemeColor

/**
 * Pure charcoal-themed RSO-style quad renderer running on Tesselate's GLES 3.1+ UI pipeline.
 * Revised for TDD-035b §3 visual fidelity:
 * - Compact visual rows/tabs (19px) centered inside independent 48dp touch targets.
 * - Translucent row fills with NO permanent border (hover darkens; border only on focus / search-selection).
 * - Flat left-aligned rail tabs with a 2px selection stripe and NO permanent borders.
 * - Separate hover and focus visual states.
 * - Compact checkbox toggle (never pill/switch).
 * - Thin slider track with small thumb and side value readout (no bordered +/- button chrome).
 * - Compact visual search bar inside larger interaction bounds.
 * - Never reuses Tesselate's green UI textures.
 */
class CharcoalSettingsRenderer(
    private val drawSolidQuad: (x: Float, y: Float, w: Float, h: Float, r: Float, g: Float, b: Float, a: Float) -> Unit,
    private val drawRectOutline: (x: Float, y: Float, w: Float, h: Float, thickness: Float, r: Float, g: Float, b: Float, a: Float) -> Unit
) {
    fun drawFill(rect: Dim2i, color: ThemeColor) {
        if (rect.isEmpty) return
        drawSolidQuad(
            rect.x.toFloat(),
            rect.y.toFloat(),
            rect.width.toFloat(),
            rect.height.toFloat(),
            color.r,
            color.g,
            color.b,
            color.a
        )
    }

    fun drawFill(x: Float, y: Float, w: Float, h: Float, color: ThemeColor) {
        if (w <= 0f || h <= 0f) return
        drawSolidQuad(x, y, w, h, color.r, color.g, color.b, color.a)
    }

    fun drawBorder(rect: Dim2i, color: ThemeColor, thickness: Float) {
        if (rect.isEmpty) return
        drawRectOutline(
            rect.x.toFloat(),
            rect.y.toFloat(),
            rect.width.toFloat(),
            rect.height.toFloat(),
            thickness,
            color.r,
            color.g,
            color.b,
            color.a
        )
    }

    fun drawBorder(x: Float, y: Float, w: Float, h: Float, color: ThemeColor, thickness: Float) {
        if (w <= 0f || h <= 0f) return
        drawRectOutline(x, y, w, h, thickness, color.r, color.g, color.b, color.a)
    }

    fun renderBackdrop(
        snapshot: SettingsUiSnapshot,
        theme: SettingsTheme,
        shader: Shader,
        orthoMatrix: FloatArray,
        quadVaoId: Int,
        fontRenderer: BitmapFontRenderer
    ) {
        val p = snapshot.partition
        // Full outer dimmer so the world backdrop recedes cleanly
        drawFill(0f, 0f, p.frame.right + p.frame.x.toFloat(), p.frame.bottom + p.frame.y.toFloat() + 120f, ThemeColor(0.025f, 0.028f, 0.034f, 0.68f))

        // Subtle translucent charcoal surfaces (no heavy outlined pane boxes)
        drawFill(p.frame, ThemeColor(theme.frameBackground.r, theme.frameBackground.g, theme.frameBackground.b, 0.78f))

        if (!p.isRailCollapsed) {
            drawFill(p.railRect, ThemeColor(theme.railBackground.r, theme.railBackground.g, theme.railBackground.b, 0.62f))
            // Single hairline divider separating rail and page
            drawFill(p.railRect.right.toFloat(), p.railRect.y.toFloat(), 1f, p.railRect.height.toFloat(), ThemeColor(theme.border.r, theme.border.g, theme.border.b, 0.45f))
        } else {
            drawFill(p.collapsedRailSelectorRect, ThemeColor(theme.tabSelectedBackground.r, theme.tabSelectedBackground.g, theme.tabSelectedBackground.b, 0.75f))
            val activeLabel = snapshot.activeTab.displayName
            fontRenderer.drawText(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = "Tab: $activeLabel v",
                x = (p.collapsedRailSelectorRect.x + 12).toFloat(),
                y = p.collapsedRailSelectorRect.centerY - fontRenderer.measureHeight(1) * 0.5f,
                scale = 1,
                r = theme.textPrimary.r,
                g = theme.textPrimary.g,
                b = theme.textPrimary.b,
                a = theme.textPrimary.a
            )
        }

        drawFill(p.pageRect, ThemeColor(theme.pageBackground.r, theme.pageBackground.g, theme.pageBackground.b, 0.54f))
    }

    fun renderScrollbars(
        snapshot: SettingsUiSnapshot,
        theme: SettingsTheme
    ) {
        val p = snapshot.partition
        if (!p.isRailCollapsed && snapshot.railScrollbarVisible) {
            val track = Dim2i(
                x = p.railRect.right - 5,
                y = p.railRect.y + 2,
                width = 3,
                height = (p.railRect.height - 4).coerceAtLeast(1)
            )
            drawFill(track, theme.scrollbarTrack)
            val thumb = Dim2i(track.x, track.y + snapshot.railThumbTop, track.width, snapshot.railThumbHeight.coerceAtLeast(12))
            drawFill(thumb, theme.scrollbarThumb)
        }
        if (snapshot.pageScrollbarVisible) {
            val track = Dim2i(
                x = p.pageRect.right - 5,
                y = p.pageRect.y + 2,
                width = 3,
                height = (p.pageRect.height - 4).coerceAtLeast(1)
            )
            drawFill(track, theme.scrollbarTrack)
            val thumb = Dim2i(track.x, track.y + snapshot.pageThumbTop, track.width, snapshot.pageThumbHeight.coerceAtLeast(12))
            drawFill(thumb, theme.scrollbarThumb)
        }
    }

    /**
     * Compact visual search bar (22px tall) centered inside the larger 48dp interaction bounds.
     */
    fun renderSearchBar(
        rect: Dim2i,
        clearRect: Dim2i,
        query: String,
        isFocused: Boolean,
        theme: SettingsTheme,
        shader: Shader,
        orthoMatrix: FloatArray,
        quadVaoId: Int,
        fontRenderer: BitmapFontRenderer
    ) {
        if (rect.isEmpty) return
        val visualRect = centerVisualVertically(rect, VISUAL_SEARCH_HEIGHT)
        drawFill(visualRect, ThemeColor(theme.sliderTrack.r, theme.sliderTrack.g, theme.sliderTrack.b, 0.85f))
        if (isFocused) {
            drawBorder(visualRect, theme.focusRing, 1.5f)
        }
        val scale = 1
        val display = if (query.isEmpty()) "Search options..." else query
        val color = if (query.isEmpty()) theme.textSecondary else theme.textPrimary
        val textY = visualRect.centerY - fontRenderer.measureHeight(scale) * 0.5f
        val maxTextW = (visualRect.width - (if (clearRect.isEmpty) 20 else 32)).coerceAtLeast(40)
        val clipped = clipTextToWidth(fontRenderer, display, maxTextW.toFloat(), scale)
        fontRenderer.drawText(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            text = clipped,
            x = (visualRect.x + 10).toFloat(),
            y = textY,
            scale = scale,
            r = color.r,
            g = color.g,
            b = color.b,
            a = color.a
        )

        if (!clearRect.isEmpty) {
            val clearVisual = centerVisualVertically(clearRect, VISUAL_SEARCH_HEIGHT)
            fontRenderer.drawTextCentered(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = "x",
                centerX = clearVisual.centerX.toFloat(),
                centerY = clearVisual.centerY.toFloat(),
                scale = scale,
                r = theme.textSecondary.r,
                g = theme.textSecondary.g,
                b = theme.textSecondary.b,
                a = 1f
            )
        }
    }

    fun renderGroupHeader(
        header: LaidOutGroupHeader,
        viewport: Dim2i,
        theme: SettingsTheme,
        shader: Shader,
        orthoMatrix: FloatArray,
        quadVaoId: Int,
        fontRenderer: BitmapFontRenderer
    ) {
        val b = header.bounds
        if (b.isEmpty || b.bottom <= viewport.y || b.y >= viewport.bottom) return
        val visualRect = centerVisualVertically(b, TAB_HEADER_HEIGHT)
        drawFill(visualRect, ThemeColor(theme.railBackground.r, theme.railBackground.g, theme.railBackground.b, 0.45f))
        val glyph = if (header.isCollapsed) ">" else "v"
        val noteSuffix = header.group.hardwareNote?.let { " ($it)" }.orEmpty()
        val label = "$glyph ${header.group.label}$noteSuffix"
        val scale = 1
        val textY = visualRect.centerY - fontRenderer.measureHeight(scale) * 0.5f
        val color = if (header.group.hardwareNote != null) theme.warning else theme.textSecondary
        fontRenderer.drawText(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            text = clipTextToWidth(fontRenderer, label, (visualRect.width - 14).toFloat(), scale),
            x = (visualRect.x + 8).toFloat(),
            y = textY,
            scale = scale,
            r = color.r,
            g = color.g,
            b = color.b,
            a = color.a
        )
    }

    fun renderCharcoalButton(
        rect: Dim2i,
        label: String,
        isSelected: Boolean = false,
        isHovered: Boolean = false,
        isFocused: Boolean = false,
        isEnabled: Boolean = true,
        accentFill: Boolean = false,
        borderColor: ThemeColor? = null,
        drawPermanentBorder: Boolean = false,
        theme: SettingsTheme,
        shader: Shader,
        orthoMatrix: FloatArray,
        quadVaoId: Int,
        fontRenderer: BitmapFontRenderer,
        fontScale: Int = 1
    ) {
        if (rect.isEmpty) return
        val bg = when {
            !isEnabled -> ThemeColor(theme.sliderTrack.r, theme.sliderTrack.g, theme.sliderTrack.b, 0.45f)
            accentFill -> theme.accent
            isSelected -> ThemeColor(theme.tabSelectedBackground.r, theme.tabSelectedBackground.g, theme.tabSelectedBackground.b, 0.85f)
            isHovered -> darkenColor(theme.rowHoverBackground, 0.82f, 0.85f)
            else -> ThemeColor(theme.rowBackground.r, theme.rowBackground.g, theme.rowBackground.b, 0.65f)
        }
        drawFill(rect, bg)
        val effectiveBorder = borderColor ?: when {
            isFocused -> theme.focusRing
            drawPermanentBorder -> ThemeColor(theme.border.r, theme.border.g, theme.border.b, 0.55f)
            else -> null
        }
        if (effectiveBorder != null) {
            drawBorder(rect, effectiveBorder, if (isFocused) 1.5f else 1f)
        }
        val txtColor = when {
            !isEnabled -> theme.textDisabled
            accentFill -> ThemeColor(0.08f, 0.10f, 0.12f, 1f)
            else -> theme.textPrimary
        }
        val scale = fontScale.coerceAtLeast(1)
        val clipped = clipTextToWidth(fontRenderer, label, (rect.width - 10).toFloat(), scale)
        fontRenderer.drawTextCentered(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            text = clipped,
            centerX = rect.centerX.toFloat(),
            centerY = rect.centerY.toFloat(),
            scale = scale,
            r = txtColor.r,
            g = txtColor.g,
            b = txtColor.b,
            a = txtColor.a
        )
    }

    /**
     * Subtle borderless slider step glyph (`-` / `+`) so the slider silhouette stays clean
     * while keeping the full 48dp touch hitbox intact.
     */
    fun renderSubtleGlyphButton(
        rect: Dim2i,
        glyph: String,
        isHovered: Boolean,
        isFocused: Boolean,
        theme: SettingsTheme,
        shader: Shader,
        orthoMatrix: FloatArray,
        quadVaoId: Int,
        fontRenderer: BitmapFontRenderer
    ) {
        if (rect.isEmpty) return
        if (isHovered) {
            drawFill(centerVisualVertically(rect, VISUAL_ROW_HEIGHT), darkenColor(theme.rowHoverBackground, 0.78f, 0.55f))
        }
        if (isFocused) {
            drawBorder(centerVisualVertically(rect, VISUAL_ROW_HEIGHT), theme.focusRing, 1.5f)
        }
        val color = if (isHovered || isFocused) theme.textPrimary else theme.textSecondary
        fontRenderer.drawTextCentered(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            text = glyph,
            centerX = rect.centerX.toFloat(),
            centerY = rect.centerY.toFloat(),
            scale = 1,
            r = color.r,
            g = color.g,
            b = color.b,
            a = color.a
        )
    }

    /**
     * Compact square checkbox toggle (TDD-035b §3 — NOT a sliding pill switch).
     */
    fun renderToggleControl(
        rect: Dim2i,
        enabled: Boolean,
        isHovered: Boolean,
        isFocused: Boolean = false,
        isLocked: Boolean = false,
        theme: SettingsTheme,
        shader: Shader,
        orthoMatrix: FloatArray,
        quadVaoId: Int,
        fontRenderer: BitmapFontRenderer,
        fontScale: Int = 1
    ) {
        if (rect.isEmpty) return
        val boxSize = (minOf(rect.height, VISUAL_CHECKBOX_SIZE)).coerceIn(12, 16)
        val boxX = rect.right - boxSize - 6
        val boxY = rect.centerY - boxSize / 2
        val boxColor = when {
            isLocked -> ThemeColor(theme.sliderTrack.r, theme.sliderTrack.g, theme.sliderTrack.b, 0.45f)
            enabled && isHovered -> darkenColor(theme.accent, 0.88f, 1f)
            enabled -> theme.accent
            isHovered -> darkenColor(theme.rowHoverBackground, 0.78f, 0.90f)
            else -> ThemeColor(theme.sliderTrack.r, theme.sliderTrack.g, theme.sliderTrack.b, 0.85f)
        }
        drawFill(boxX.toFloat(), boxY.toFloat(), boxSize.toFloat(), boxSize.toFloat(), boxColor)
        drawBorder(
            x = boxX.toFloat(),
            y = boxY.toFloat(),
            w = boxSize.toFloat(),
            h = boxSize.toFloat(),
            color = if (isLocked) theme.textDisabled else if (isFocused) theme.focusRing else if (enabled) theme.accent else theme.border,
            thickness = if (isFocused && !isLocked) 1.5f else 1f
        )
        if (enabled && !isLocked) {
            val innerPad = 3
            val inner = (boxSize - innerPad * 2).coerceAtLeast(4)
            drawFill(
                (boxX + innerPad).toFloat(),
                (boxY + innerPad).toFloat(),
                inner.toFloat(),
                inner.toFloat(),
                ThemeColor(0.08f, 0.10f, 0.12f, 0.95f)
            )
            // Crisp diagonal checkmark dot emphasis
            fontRenderer.drawTextCentered(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = "x",
                centerX = (boxX + boxSize * 0.5f),
                centerY = (boxY + boxSize * 0.5f),
                scale = fontScale.coerceAtLeast(1),
                r = theme.textPrimary.r,
                g = theme.textPrimary.g,
                b = theme.textPrimary.b,
                a = 1f
            )
        }
    }

    /**
     * Thin horizontal slider track with small thumb and external readout (TDD-035b §3).
     */
    fun renderSliderTrack(
        rect: Dim2i,
        fraction: Float,
        displayText: String,
        theme: SettingsTheme,
        shader: Shader,
        orthoMatrix: FloatArray,
        quadVaoId: Int,
        fontRenderer: BitmapFontRenderer,
        fontScale: Int = 1
    ) {
        if (rect.isEmpty) return
        val railH = SLIDER_TRACK_HEIGHT.toFloat()
        val railY = rect.centerY - railH * 0.5f
        val clampedFrac = fraction.coerceIn(0f, 1f)
        drawFill(rect.x.toFloat(), railY, rect.width.toFloat(), railH, ThemeColor(theme.sliderTrack.r, theme.sliderTrack.g, theme.sliderTrack.b, 0.92f))

        val fillW = rect.width * clampedFrac
        if (fillW > 0f) {
            drawFill(rect.x.toFloat(), railY, fillW, railH, theme.accent)
        }

        val thumbW = SLIDER_THUMB_WIDTH.toFloat()
        val thumbH = SLIDER_THUMB_HEIGHT.toFloat()
        val thumbX = (rect.x + fillW - thumbW * 0.5f)
            .coerceIn(rect.x.toFloat(), (rect.right - thumbW).coerceAtLeast(rect.x.toFloat()))
        val thumbY = rect.centerY - thumbH * 0.5f
        drawFill(thumbX, thumbY, thumbW, thumbH, theme.textPrimary)

        if (displayText.isNotEmpty()) {
            fontRenderer.drawTextCentered(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = displayText,
                centerX = rect.centerX.toFloat(),
                centerY = rect.centerY.toFloat(),
                scale = fontScale.coerceAtLeast(1),
                r = theme.textPrimary.r,
                g = theme.textPrimary.g,
                b = theme.textPrimary.b,
                a = 1f,
                shadow = true
            )
        }
    }

    fun renderVarianceTrack(
        rect: Dim2i,
        minFraction: Float,
        maxFraction: Float,
        displayText: String,
        theme: SettingsTheme,
        shader: Shader,
        orthoMatrix: FloatArray,
        quadVaoId: Int,
        fontRenderer: BitmapFontRenderer,
        fontScale: Int = 1
    ) {
        if (rect.isEmpty) return
        val railH = SLIDER_TRACK_HEIGHT.toFloat()
        val railY = rect.centerY - railH * 0.5f
        drawFill(rect.x.toFloat(), railY, rect.width.toFloat(), railH, ThemeColor(theme.sliderTrack.r, theme.sliderTrack.g, theme.sliderTrack.b, 0.92f))

        val fMin = minFraction.coerceIn(0f, 1f)
        val fMax = maxFraction.coerceIn(fMin, 1f)
        val startX = rect.x + rect.width * fMin
        val spanW = (rect.width * (fMax - fMin)).coerceAtLeast(3f)
        drawFill(startX, railY, spanW, railH, theme.accent)

        val thumbW = SLIDER_THUMB_WIDTH.toFloat()
        val thumbH = SLIDER_THUMB_HEIGHT.toFloat()
        val thumbY = rect.centerY - thumbH * 0.5f
        drawFill((startX - thumbW * 0.5f).coerceIn(rect.x.toFloat(), (rect.right - thumbW).toFloat()), thumbY, thumbW, thumbH, theme.textPrimary)
        drawFill((startX + spanW - thumbW * 0.5f).coerceIn(rect.x.toFloat(), (rect.right - thumbW).toFloat()), thumbY, thumbW, thumbH, theme.accent)

        if (displayText.isNotEmpty()) {
            fontRenderer.drawTextCentered(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = displayText,
                centerX = rect.centerX.toFloat(),
                centerY = (rect.centerY - 9f),
                scale = fontScale.coerceAtLeast(1),
                r = theme.textSecondary.r,
                g = theme.textSecondary.g,
                b = theme.textSecondary.b,
                a = 0.95f
            )
        }
    }

    fun renderPopover(
        popoverRect: Dim2i,
        items: List<Pair<String, Dim2i>>,
        selectedValue: String?,
        theme: SettingsTheme,
        shader: Shader,
        orthoMatrix: FloatArray,
        quadVaoId: Int,
        fontRenderer: BitmapFontRenderer,
        fontScale: Int
    ) {
        if (popoverRect.isEmpty) return
        drawFill(popoverRect, theme.popoverBackground)
        drawBorder(popoverRect, theme.focusRing, 1.5f)
        for ((label, itemRect) in items) {
            val isSel = (selectedValue == label)
            if (isSel) {
                drawFill(itemRect, theme.tabSelectedBackground)
            }
            fontRenderer.drawText(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = clipTextToWidth(fontRenderer, label, (itemRect.width - 14).toFloat(), fontScale.coerceAtLeast(1)),
                x = (itemRect.x + 8).toFloat(),
                y = itemRect.centerY - fontRenderer.measureHeight(fontScale.coerceAtLeast(1)) * 0.5f,
                scale = fontScale.coerceAtLeast(1),
                r = if (isSel) theme.accent.r else theme.textPrimary.r,
                g = if (isSel) theme.accent.g else theme.textPrimary.g,
                b = if (isSel) theme.accent.b else theme.textPrimary.b,
                a = 1f
            )
        }
    }

    /**
     * Translucent option row with NO permanent border (TDD-035b §3).
     * Hover darkens the fill; border appears strictly when [isFocused] or [isSearchSelected].
     */
    fun renderRowContainer(
        rowRect: Dim2i,
        isFocused: Boolean,
        isHovered: Boolean = false,
        isSearchSelected: Boolean = false,
        theme: SettingsTheme
    ) {
        if (rowRect.isEmpty) return
        val baseColor = if (isHovered) {
            darkenColor(theme.rowHoverBackground, 0.78f, 0.72f)
        } else {
            ThemeColor(theme.rowBackground.r, theme.rowBackground.g, theme.rowBackground.b, 0.48f)
        }
        drawFill(rowRect, baseColor)
        if (isFocused || isSearchSelected) {
            drawBorder(
                rect = rowRect,
                color = theme.focusRing,
                thickness = 1.5f
            )
        }
    }

    fun renderToast(
        toast: SettingsToast,
        frame: Dim2i,
        theme: SettingsTheme,
        shader: Shader,
        orthoMatrix: FloatArray,
        quadVaoId: Int,
        fontRenderer: BitmapFontRenderer
    ) {
        val toastW = (frame.width * 0.62f).toInt().coerceIn(280, 560)
        val toastH = 56
        val toastRect = Dim2i(
            x = frame.centerX - toastW / 2,
            y = frame.bottom - toastH - 12,
            width = toastW,
            height = toastH
        )
        drawFill(toastRect, theme.toastBackground)
        drawBorder(toastRect, theme.warning, 1.5f)
        fontRenderer.drawTextCentered(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            text = toast.title,
            centerX = toastRect.centerX.toFloat(),
            centerY = (toastRect.y + 18).toFloat(),
            scale = 1,
            r = theme.warning.r,
            g = theme.warning.g,
            b = theme.warning.b,
            a = 1f
        )
        fontRenderer.drawTextCentered(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            text = clipTextToWidth(fontRenderer, toast.body, (toastW - 20).toFloat(), 1),
            centerX = toastRect.centerX.toFloat(),
            centerY = (toastRect.y + 38).toFloat(),
            scale = 1,
            r = theme.textPrimary.r,
            g = theme.textPrimary.g,
            b = theme.textPrimary.b,
            a = 1f
        )
    }

    /**
     * Sharp-cornered charcoal hover panel showing setting description and the engine-owned
     * qualitative three-axis impact ladder (`Perf`, `Mem`, `Therm` or `Variable`) (TDD-035.5b §3).
     */
    fun renderImpactHoverPanel(
        title: String,
        description: String,
        perfLabel: String,
        memLabel: String,
        thermalLabel: String,
        frame: Dim2i,
        theme: SettingsTheme,
        shader: Shader,
        orthoMatrix: FloatArray,
        quadVaoId: Int,
        fontRenderer: BitmapFontRenderer
    ) {
        val panelW = (frame.width * 0.56f).toInt().coerceIn(280, 560)
        val panelH = 82
        val panelRect = Dim2i(
            x = frame.right - panelW - 12,
            y = frame.bottom - panelH - 54,
            width = panelW,
            height = panelH
        )
        drawFill(panelRect, theme.popoverBackground)
        drawBorder(panelRect, theme.border, 1f)
        val maxW = (panelW - 20).toFloat()
        fontRenderer.drawText(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            text = clipTextToWidth(fontRenderer, title, maxW, 1),
            x = (panelRect.x + 10).toFloat(),
            y = (panelRect.y + 8).toFloat(),
            scale = 1,
            r = theme.accent.r,
            g = theme.accent.g,
            b = theme.accent.b,
            a = 1f
        )
        fontRenderer.drawText(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            text = clipTextToWidth(fontRenderer, description, maxW, 1),
            x = (panelRect.x + 10).toFloat(),
            y = (panelRect.y + 26).toFloat(),
            scale = 1,
            r = theme.textPrimary.r,
            g = theme.textPrimary.g,
            b = theme.textPrimary.b,
            a = 1f
        )
        val impactsLine = "Perf: $perfLabel | Mem: $memLabel | Therm: $thermalLabel"
        fontRenderer.drawText(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            text = clipTextToWidth(fontRenderer, impactsLine, maxW, 1),
            x = (panelRect.x + 10).toFloat(),
            y = (panelRect.y + 46).toFloat(),
            scale = 1,
            r = theme.warning.r,
            g = theme.warning.g,
            b = theme.warning.b,
            a = 1f
        )
        fontRenderer.drawText(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            text = "Qualitative estimate (device-independent)",
            x = (panelRect.x + 10).toFloat(),
            y = (panelRect.y + 64).toFloat(),
            scale = 1,
            r = theme.textSecondary.r,
            g = theme.textSecondary.g,
            b = theme.textSecondary.b,
            a = 0.9f
        )
    }

    /**
     * Flat left-aligned tab button with a 2px selection stripe and NO permanent border.
     * Hover ([isHovered]) and focus ([isFocused]) are visually distinct states (TDD-035b §3).
     */
    fun renderTabEntry(
        label: String,
        rect: Dim2i,
        isSelected: Boolean,
        isLocked: Boolean,
        isStrikethrough: Boolean,
        isHovered: Boolean,
        isFocused: Boolean,
        theme: SettingsTheme,
        shader: Shader,
        orthoMatrix: FloatArray,
        quadVaoId: Int,
        fontRenderer: BitmapFontRenderer
    ) {
        if (rect.isEmpty) return
        val bg = when {
            isSelected -> ThemeColor(theme.tabSelectedBackground.r, theme.tabSelectedBackground.g, theme.tabSelectedBackground.b, 0.72f)
            isHovered -> darkenColor(theme.rowHoverBackground, 0.78f, 0.56f)
            else -> ThemeColor(theme.rowBackground.r, theme.rowBackground.g, theme.rowBackground.b, 0.0f)
        }
        if (bg.a > 0f) {
            drawFill(rect, bg)
        }
        if (isSelected && !isLocked) {
            drawFill(rect.x.toFloat(), rect.y.toFloat(), SELECTION_STRIPE_PX, rect.height.toFloat(), theme.accent)
        }
        if (isFocused) {
            drawBorder(rect = rect, color = theme.focusRing, thickness = 1.5f)
        }
        val txt = when {
            isLocked -> theme.textDisabled
            isSelected -> theme.textPrimary
            else -> theme.textSecondary
        }
        val scale = 1
        val textX = (rect.x + 10).toFloat()
        val textY = rect.centerY - fontRenderer.measureHeight(scale) * 0.5f
        val clipped = clipTextToWidth(fontRenderer, label, (rect.width - 16).toFloat(), scale)
        fontRenderer.drawText(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            text = clipped,
            x = textX,
            y = textY,
            scale = scale,
            r = txt.r,
            g = txt.g,
            b = txt.b,
            a = txt.a
        )
        if (isStrikethrough) {
            val lineW = fontRenderer.measureWidth(clipped, scale).toInt().coerceAtLeast(16)
            val lineRect = Dim2i(rect.x + 10, rect.centerY, lineW, 1)
            drawFill(lineRect, theme.textDisabled)
        }
    }

    companion object {
        const val VISUAL_ROW_HEIGHT = 24
        const val VISUAL_TAB_HEIGHT = 24
        const val TAB_HEADER_HEIGHT = 20
        const val GROUP_PADDING = 6
        const val DESKTOP_RAIL_MAX_WIDTH = 240
        const val RAIL_MAX_RATIO_PERCENT = 28
        const val SELECTION_STRIPE_PX = 3f
        const val VISUAL_CHECKBOX_SIZE = 18
        const val VISUAL_SEARCH_HEIGHT = 26
        const val SLIDER_TRACK_HEIGHT = 5
        const val SLIDER_THUMB_WIDTH = 8
        const val SLIDER_THUMB_HEIGHT = 15
        const val TOUCH_TARGET_DP = 48
        const val CONTENT_MAX_WIDTH = 1120

        fun centerVisualVertically(outer: Dim2i, targetVisualHeight: Int): Dim2i {
            val vh = targetVisualHeight.coerceIn(1, outer.height.coerceAtLeast(1))
            val vy = outer.y + (outer.height - vh) / 2
            return Dim2i(outer.x, vy, outer.width, vh)
        }

        fun darkenColor(color: ThemeColor, factor: Float, alpha: Float): ThemeColor = ThemeColor(
            r = (color.r * factor).coerceIn(0f, 1f),
            g = (color.g * factor).coerceIn(0f, 1f),
            b = (color.b * factor).coerceIn(0f, 1f),
            a = alpha.coerceIn(0f, 1f)
        )

        fun clipTextToWidth(
            fontRenderer: BitmapFontRenderer,
            text: String,
            maxWidth: Float,
            scale: Int
        ): String {
            if (maxWidth <= 0f || text.isEmpty()) return ""
            if (fontRenderer.measureWidth(text, scale) <= maxWidth) return text
            val ellipsis = "..."
            val ellipsisW = fontRenderer.measureWidth(ellipsis, scale)
            if (ellipsisW >= maxWidth) return ""
            var end = text.length
            while (end > 0 && fontRenderer.measureWidth(text.substring(0, end), scale) + ellipsisW > maxWidth) {
                end--
            }
            return if (end <= 0) ellipsis else text.substring(0, end) + ellipsis
        }
    }
}
