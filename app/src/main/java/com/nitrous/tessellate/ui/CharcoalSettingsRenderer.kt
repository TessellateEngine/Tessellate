package com.nitrous.tessellate.ui

import com.nitrous.tessellate.graphics.Shader
import com.nitrous.tessellate.settings.ui.Dim2i
import com.nitrous.tessellate.settings.ui.SettingsTheme
import com.nitrous.tessellate.settings.ui.SettingsToast
import com.nitrous.tessellate.settings.ui.SettingsUiSnapshot
import com.nitrous.tessellate.settings.ui.ThemeColor

/**
 * Pure charcoal-themed RSO-style quad renderer running on Tesselate's GLES 3.2 UI pipeline.
 * Never reuses Tesselate's green UI textures (TDD-034.5 §5).
 */
class CharcoalSettingsRenderer(
    private val drawSolidQuad: (x: Float, y: Float, w: Float, h: Float, r: Float, g: Float, b: Float, a: Float) -> Unit,
    private val drawRectOutline: (x: Float, y: Float, w: Float, h: Float, thickness: Float, r: Float, g: Float, b: Float, a: Float) -> Unit
) {
    fun drawFill(rect: Dim2i, color: ThemeColor) {
        if (rect.isEmpty) return
        drawSolidQuad(rect.x.toFloat(), rect.y.toFloat(), rect.width.toFloat(), rect.height.toFloat(), color.r, color.g, color.b, color.a)
    }

    fun drawBorder(rect: Dim2i, color: ThemeColor, thickness: Float) {
        if (rect.isEmpty) return
        drawRectOutline(rect.x.toFloat(), rect.y.toFloat(), rect.width.toFloat(), rect.height.toFloat(), thickness, color.r, color.g, color.b, color.a)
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
        // Full frame charcoal backdrop (no green textures)
        drawFill(p.frame, theme.frameBackground)
        drawBorder(p.frame, theme.border, theme.borderThicknessPx.toFloat())

        // Left tab rail or collapsed selector bar
        if (!p.isRailCollapsed) {
            drawFill(p.railRect, theme.railBackground)
            drawBorder(p.railRect, theme.border, theme.borderThicknessPx.toFloat())

            // Independent rail scrollbar
            if (snapshot.railScrollbarVisible) {
                val track = Dim2i(
                    x = p.railRect.right - 8,
                    y = p.railRect.y,
                    width = 8,
                    height = p.railRect.height
                )
                drawFill(track, theme.scrollbarTrack)
                val thumb = Dim2i(track.x, track.y + snapshot.railThumbTop, track.width, snapshot.railThumbHeight)
                drawFill(thumb, theme.scrollbarThumb)
            }
        } else {
            drawFill(p.collapsedRailSelectorRect, theme.tabSelectedBackground)
            drawBorder(p.collapsedRailSelectorRect, theme.border, theme.borderThicknessPx.toFloat())
            fontRenderer.drawTextCentered(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = "Tab: ${snapshot.activeTab.displayName} v",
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

        // Independent page scrollbar
        if (snapshot.pageScrollbarVisible) {
            val track = Dim2i(
                x = p.pageRect.right - 8,
                y = p.pageRect.y,
                width = 8,
                height = p.pageRect.height
            )
            drawFill(track, theme.scrollbarTrack)
            val thumb = Dim2i(track.x, track.y + snapshot.pageThumbTop, track.width, snapshot.pageThumbHeight)
            drawFill(thumb, theme.scrollbarThumb)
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
        val toastW = (frame.width * 0.52f).toInt().coerceIn(260, 560)
        val toastH = 68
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
            text = toast.body.take(64),
            centerX = toastRect.centerX.toFloat(),
            centerY = (toastRect.y + 46).toFloat(),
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
        drawBorder(
            rect = rect,
            color = if (isFocused) theme.focusRing else theme.border,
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
}
