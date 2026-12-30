package com.nitrous.tessellate.ui.model

import com.nitrous.tessellate.karmi.JsonClass

/**
 * Normalized [0..1] UV rectangle inside UI_gui_widgets.png or UI_gui_inventory.png.
 */
@JsonClass(generateAdapter = true)
data class UiUvRect(
    val u1: Float = 0f,
    val v1: Float = 0f,
    val u2: Float = 1f,
    val v2: Float = 1f
)

/**
 * Hotbar layout & 9-slice border configuration loaded from ui_layout.json.
 */
@JsonClass(generateAdapter = true)
data class HotbarUiLayout(
    val background: UiUvRect = UiUvRect(0.0f, 0.0f, 0.7109375f, 0.0859375f),
    val selection: UiUvRect = UiUvRect(0.0f, 0.0859375f, 0.09375f, 0.1796875f),
    val sliceU: Float = 0.01171875f,
    val sliceV: Float = 0.01171875f
)

/**
 * Button bar 9-slice UV configuration from UI_gui_widgets.png (200x20 bars at y=46, 66, 86).
 */
@JsonClass(generateAdapter = true)
data class ButtonUiLayout(
    val disabled: UiUvRect = UiUvRect(0.0f, 0.1796875f, 0.78125f, 0.2578125f),
    val normal: UiUvRect = UiUvRect(0.0f, 0.2578125f, 0.78125f, 0.3359375f),
    val hovered: UiUvRect = UiUvRect(0.0f, 0.3359375f, 0.78125f, 0.4140625f),
    val sliceU: Float = 0.01171875f,
    val sliceV: Float = 0.01171875f
)

/**
 * Pixel region inside the inventory panel sprite (in texture/panel pixels).
 */
@JsonClass(generateAdapter = true)
data class InventoryPatchSpec(
    val x: Float = 94f,
    val y: Float = 14f,
    val width: Float = 40f,
    val height: Float = 42f
)

/**
 * Grid layout specification for inventory slot grids in texture/panel pixels.
 */
@JsonClass(generateAdapter = true)
data class InventoryGridSpec(
    val startX: Float = 7f,
    val startY: Float = 83f,
    val slotStride: Float = 18f,
    val innerInset: Float = 1f,
    val innerSize: Float = 16f,
    val cols: Int = 9,
    val rows: Int = 3
)

/**
 * Single slot coordinate specification in texture/panel pixels.
 */
@JsonClass(generateAdapter = true)
data class InventorySlotSpec(
    val x: Float = 153f,
    val y: Float = 27f,
    val slotSize: Float = 18f,
    val innerInset: Float = 1f,
    val innerSize: Float = 16f
)

/**
 * Data-driven Inventory GUI layout & UVs mapping `UI_gui_inventory.png` (256x256).
 */
@JsonClass(generateAdapter = true)
data class InventoryUiLayout(
    val panelWidth: Float = 176f,
    val panelHeight: Float = 166f,
    val panel: UiUvRect = UiUvRect(0.0f, 0.0f, 0.6875f, 0.6484375f),
    val slot: UiUvRect = UiUvRect(0.02734375f, 0.32421875f, 0.09765625f, 0.39453125f),
    val panelFill: UiUvRect = UiUvRect(0.546875f, 0.1953125f, 0.65625f, 0.296875f),
    val craftingPatch: InventoryPatchSpec = InventoryPatchSpec(94f, 14f, 40f, 42f),
    val craftingGrid: InventoryGridSpec = InventoryGridSpec(
        startX = 78f, startY = 6f, slotStride = 18f, innerInset = 1f, innerSize = 16f, cols = 3, rows = 3
    ),
    val craftingOutput: InventorySlotSpec = InventorySlotSpec(
        x = 153f, y = 27f, slotSize = 18f, innerInset = 1f, innerSize = 16f
    ),
    val mainInventory: InventoryGridSpec = InventoryGridSpec(
        startX = 7f, startY = 83f, slotStride = 18f, innerInset = 1f, innerSize = 16f, cols = 9, rows = 3
    ),
    val hotbar: InventoryGridSpec = InventoryGridSpec(
        startX = 7f, startY = 141f, slotStride = 18f, innerInset = 1f, innerSize = 16f, cols = 9, rows = 1
    )
)

/**
 * Root data-driven UI definition parsed from ui_layout.json.
 */
@JsonClass(generateAdapter = true)
data class UiLayoutConfig(
    val hotbar: HotbarUiLayout = HotbarUiLayout(),
    val buttons: ButtonUiLayout = ButtonUiLayout(),
    val inventory: InventoryUiLayout = InventoryUiLayout()
)
