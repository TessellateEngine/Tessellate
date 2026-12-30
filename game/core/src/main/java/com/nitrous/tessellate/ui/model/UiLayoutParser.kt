package com.nitrous.tessellate.ui.model

import com.nitrous.tessellate.karmi.Moshi

/**
 * Pure platform-independent JSON parser & sanitizer for [UiLayoutConfig].
 */
object UiLayoutParser {
    private val moshi: Moshi = Moshi.Builder().build()
    private val adapter = moshi.adapter(UiLayoutConfig::class.java)

    fun parseJson(json: String): UiLayoutConfig? {
        return try {
            if (json.isBlank()) return null
            val parsed = adapter.fromJson(json) ?: return null
            sanitize(parsed)
        } catch (_: Exception) {
            null
        }
    }

    private fun sanitize(config: UiLayoutConfig): UiLayoutConfig {
        val hotbarDefaults = HotbarUiLayout()
        val bg = sanitizeRect(config.hotbar.background, hotbarDefaults.background)
        val sel = sanitizeRect(config.hotbar.selection, hotbarDefaults.selection)
        val bgSpanU = (bg.u2 - bg.u1).coerceAtLeast(1e-4f)
        val bgSpanV = (bg.v2 - bg.v1).coerceAtLeast(1e-4f)
        val su = if (config.hotbar.sliceU.isFinite()) config.hotbar.sliceU.coerceIn(0f, bgSpanU * 0.45f) else hotbarDefaults.sliceU
        val sv = if (config.hotbar.sliceV.isFinite()) config.hotbar.sliceV.coerceIn(0f, bgSpanV * 0.45f) else hotbarDefaults.sliceV

        val btnDefaults = ButtonUiLayout()
        val dis = sanitizeRect(config.buttons.disabled, btnDefaults.disabled)
        val norm = sanitizeRect(config.buttons.normal, btnDefaults.normal)
        val hov = sanitizeRect(config.buttons.hovered, btnDefaults.hovered)
        val btnSpanU = (norm.u2 - norm.u1).coerceAtLeast(1e-4f)
        val btnSpanV = (norm.v2 - norm.v1).coerceAtLeast(1e-4f)
        val bsu = if (config.buttons.sliceU.isFinite()) config.buttons.sliceU.coerceIn(0f, btnSpanU * 0.45f) else btnDefaults.sliceU
        val bsv = if (config.buttons.sliceV.isFinite()) config.buttons.sliceV.coerceIn(0f, btnSpanV * 0.45f) else btnDefaults.sliceV

        val invDefaults = InventoryUiLayout()
        val inv = config.inventory
        val panelW = if (inv.panelWidth.isFinite() && inv.panelWidth > 16f) inv.panelWidth else invDefaults.panelWidth
        val panelH = if (inv.panelHeight.isFinite() && inv.panelHeight > 16f) inv.panelHeight else invDefaults.panelHeight
        val sanitizedInv = InventoryUiLayout(
            panelWidth = panelW,
            panelHeight = panelH,
            panel = sanitizeRect(inv.panel, invDefaults.panel),
            slot = sanitizeRect(inv.slot, invDefaults.slot),
            panelFill = sanitizeRect(inv.panelFill, invDefaults.panelFill),
            craftingPatch = InventoryPatchSpec(
                x = if (inv.craftingPatch.x.isFinite()) inv.craftingPatch.x else invDefaults.craftingPatch.x,
                y = if (inv.craftingPatch.y.isFinite()) inv.craftingPatch.y else invDefaults.craftingPatch.y,
                width = if (inv.craftingPatch.width.isFinite() && inv.craftingPatch.width >= 0f) inv.craftingPatch.width else invDefaults.craftingPatch.width,
                height = if (inv.craftingPatch.height.isFinite() && inv.craftingPatch.height >= 0f) inv.craftingPatch.height else invDefaults.craftingPatch.height
            ),
            craftingGrid = sanitizeGrid(inv.craftingGrid, invDefaults.craftingGrid),
            craftingOutput = InventorySlotSpec(
                x = if (inv.craftingOutput.x.isFinite()) inv.craftingOutput.x else invDefaults.craftingOutput.x,
                y = if (inv.craftingOutput.y.isFinite()) inv.craftingOutput.y else invDefaults.craftingOutput.y,
                slotSize = if (inv.craftingOutput.slotSize.isFinite() && inv.craftingOutput.slotSize > 2f) inv.craftingOutput.slotSize else invDefaults.craftingOutput.slotSize,
                innerInset = if (inv.craftingOutput.innerInset.isFinite() && inv.craftingOutput.innerInset >= 0f) inv.craftingOutput.innerInset else invDefaults.craftingOutput.innerInset,
                innerSize = if (inv.craftingOutput.innerSize.isFinite() && inv.craftingOutput.innerSize > 2f) inv.craftingOutput.innerSize else invDefaults.craftingOutput.innerSize
            ),
            mainInventory = sanitizeGrid(inv.mainInventory, invDefaults.mainInventory),
            hotbar = sanitizeGrid(inv.hotbar, invDefaults.hotbar)
        )

        return UiLayoutConfig(
            hotbar = HotbarUiLayout(
                background = bg,
                selection = sel,
                sliceU = su,
                sliceV = sv
            ),
            buttons = ButtonUiLayout(
                disabled = dis,
                normal = norm,
                hovered = hov,
                sliceU = bsu,
                sliceV = bsv
            ),
            inventory = sanitizedInv
        )
    }

    private fun sanitizeGrid(grid: InventoryGridSpec, fallback: InventoryGridSpec): InventoryGridSpec {
        return InventoryGridSpec(
            startX = if (grid.startX.isFinite()) grid.startX else fallback.startX,
            startY = if (grid.startY.isFinite()) grid.startY else fallback.startY,
            slotStride = if (grid.slotStride.isFinite() && grid.slotStride > 2f) grid.slotStride else fallback.slotStride,
            innerInset = if (grid.innerInset.isFinite() && grid.innerInset >= 0f) grid.innerInset else fallback.innerInset,
            innerSize = if (grid.innerSize.isFinite() && grid.innerSize > 2f) grid.innerSize else fallback.innerSize,
            cols = grid.cols.coerceIn(1, 18),
            rows = grid.rows.coerceIn(1, 9)
        )
    }

    private fun sanitizeRect(rect: UiUvRect, fallback: UiUvRect): UiUvRect {
        if (!rect.u1.isFinite() || !rect.v1.isFinite() || !rect.u2.isFinite() || !rect.v2.isFinite()) {
            return fallback
        }
        val u1 = rect.u1.coerceIn(0f, 1f)
        val v1 = rect.v1.coerceIn(0f, 1f)
        val u2 = rect.u2.coerceIn(0f, 1f)
        val v2 = rect.v2.coerceIn(0f, 1f)
        return if (u2 > u1 && v2 > v1) UiUvRect(u1, v1, u2, v2) else fallback
    }
}
