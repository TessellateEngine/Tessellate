package com.nitrous.tessellate.ui

import com.nitrous.tessellate.graphics.Shader
import com.nitrous.tessellate.settings.SettingControlType
import com.nitrous.tessellate.settings.SettingsTabId
import com.nitrous.tessellate.settings.ui.Dim2i
import com.nitrous.tessellate.settings.ui.LaidOutGroupHeader
import com.nitrous.tessellate.settings.ui.SettingsTheme
import com.nitrous.tessellate.settings.ui.SettingsToast
import com.nitrous.tessellate.settings.ui.SettingsUiSnapshot
import com.nitrous.tessellate.settings.ui.ThemeColor

/**
 * Pure charcoal-themed RSO-style quad renderer running on Tesselate's GLES 3.1+ UI pipeline.
 * Never reuses Tesselate's green UI textures (TDD-034.5 §5).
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
        // Full outer dimmer so underlying showcase doesn't distract
        drawFill(0f, 0f, p.frame.right + p.frame.x.toFloat(), p.frame.bottom + p.frame.y.toFloat(), ThemeColor(0.03f, 0.035f, 0.042f, 0.72f))

        // Full frame charcoal backdrop (no green textures)
        drawFill(p.frame, theme.frameBackground)
        drawBorder(p.frame, theme.border, theme.borderThicknessPx.toFloat())

        // Left tab rail or collapsed selector bar
        if (!p.isRailCollapsed) {
            drawFill(p.railRect, theme.railBackground)
            drawBorder(p.railRect, theme.border, theme.borderThicknessPx.toFloat())
        } else {
            drawFill(p.collapsedRailSelectorRect, theme.tabSelectedBackground)
            drawBorder(p.collapsedRailSelectorRect, theme.border, theme.borderThicknessPx.toFloat())
            val activeLabel = snapshot.activeTab.displayName
            fontRenderer.drawTextCentered(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = "Tab: $activeLabel v",
                centerX = p.collapsedRailSelectorRect.centerX.toFloat(),
                centerY = p.collapsedRailSelectorRect.centerY.toFloat(),
                scale = theme.bodyFontScale,
                r = theme.textPrimary.r,
                g = theme.textPrimary.g,
                b = theme.textPrimary.b,
                a = theme.textPrimary.a
            )
        }

        // Right page frame
        drawFill(p.pageRect, theme.pageBackground)
        drawBorder(p.pageRect, theme.border, theme.borderThicknessPx.toFloat())
    }

    fun renderScrollbars(
        snapshot: SettingsUiSnapshot,
        theme: SettingsTheme
    ) {
        val p = snapshot.partition
        if (!p.isRailCollapsed && snapshot.railScrollbarVisible) {
            val track = Dim2i(
                x = p.railRect.right - 8,
                y = p.railRect.y + 2,
                width = 6,
                height = (p.railRect.height - 4).coerceAtLeast(1)
            )
            drawFill(track, theme.scrollbarTrack)
            val thumb = Dim2i(track.x, track.y + snapshot.railThumbTop, track.width, snapshot.railThumbHeight.coerceAtLeast(12))
            drawFill(thumb, theme.scrollbarThumb)
        }
        if (snapshot.pageScrollbarVisible) {
            val track = Dim2i(
                x = p.pageRect.right - 8,
                y = p.pageRect.y + 2,
                width = 6,
                height = (p.pageRect.height - 4).coerceAtLeast(1)
            )
            drawFill(track, theme.scrollbarTrack)
            val thumb = Dim2i(track.x, track.y + snapshot.pageThumbTop, track.width, snapshot.pageThumbHeight.coerceAtLeast(12))
            drawFill(thumb, theme.scrollbarThumb)
        }
    }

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
        drawFill(rect, theme.sliderTrack)
        drawBorder(
            rect = rect,
            color = if (isFocused) theme.focusRing else theme.border,
            thickness = if (isFocused) theme.focusRingThicknessPx.toFloat() else theme.borderThicknessPx.toFloat()
        )
        val scale = theme.bodyFontScale.coerceAtLeast(1)
        val display = if (query.isEmpty()) "Search settings..." else query
        val color = if (query.isEmpty()) theme.textSecondary else theme.textPrimary
        val textY = rect.centerY - fontRenderer.measureHeight(scale) * 0.5f
        val maxTextW = (rect.width - (if (clearRect.isEmpty) 24 else clearRect.width + 28)).coerceAtLeast(40)
        val clipped = clipTextToWidth(fontRenderer, display, maxTextW.toFloat(), scale)
        fontRenderer.drawText(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            text = clipped,
            x = (rect.x + 14).toFloat(),
            y = textY,
            scale = scale,
            r = color.r,
            g = color.g,
            b = color.b,
            a = color.a
        )

        if (!clearRect.isEmpty) {
            drawFill(clearRect, theme.rowHoverBackground)
            drawBorder(clearRect, theme.border, 1.5f)
            fontRenderer.drawTextCentered(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = "X",
                centerX = clearRect.centerX.toFloat(),
                centerY = clearRect.centerY.toFloat(),
                scale = scale,
                r = theme.textPrimary.r,
                g = theme.textPrimary.g,
                b = theme.textPrimary.b,
                a = theme.textPrimary.a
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
        val bg = ThemeColor(theme.railBackground.r, theme.railBackground.g, theme.railBackground.b, 0.9f)
        drawFill(b, bg)
        drawFill(b.x.toFloat(), (b.bottom - 1).toFloat(), b.width.toFloat(), 1f, theme.border)
        val glyph = if (header.isCollapsed) ">" else "v"
        val noteSuffix = header.group.hardwareNote?.let { " ($it)" }.orEmpty()
        val label = "$glyph ${header.group.label}$noteSuffix"
        val scale = (theme.bodyFontScale - 1).coerceAtLeast(1)
        val textY = b.centerY - fontRenderer.measureHeight(scale) * 0.5f
        val color = if (header.group.hardwareNote != null) theme.warning else theme.textSecondary
        fontRenderer.drawText(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            text = clipTextToWidth(fontRenderer, label, (b.width - 16).toFloat(), scale),
            x = (b.x + 10).toFloat(),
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
        isEnabled: Boolean = true,
        accentFill: Boolean = false,
        borderColor: ThemeColor? = null,
        theme: SettingsTheme,
        shader: Shader,
        orthoMatrix: FloatArray,
        quadVaoId: Int,
        fontRenderer: BitmapFontRenderer,
        fontScale: Int = theme.bodyFontScale
    ) {
        if (rect.isEmpty) return
        val bg = when {
            !isEnabled -> theme.sliderTrack
            accentFill -> theme.accent
            isSelected -> theme.tabSelectedBackground
            isHovered -> theme.rowHoverBackground
            else -> theme.rowBackground
        }
        val border = borderColor ?: when {
            isHovered || isSelected -> theme.focusRing
            else -> theme.border
        }
        drawFill(rect, bg)
        drawBorder(rect, border, theme.borderThicknessPx.toFloat())
        val txtColor = when {
            !isEnabled -> theme.textDisabled
            accentFill -> ThemeColor(0.08f, 0.10f, 0.12f, 1f)
            else -> theme.textPrimary
        }
        val clipped = clipTextToWidth(fontRenderer, label, (rect.width - 12).toFloat(), fontScale.coerceAtLeast(1))
        fontRenderer.drawTextCentered(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            text = clipped,
            centerX = rect.centerX.toFloat(),
            centerY = rect.centerY.toFloat(),
            scale = fontScale.coerceAtLeast(1),
            r = txtColor.r,
            g = txtColor.g,
            b = txtColor.b,
            a = txtColor.a
        )
    }

    fun renderToggleControl(
        rect: Dim2i,
        enabled: Boolean,
        isHovered: Boolean,
        theme: SettingsTheme,
        shader: Shader,
        orthoMatrix: FloatArray,
        quadVaoId: Int,
        fontRenderer: BitmapFontRenderer,
        fontScale: Int
    ) {
        if (rect.isEmpty) return
        drawFill(rect, if (isHovered) theme.rowHoverBackground else theme.sliderTrack)
        drawBorder(rect, if (enabled) theme.accent else theme.border, theme.borderThicknessPx.toFloat())

        val boxPad = 6
        val pillW = (rect.width / 2 - boxPad).coerceIn(28, 52)
        val pillH = (rect.height - boxPad * 2).coerceAtLeast(12)
        val pillX = if (enabled) rect.right - pillW - boxPad else rect.x + boxPad
        val pillColor = if (enabled) theme.accent else theme.scrollbarThumb
        drawFill(pillX.toFloat(), (rect.y + boxPad).toFloat(), pillW.toFloat(), pillH.toFloat(), pillColor)

        val text = if (enabled) "ON" else "OFF"
        val txtColor = if (enabled) theme.textPrimary else theme.textSecondary
        val textCenterX = if (enabled) rect.x + (rect.width - pillW) * 0.5f else rect.right - (rect.width - pillW) * 0.5f
        fontRenderer.drawTextCentered(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            text = text,
            centerX = textCenterX,
            centerY = rect.centerY.toFloat(),
            scale = fontScale.coerceAtLeast(1),
            r = txtColor.r,
            g = txtColor.g,
            b = txtColor.b,
            a = txtColor.a
        )
    }

    fun renderSliderTrack(
        rect: Dim2i,
        fraction: Float,
        displayText: String,
        theme: SettingsTheme,
        shader: Shader,
        orthoMatrix: FloatArray,
        quadVaoId: Int,
        fontRenderer: BitmapFontRenderer,
        fontScale: Int
    ) {
        if (rect.isEmpty) return
        drawFill(rect, theme.sliderTrack)
        drawBorder(rect, theme.border, theme.borderThicknessPx.toFloat())

        val pad = 3
        val innerW = (rect.width - pad * 2).coerceAtLeast(0)
        val fillW = (innerW * fraction.coerceIn(0f, 1f))
        if (fillW > 0f) {
            drawFill(
                x = (rect.x + pad).toFloat(),
                y = (rect.y + pad).toFloat(),
                w = fillW,
                h = (rect.height - pad * 2).coerceAtLeast(4).toFloat(),
                color = theme.sliderFill
            )
        }
        val handleX = (rect.x + pad + fillW - 3f).coerceIn((rect.x + pad).toFloat(), (rect.right - pad - 6).toFloat())
        drawFill(
            x = handleX,
            y = (rect.y + 1).toFloat(),
            w = 6f,
            h = (rect.height - 2).coerceAtLeast(6).toFloat(),
            color = theme.textPrimary
        )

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
        fontScale: Int
    ) {
        if (rect.isEmpty) return
        drawFill(rect, theme.sliderTrack)
        drawBorder(rect, theme.border, theme.borderThicknessPx.toFloat())

        val pad = 3
        val innerW = (rect.width - pad * 2).coerceAtLeast(0)
        val fMin = minFraction.coerceIn(0f, 1f)
        val fMax = maxFraction.coerceIn(fMin, 1f)
        val startX = rect.x + pad + innerW * fMin
        val spanW = (innerW * (fMax - fMin)).coerceAtLeast(4f)
        drawFill(startX, (rect.y + pad).toFloat(), spanW, (rect.height - pad * 2).coerceAtLeast(4).toFloat(), theme.sliderFill)
        drawFill(startX - 2f, (rect.y + 1).toFloat(), 5f, (rect.height - 2).toFloat(), theme.textPrimary)
        drawFill((startX + spanW - 3f).coerceAtMost((rect.right - 6).toFloat()), (rect.y + 1).toFloat(), 5f, (rect.height - 2).toFloat(), theme.accent)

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
        drawBorder(popoverRect, theme.focusRing, theme.focusRingThicknessPx.toFloat())
        for ((label, itemRect) in items) {
            val isSel = (selectedValue == label)
            if (isSel) {
                drawFill(itemRect, theme.tabSelectedBackground)
            }
            drawFill(itemRect.x.toFloat(), (itemRect.bottom - 1).toFloat(), itemRect.width.toFloat(), 1f, theme.border)
            fontRenderer.drawTextCentered(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = clipTextToWidth(fontRenderer, label, (itemRect.width - 16).toFloat(), fontScale),
                centerX = itemRect.centerX.toFloat(),
                centerY = itemRect.centerY.toFloat(),
                scale = fontScale.coerceAtLeast(1),
                r = if (isSel) theme.accent.r else theme.textPrimary.r,
                g = if (isSel) theme.accent.g else theme.textPrimary.g,
                b = if (isSel) theme.accent.b else theme.textPrimary.b,
                a = 1f
            )
        }
    }

    fun renderRowContainer(
        rowRect: Dim2i,
        isFocused: Boolean,
        theme: SettingsTheme
    ) {
        if (rowRect.isEmpty) return
        drawFill(rowRect, ThemeColor(theme.rowBackground.r, theme.rowBackground.g, theme.rowBackground.b, 0.86f))
        drawBorder(
            rect = rowRect,
            color = if (isFocused) theme.focusRing else ThemeColor(theme.border.r, theme.border.g, theme.border.b, 0.55f),
            thickness = if (isFocused) theme.focusRingThicknessPx.toFloat() else 1.5f
        )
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
        val toastW = (frame.width * 0.62f).toInt().coerceIn(300, 660)
        val toastH = 72
        val toastRect = Dim2i(
            x = frame.centerX - toastW / 2,
            y = frame.bottom - toastH - 18,
            width = toastW,
            height = toastH
        )
        drawFill(toastRect, theme.toastBackground)
        drawBorder(toastRect, theme.warning, theme.borderThicknessPx.toFloat())
        fontRenderer.drawTextCentered(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            text = toast.title,
            centerX = toastRect.centerX.toFloat(),
            centerY = (toastRect.y + 22).toFloat(),
            scale = theme.bodyFontScale,
            r = theme.warning.r,
            g = theme.warning.g,
            b = theme.warning.b,
            a = 1f
        )
        fontRenderer.drawTextCentered(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            text = clipTextToWidth(fontRenderer, toast.body, (toastW - 24).toFloat(), 1),
            centerX = toastRect.centerX.toFloat(),
            centerY = (toastRect.y + 48).toFloat(),
            scale = 1,
            r = theme.textPrimary.r,
            g = theme.textPrimary.g,
            b = theme.textPrimary.b,
            a = 1f
        )
    }

    fun renderTabEntry(
        label: String,
        rect: Dim2i,
        isSelected: Boolean,
        isLocked: Boolean,
        isStrikethrough: Boolean,
        isFocused: Boolean,
        theme: SettingsTheme,
        shader: Shader,
        orthoMatrix: FloatArray,
        quadVaoId: Int,
        fontRenderer: BitmapFontRenderer
    ) {
        val bg = if (isSelected) theme.tabSelectedBackground else theme.rowBackground
        drawFill(rect, bg)
        if (isSelected && !isLocked) {
            drawFill(rect.x.toFloat(), rect.y.toFloat(), 4f, rect.height.toFloat(), theme.accent)
        }
        drawBorder(
            rect = rect,
            color = if (isFocused || isSelected) theme.focusRing else theme.border,
            thickness = if (isFocused) theme.focusRingThicknessPx.toFloat() else theme.borderThicknessPx.toFloat()
        )
        val txt = if (isLocked) theme.textDisabled else theme.textPrimary
        fontRenderer.drawTextCentered(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            text = label,
            centerX = rect.centerX.toFloat(),
            centerY = rect.centerY.toFloat(),
            scale = theme.bodyFontScale,
            r = txt.r,
            g = txt.g,
            b = txt.b,
            a = txt.a
        )
        if (isStrikethrough) {
            val lineW = (rect.width * 0.62f).toInt().coerceAtLeast(24)
            val lineRect = Dim2i(rect.centerX - lineW / 2, rect.centerY, lineW, 2)
            drawFill(lineRect, theme.textDisabled)
        }
    }

    companion object {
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
