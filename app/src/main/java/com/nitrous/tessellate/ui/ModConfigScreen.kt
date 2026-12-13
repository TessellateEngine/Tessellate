package com.nitrous.tessellate.ui

import android.content.Context
import android.graphics.RectF
import android.view.MotionEvent
import com.nitrous.tessellate.core.AppState
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.graphics.Shader
import com.nitrous.tessellate.modding.LoadedMod
import com.nitrous.tessellate.modding.ModConfigEntry
import com.nitrous.tessellate.modding.ModConfigStore
import com.nitrous.tessellate.modding.ModConfigValueType
import kotlin.math.roundToInt

enum class ModConfigControlKind {
    TOGGLE,
    SLIDER,
    TEXT_FIELD
}

data class ModConfigRowSnapshot(
    val entry: ModConfigEntry,
    val controlKind: ModConfigControlKind,
    val rowRect: RectF,
    val toggleButton: UiButton? = null,
    val minusButton: UiButton? = null,
    val plusButton: UiButton? = null,
    val sliderTrackRect: RectF = RectF(),
    val sliderFraction: Float = 0f,
    val sliderDisplayText: String = "",
    val inputRect: RectF = RectF(),
    val inputButton: UiButton? = null,
    val textValue: String = "",
    val isFocused: Boolean = false,
    val cursorPos: Int = 0
)

data class ModConfigRenderSnapshot(
    val modName: String,
    val headerTitle: String,
    val titleCenterX: Float,
    val titleCenterY: Float,
    val titleScale: Int,
    val buttonFontScale: Int,
    val panelRect: RectF,
    val rows: List<ModConfigRowSnapshot>,
    val scrollUpButton: UiButton?,
    val scrollDownButton: UiButton?,
    val activeInputKey: String?,
    val activeInputRect: RectF,
    val activeInputText: String,
    val activeInputIsNumeric: Boolean,
    val statusBannerText: String?,
    val saveButton: UiButton,
    val backButton: UiButton,
    val interactiveButtons: List<UiButton>
)

/**
 * Dynamic Mod Configuration screen generated from a mod's `config.json`:
 * - Boolean -> Toggle switch
 * - Float / Int with `min` & `max` -> Slider (`-` / track / `+`)
 * - Float / Int without bounds, or String -> Text field
 */
class ModConfigScreen(
    private val context: Context,
    private val engine: TessellateEngine
) {
    private val layoutLock = Any()

    val saveButton = UiButton(MenuButtonId.MOD_CONFIG_SAVE, "Save", enabled = true)
    val backButton = UiButton(MenuButtonId.MOD_CONFIG_BACK, "Back", enabled = true)
    private val scrollUpButton = UiButton(MenuButtonId.MOD_CONFIG_DYNAMIC, "^", actionKey = "scroll_up")
    private val scrollDownButton = UiButton(MenuButtonId.MOD_CONFIG_DYNAMIC, "v", actionKey = "scroll_down")

    @Volatile
    var activeMod: LoadedMod? = null
        private set

    @Volatile
    var useNativeTextInputs: Boolean = false

    @Volatile
    var activeInputKey: String? = null
        private set

    @Volatile
    var activeCursorIndex: Int = 0

    @Volatile
    var statusBannerText: String? = null
        private set

    private var entries: MutableList<ModConfigEntry> = mutableListOf()
    private val textBuffers = LinkedHashMap<String, String>()
    private var draggingSliderKey: String? = null
    private var surfaceWidth: Int = 1920
    private var surfaceHeight: Int = 1080
    private var scrollOffsetRows: Int = 0
    private var maxVisibleRows: Int = 5

    @Volatile
    var currentSnapshot = ModConfigRenderSnapshot(
        modName = "",
        headerTitle = "MOD CONFIG",
        titleCenterX = 960f,
        titleCenterY = 56f,
        titleScale = 3,
        buttonFontScale = 2,
        panelRect = RectF(),
        rows = emptyList(),
        scrollUpButton = null,
        scrollDownButton = null,
        activeInputKey = null,
        activeInputRect = RectF(),
        activeInputText = "",
        activeInputIsNumeric = false,
        statusBannerText = null,
        saveButton = saveButton.copyForSnapshot(),
        backButton = backButton.copyForSnapshot(),
        interactiveButtons = emptyList()
    )
        private set

    fun openForMod(mod: LoadedMod) {
        synchronized(layoutLock) {
            activeMod = mod
            entries = ModConfigStore.loadMergedConfig(context, mod).toMutableList()
            textBuffers.clear()
            for (e in entries) {
                textBuffers[e.key] = e.formatValue()
            }
            activeInputKey = null
            activeCursorIndex = 0
            draggingSliderKey = null
            scrollOffsetRows = 0
            statusBannerText = null
            rebuildLayoutLocked()
        }
        engine.onModConfigInputFocusChanged?.invoke(null)
    }

    fun getEntries(): List<ModConfigEntry> = synchronized(layoutLock) { entries.toList() }

    fun getEntry(key: String): ModConfigEntry? = synchronized(layoutLock) { entries.firstOrNull { it.key == key } }

    fun getInteractiveButtons(): List<UiButton> = currentSnapshot.interactiveButtons

    fun onSurfaceChanged(width: Int, height: Int) {
        synchronized(layoutLock) {
            surfaceWidth = width.coerceAtLeast(1)
            surfaceHeight = height.coerceAtLeast(1)
            rebuildLayoutLocked()
        }
    }

    fun clearHoverStates() {
        synchronized(layoutLock) {
            currentSnapshot.interactiveButtons.forEach { it.isHovered = false }
            saveButton.isHovered = false
            backButton.isHovered = false
            scrollUpButton.isHovered = false
            scrollDownButton.isHovered = false
            draggingSliderKey = null
        }
    }

    fun clearFocusedInput() {
        val hadFocus: Boolean
        synchronized(layoutLock) {
            hadFocus = activeInputKey != null
            activeInputKey = null
            activeCursorIndex = 0
            rebuildLayoutLocked()
        }
        if (hadFocus) {
            engine.onModConfigInputFocusChanged?.invoke(null)
        }
    }

    fun setTextFieldValue(key: String, newText: String, cursorPos: Int = newText.length, persistNow: Boolean = true) {
        synchronized(layoutLock) {
            val idx = entries.indexOfFirst { it.key == key }
            if (idx < 0) return
            val entry = entries[idx]
            textBuffers[key] = newText
            activeCursorIndex = cursorPos.coerceIn(0, newText.length)
            val parsed: Any? = when (entry.type) {
                ModConfigValueType.STRING -> newText
                ModConfigValueType.INT -> newText.trim().toIntOrNull()
                ModConfigValueType.FLOAT -> newText.trim().toDoubleOrNull()?.takeIf { it.isFinite() }
                ModConfigValueType.BOOLEAN -> null
            }
            if (parsed != null) {
                val coerced = ModConfigStore.coerceValue(entry, parsed)
                entries[idx] = entry.copy(value = coerced)
                if (persistNow) {
                    activeMod?.let { ModConfigStore.saveConfig(context, it, entries) }
                }
            }
            rebuildLayoutLocked()
        }
    }

    fun saveCurrentConfig(): Boolean {
        return synchronized(layoutLock) {
            val mod = activeMod ?: return false
            // Commit any active numeric buffers cleanly
            for (i in entries.indices) {
                val e = entries[i]
                if (!e.hasRange && (e.type == ModConfigValueType.INT || e.type == ModConfigValueType.FLOAT || e.type == ModConfigValueType.STRING)) {
                    val buf = textBuffers[e.key] ?: continue
                    val coerced = ModConfigStore.coerceValue(e, buf)
                    entries[i] = e.copy(value = coerced)
                    textBuffers[e.key] = entries[i].formatValue()
                }
            }
            val ok = ModConfigStore.saveConfig(context, mod, entries)
            statusBannerText = if (ok) "Saved config for ${mod.manifest.name}." else "Failed saving config."
            rebuildLayoutLocked()
            ok
        }
    }

    private fun rebuildLayoutLocked() {
        val w = surfaceWidth.toFloat().coerceAtLeast(1f)
        val h = surfaceHeight.toFloat().coerceAtLeast(1f)

        val titleScale = if (h >= 780f && w >= 1200f) 4 else 3
        val buttonFontScale = 2
        val titleCenterX = w * 0.5f
        val titleCenterY = (h * 0.075f).coerceAtLeast(34f)

        val modName = activeMod?.manifest?.name.orEmpty()
        val headerTitle = if (modName.isNotBlank()) "CONFIG: $modName" else "MOD CONFIG"

        val footerHeight = (h * 0.085f).coerceIn(48f, 60f)
        val footerBottom = h - 18f
        val footerTop = footerBottom - footerHeight
        val hasBanner = !statusBannerText.isNullOrBlank()
        val bannerReserve = if (hasBanner) 36f else 0f

        val panelWidth = (w * 0.78f).coerceIn(480f, 1000f)
        val panelLeft = (w - panelWidth) * 0.5f
        val panelTop = (titleCenterY + 38f).coerceAtLeast(70f)
        val panelBottom = (footerTop - bannerReserve - 14f).coerceAtLeast(panelTop + 120f)
        val panelRect = RectF(panelLeft, panelTop, panelLeft + panelWidth, panelBottom)

        val pad = 16f
        val rowHeight = 56f
        val rowGap = 12f
        val stride = rowHeight + rowGap
        val listTop = panelTop + pad
        val listBottom = panelBottom - pad
        maxVisibleRows = (((listBottom - listTop) + rowGap) / stride).toInt().coerceIn(1, 8)

        val maxScroll = (entries.size - maxVisibleRows).coerceAtLeast(0)
        scrollOffsetRows = scrollOffsetRows.coerceIn(0, maxScroll)

        val hasScrollbar = entries.size > maxVisibleRows
        val scrollReserve = if (hasScrollbar) 58f else 0f
        val rowLeft = panelLeft + pad
        val rowRight = panelRect.right - pad - scrollReserve
        val rowWidth = (rowRight - rowLeft).coerceAtLeast(320f)
        val controlW = (rowWidth * 0.46f).coerceIn(210f, 420f)
        val controlLeft = rowRight - controlW

        val visibleEntries = entries.drop(scrollOffsetRows).take(maxVisibleRows)
        val rowSnapshots = mutableListOf<ModConfigRowSnapshot>()
        val interactive = mutableListOf<UiButton>()

        var focusedInputRect = RectF()
        var focusedInputText = ""
        var focusedInputIsNumeric = false

        for ((idx, entry) in visibleEntries.withIndex()) {
            val rTop = listTop + idx * stride
            val rBottom = rTop + rowHeight
            val rowRect = RectF(rowLeft, rTop, rowRight, rBottom)

            when {
                entry.type == ModConfigValueType.BOOLEAN -> {
                    val toggleBtn = UiButton(
                        id = MenuButtonId.MOD_CONFIG_DYNAMIC,
                        label = entry.formatValue(),
                        enabled = true,
                        actionKey = "toggle:${entry.key}"
                    ).apply {
                        rect.set(controlLeft, rTop, rowRight, rBottom)
                    }
                    interactive.add(toggleBtn)
                    rowSnapshots.add(
                        ModConfigRowSnapshot(
                            entry = entry,
                            controlKind = ModConfigControlKind.TOGGLE,
                            rowRect = rowRect,
                            toggleButton = toggleBtn
                        )
                    )
                }

                entry.hasRange -> {
                    val stepSize = rowHeight.coerceAtLeast(48f)
                    val gap = 8f
                    val trackWidth = (controlW - stepSize * 2f - gap * 2f).coerceAtLeast(96f)
                    val minusBtn = UiButton(
                        id = MenuButtonId.MOD_CONFIG_DYNAMIC,
                        label = "-",
                        enabled = true,
                        actionKey = "slider_minus:${entry.key}"
                    ).apply {
                        rect.set(controlLeft, rTop, controlLeft + stepSize, rBottom)
                    }
                    val trackRect = RectF(controlLeft + stepSize + gap, rTop, controlLeft + stepSize + gap + trackWidth, rBottom)
                    val plusBtn = UiButton(
                        id = MenuButtonId.MOD_CONFIG_DYNAMIC,
                        label = "+",
                        enabled = true,
                        actionKey = "slider_plus:${entry.key}"
                    ).apply {
                        rect.set(trackRect.right + gap, rTop, trackRect.right + gap + stepSize, rBottom)
                    }
                    val min = entry.min!!
                    val max = entry.max!!
                    val cur = (entry.value as? Number)?.toDouble() ?: min
                    val fraction = ((cur - min) / (max - min).coerceAtLeast(1e-5)).toFloat().coerceIn(0f, 1f)
                    interactive.add(minusBtn)
                    interactive.add(plusBtn)
                    rowSnapshots.add(
                        ModConfigRowSnapshot(
                            entry = entry,
                            controlKind = ModConfigControlKind.SLIDER,
                            rowRect = rowRect,
                            minusButton = minusBtn,
                            plusButton = plusBtn,
                            sliderTrackRect = trackRect,
                            sliderFraction = fraction,
                            sliderDisplayText = entry.formatValue()
                        )
                    )
                }

                else -> {
                    val textVal = textBuffers[entry.key] ?: entry.formatValue()
                    val isFocused = (activeInputKey == entry.key)
                    val inputRect = RectF(controlLeft, rTop, rowRight, rBottom)
                    val inputBtn = UiButton(
                        id = MenuButtonId.MOD_CONFIG_DYNAMIC,
                        label = "",
                        enabled = true,
                        actionKey = "focus:${entry.key}"
                    ).apply {
                        rect.set(inputRect)
                    }
                    interactive.add(inputBtn)
                    if (isFocused) {
                        focusedInputRect.set(inputRect)
                        focusedInputText = textVal
                        focusedInputIsNumeric = (entry.type == ModConfigValueType.INT || entry.type == ModConfigValueType.FLOAT)
                    }
                    rowSnapshots.add(
                        ModConfigRowSnapshot(
                            entry = entry,
                            controlKind = ModConfigControlKind.TEXT_FIELD,
                            rowRect = rowRect,
                            inputRect = inputRect,
                            inputButton = inputBtn,
                            textValue = textVal,
                            isFocused = isFocused,
                            cursorPos = if (isFocused) activeCursorIndex.coerceIn(0, textVal.length) else textVal.length
                        )
                    )
                }
            }
        }

        var scrollUpSnap: UiButton? = null
        var scrollDownSnap: UiButton? = null
        if (hasScrollbar) {
            val scrollLeft = rowRight + 10f
            val scrollSize = 48f
            scrollUpButton.enabled = scrollOffsetRows > 0
            scrollUpButton.rect.set(scrollLeft, listTop, scrollLeft + scrollSize, listTop + scrollSize)
            scrollDownButton.enabled = scrollOffsetRows < maxScroll
            scrollDownButton.rect.set(scrollLeft, listBottom - scrollSize, scrollLeft + scrollSize, listBottom)
            scrollUpSnap = scrollUpButton.copyForSnapshot().apply { isHovered = false }
            scrollDownSnap = scrollDownButton.copyForSnapshot().apply { isHovered = false }
            interactive.add(scrollUpSnap)
            interactive.add(scrollDownSnap)
        } else {
            scrollUpButton.rect.setEmpty()
            scrollDownButton.rect.setEmpty()
        }

        val btnGap = 20f
        val btnW = (panelWidth * 0.28f).coerceIn(170f, 260f)
        val totalBtnW = btnW * 2f + btnGap
        val startX = (w - totalBtnW) * 0.5f
        saveButton.rect.set(startX, footerTop, startX + btnW, footerBottom)
        backButton.rect.set(saveButton.rect.right + btnGap, footerTop, saveButton.rect.right + btnGap + btnW, footerBottom)

        val saveSnap = saveButton.copyForSnapshot().apply { isHovered = false }
        val backSnap = backButton.copyForSnapshot().apply { isHovered = false }
        interactive.add(saveSnap)
        interactive.add(backSnap)

        currentSnapshot = ModConfigRenderSnapshot(
            modName = modName,
            headerTitle = headerTitle,
            titleCenterX = titleCenterX,
            titleCenterY = titleCenterY,
            titleScale = titleScale,
            buttonFontScale = buttonFontScale,
            panelRect = panelRect,
            rows = rowSnapshots,
            scrollUpButton = scrollUpSnap,
            scrollDownButton = scrollDownSnap,
            activeInputKey = activeInputKey,
            activeInputRect = focusedInputRect,
            activeInputText = focusedInputText,
            activeInputIsNumeric = focusedInputIsNumeric,
            statusBannerText = statusBannerText,
            saveButton = saveSnap,
            backButton = backSnap,
            interactiveButtons = interactive.toList()
        )
    }

    fun handleButtonClick(button: UiButton): Boolean {
        return when (button.id) {
            MenuButtonId.MOD_CONFIG_SAVE,
            MenuButtonId.MOD_CONFIG_BACK -> handleButtonClick(button.id)
            MenuButtonId.MOD_CONFIG_DYNAMIC -> {
                val key = button.actionKey ?: return false
                handleDynamicAction(key)
            }
            else -> false
        }
    }

    fun handleButtonClick(id: MenuButtonId): Boolean {
        return when (id) {
            MenuButtonId.MOD_CONFIG_SAVE -> {
                saveCurrentConfig()
                true
            }
            MenuButtonId.MOD_CONFIG_BACK -> {
                clearFocusedInput()
                engine.navigateBackFromModConfig()
                true
            }
            else -> false
        }
    }

    private fun handleDynamicAction(actionKey: String): Boolean {
        return when {
            actionKey == "scroll_up" -> {
                synchronized(layoutLock) {
                    scrollOffsetRows = (scrollOffsetRows - 1).coerceAtLeast(0)
                    rebuildLayoutLocked()
                }
                true
            }
            actionKey == "scroll_down" -> {
                synchronized(layoutLock) {
                    scrollOffsetRows++
                    rebuildLayoutLocked()
                }
                true
            }
            actionKey.startsWith("toggle:") -> {
                val key = actionKey.removePrefix("toggle:")
                synchronized(layoutLock) {
                    val idx = entries.indexOfFirst { it.key == key }
                    if (idx < 0) return false
                    val entry = entries[idx]
                    val nextVal = !((entry.value as? Boolean) ?: false)
                    entries[idx] = entry.copy(value = nextVal)
                    activeMod?.let { ModConfigStore.saveConfig(context, it, entries) }
                    statusBannerText = null
                    rebuildLayoutLocked()
                }
                true
            }
            actionKey.startsWith("slider_minus:") -> {
                stepSlider(actionKey.removePrefix("slider_minus:"), -1)
                true
            }
            actionKey.startsWith("slider_plus:") -> {
                stepSlider(actionKey.removePrefix("slider_plus:"), +1)
                true
            }
            actionKey.startsWith("focus:") -> {
                val key = actionKey.removePrefix("focus:")
                synchronized(layoutLock) {
                    activeInputKey = key
                    val txt = textBuffers[key] ?: ""
                    activeCursorIndex = txt.length
                    statusBannerText = null
                    rebuildLayoutLocked()
                }
                engine.onModConfigInputFocusChanged?.invoke(key)
                true
            }
            else -> false
        }
    }

    private fun stepSlider(key: String, direction: Int) {
        synchronized(layoutLock) {
            val idx = entries.indexOfFirst { it.key == key }
            if (idx < 0) return
            val entry = entries[idx]
            if (!entry.hasRange) return
            val min = entry.min!!
            val max = entry.max!!
            val step = entry.step ?: if (entry.type == ModConfigValueType.INT) {
                1.0
            } else {
                ((max - min) / 10.0).coerceAtLeast(0.01)
            }
            val current = (entry.value as? Number)?.toDouble() ?: min
            val rawNext = (current + direction * step).coerceIn(min, max)
            val typedNext: Any = if (entry.type == ModConfigValueType.INT) {
                rawNext.roundToInt().coerceIn(min.toInt(), max.toInt())
            } else {
                rawNext
            }
            entries[idx] = entry.copy(value = typedNext)
            activeMod?.let { ModConfigStore.saveConfig(context, it, entries) }
            statusBannerText = null
            rebuildLayoutLocked()
        }
    }

    fun handleSliderTouch(x: Float, y: Float, actionMasked: Int): Boolean {
        return when (actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val target = synchronized(layoutLock) {
                    val hitRow = currentSnapshot.rows.firstOrNull {
                        it.controlKind == ModConfigControlKind.SLIDER &&
                            !it.sliderTrackRect.isEmpty &&
                            it.sliderTrackRect.contains(x, y)
                    } ?: return@synchronized null
                    draggingSliderKey = hitRow.entry.key
                    hitRow.entry.key to RectF(hitRow.sliderTrackRect)
                } ?: return false
                applySliderDrag(target.first, target.second, x)
                true
            }
            MotionEvent.ACTION_MOVE -> {
                val target = synchronized(layoutLock) {
                    val activeKey = draggingSliderKey ?: return@synchronized null
                    val hitRow = currentSnapshot.rows.firstOrNull { it.entry.key == activeKey }
                        ?: return@synchronized null
                    activeKey to RectF(hitRow.sliderTrackRect)
                } ?: return false
                applySliderDrag(target.first, target.second, x)
                true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                synchronized(layoutLock) {
                    val wasDragging = draggingSliderKey != null
                    draggingSliderKey = null
                    wasDragging
                }
            }
            else -> false
        }
    }

    private fun applySliderDrag(key: String, rect: RectF, x: Float) {
        if (rect.width() <= 0f) return
        val fraction = ((x - rect.left) / rect.width()).coerceIn(0f, 1f)
        synchronized(layoutLock) {
            val idx = entries.indexOfFirst { it.key == key }
            if (idx < 0) return
            val entry = entries[idx]
            if (!entry.hasRange) return
            val min = entry.min!!
            val max = entry.max!!
            val raw = min + fraction * (max - min)
            val typedNext: Any = if (entry.type == ModConfigValueType.INT) {
                raw.roundToInt().coerceIn(min.toInt(), max.toInt())
            } else {
                raw
            }
            entries[idx] = entry.copy(value = typedNext)
            activeMod?.let { ModConfigStore.saveConfig(context, it, entries) }
            rebuildLayoutLocked()
        }
    }

    fun render(
        shader: Shader,
        orthoMatrix: FloatArray,
        quadVaoId: Int,
        fontRenderer: BitmapFontRenderer,
        drawButtonFn: (UiButton, Int) -> Unit,
        drawPanelFn: (RectF) -> Unit,
        drawSliderTrackFn: (RectF, Float) -> Unit,
        drawInputBoxFn: (RectF, String, String, Boolean, Int) -> Unit
    ) {
        val snap = currentSnapshot
        val bScale = snap.buttonFontScale

        fontRenderer.drawTextCentered(
            shader = shader,
            orthoMatrix = orthoMatrix,
            quadVaoId = quadVaoId,
            text = snap.headerTitle,
            centerX = snap.titleCenterX,
            centerY = snap.titleCenterY,
            scale = snap.titleScale,
            r = 0.96f, g = 0.98f, b = 0.96f, a = 1f,
            shadow = true
        )

        drawPanelFn(snap.panelRect)

        if (snap.rows.isEmpty()) {
            fontRenderer.drawTextCentered(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = "No configurable entries in config.json.",
                centerX = snap.panelRect.centerX(),
                centerY = snap.panelRect.centerY(),
                scale = bScale,
                r = 0.72f, g = 0.78f, b = 0.75f, a = 1f,
                shadow = true
            )
        } else {
            val labelH = fontRenderer.measureHeight(bScale)
            for (row in snap.rows) {
                val maxLabelW = ((row.toggleButton?.rect?.left
                    ?: row.minusButton?.rect?.left
                    ?: row.inputRect.left) - row.rowRect.left - 16f).coerceAtLeast(80f)
                val labelStr = truncateToWidth(row.entry.label, maxLabelW, bScale, fontRenderer)
                fontRenderer.drawText(
                    shader = shader,
                    orthoMatrix = orthoMatrix,
                    quadVaoId = quadVaoId,
                    text = labelStr,
                    x = row.rowRect.left + 6f,
                    y = row.rowRect.centerY() - labelH * 0.5f,
                    scale = bScale,
                    r = 0.94f, g = 0.96f, b = 0.95f, a = 1f,
                    shadow = true
                )

                when (row.controlKind) {
                    ModConfigControlKind.TOGGLE -> {
                        row.toggleButton?.let { drawButtonFn(it, bScale) }
                    }
                    ModConfigControlKind.SLIDER -> {
                        row.minusButton?.let { drawButtonFn(it, bScale) }
                        drawSliderTrackFn(row.sliderTrackRect, row.sliderFraction)
                        fontRenderer.drawTextCentered(
                            shader = shader,
                            orthoMatrix = orthoMatrix,
                            quadVaoId = quadVaoId,
                            text = row.sliderDisplayText,
                            centerX = row.sliderTrackRect.centerX(),
                            centerY = row.sliderTrackRect.centerY(),
                            scale = bScale,
                            r = 1f, g = 1f, b = 1f, a = 1f
                        )
                        row.plusButton?.let { drawButtonFn(it, bScale) }
                    }
                    ModConfigControlKind.TEXT_FIELD -> {
                        drawInputBoxFn(
                            row.inputRect,
                            row.textValue,
                            "Enter value",
                            row.isFocused,
                            row.cursorPos
                        )
                    }
                }
            }
        }

        snap.scrollUpButton?.let { if (!it.rect.isEmpty) drawButtonFn(it, bScale) }
        snap.scrollDownButton?.let { if (!it.rect.isEmpty) drawButtonFn(it, bScale) }

        snap.statusBannerText?.takeIf { it.isNotBlank() }?.let { msg ->
            fontRenderer.drawTextCentered(
                shader = shader,
                orthoMatrix = orthoMatrix,
                quadVaoId = quadVaoId,
                text = msg,
                centerX = snap.titleCenterX,
                centerY = snap.saveButton.rect.top - 18f,
                scale = bScale,
                r = 0.58f, g = 0.94f, b = 0.68f, a = 1f,
                shadow = true
            )
        }

        drawButtonFn(snap.saveButton, bScale)
        drawButtonFn(snap.backButton, bScale)
    }

    private fun truncateToWidth(
        text: String,
        maxWidthPx: Float,
        scale: Int,
        fontRenderer: BitmapFontRenderer
    ): String {
        if (fontRenderer.measureWidth(text, scale) <= maxWidthPx) return text
        val ellipsis = "..."
        val ellipsisW = fontRenderer.measureWidth(ellipsis, scale)
        var end = text.length
        while (end > 0 && fontRenderer.measureWidth(text.substring(0, end), scale) + ellipsisW > maxWidthPx) {
            end--
        }
        return if (end <= 0) ellipsis else text.substring(0, end) + ellipsis
    }
}
