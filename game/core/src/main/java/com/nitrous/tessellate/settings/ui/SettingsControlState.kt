package com.nitrous.tessellate.settings.ui

import com.nitrous.tessellate.settings.SettingControlType
import com.nitrous.tessellate.settings.SettingDefinition
import kotlin.math.roundToInt

/**
 * Slider interaction semantics (TDD-034.5.1 §5.1).
 * - Clamps to `[min, max]` on drag and text entry.
 * - Snaps to `step` when defined.
 * - Rejects malformed text without silent clamping (reverts to previous value).
 * - Fires `onCommit` only on drag-end / text-confirm unless `continuousChange` is enabled.
 */
class SliderControlState(
    val min: Double,
    val max: Double,
    val step: Double? = null,
    val precision: Int = 1,
    val continuousChange: Boolean = false,
    initialValue: Double,
    private val onCommit: ((Double) -> Unit)? = null
) {
    var value: Double = snapAndClamp(initialValue)
        private set

    var previewValue: Double = value
        private set

    var isDragging: Boolean = false
        private set

    var lastError: String? = null
        private set

    fun fraction(): Float {
        val span = (max - min).coerceAtLeast(1e-9)
        return ((previewValue - min) / span).toFloat().coerceIn(0f, 1f)
    }

    fun formatValue(v: Double = previewValue): String {
        val safePrecision = precision.coerceIn(0, 6)
        return if (safePrecision == 0) {
            v.roundToInt().toString()
        } else {
            String.format("%.${safePrecision}f", v)
        }
    }

    fun beginDrag(fraction: Float) {
        isDragging = true
        lastError = null
        updateDrag(fraction)
    }

    fun updateDrag(fraction: Float) {
        val raw = min + fraction.coerceIn(0f, 1f) * (max - min)
        previewValue = snapAndClamp(raw)
        if (continuousChange) {
            value = previewValue
            onCommit?.invoke(value)
        }
    }

    fun endDrag(): Double {
        isDragging = false
        value = previewValue
        onCommit?.invoke(value)
        return value
    }

    /**
     * Commits numeric text entry. Returns `true` if valid; otherwise rejects and preserves [value].
     */
    fun commitTextInput(rawText: String?): Boolean {
        val parsed = rawText?.trim()?.toDoubleOrNull()
        if (parsed == null || !parsed.isFinite()) {
            lastError = "Invalid number; reverted to ${formatValue(value)}."
            previewValue = value
            return false
        }
        lastError = null
        val clamped = snapAndClamp(parsed)
        value = clamped
        previewValue = clamped
        onCommit?.invoke(value)
        return true
    }

    private fun snapAndClamp(raw: Double): Double {
        val safe = if (raw.isFinite()) raw else min
        val snapped = if (step != null && step > 0.0) {
            min + (((safe - min) / step).roundToInt() * step)
        } else {
            safe
        }
        return snapped.coerceIn(min, max)
    }
}

/**
 * Dual-handle Variance interaction semantics (TDD-034.5.1 §5.2).
 * Crossing policy: **stop at the other handle** (`minHandle <= maxHandle`).
 */
class VarianceControlState(
    val min: Double,
    val max: Double,
    val step: Double? = null,
    val precision: Int = 1,
    initialMin: Double,
    initialMax: Double,
    private val onCommit: ((Double, Double) -> Unit)? = null
) {
    var minValue: Double = snapAndClamp(initialMin)
        private set
    var maxValue: Double = snapAndClamp(initialMax).coerceAtLeast(minValue)
        private set

    var previewMin: Double = minValue
        private set
    var previewMax: Double = maxValue
        private set

    var lastError: String? = null
        private set

    fun dragMinToFraction(fraction: Float) {
        val raw = min + fraction.coerceIn(0f, 1f) * (max - min)
        previewMin = snapAndClamp(raw).coerceAtMost(previewMax)
    }

    fun dragMaxToFraction(fraction: Float) {
        val raw = min + fraction.coerceIn(0f, 1f) * (max - min)
        previewMax = snapAndClamp(raw).coerceAtLeast(previewMin)
    }

    fun commitDrag(): Pair<Double, Double> {
        minValue = previewMin
        maxValue = previewMax
        onCommit?.invoke(minValue, maxValue)
        return minValue to maxValue
    }

    fun commitMinText(rawText: String?): Boolean {
        val parsed = rawText?.trim()?.toDoubleOrNull()
        if (parsed == null || !parsed.isFinite()) {
            lastError = "Invalid min value."
            previewMin = minValue
            return false
        }
        lastError = null
        val clamped = snapAndClamp(parsed).coerceAtMost(maxValue)
        minValue = clamped
        previewMin = clamped
        onCommit?.invoke(minValue, maxValue)
        return true
    }

    fun commitMaxText(rawText: String?): Boolean {
        val parsed = rawText?.trim()?.toDoubleOrNull()
        if (parsed == null || !parsed.isFinite()) {
            lastError = "Invalid max value."
            previewMax = maxValue
            return false
        }
        lastError = null
        val clamped = snapAndClamp(parsed).coerceAtLeast(minValue)
        maxValue = clamped
        previewMax = clamped
        onCommit?.invoke(minValue, maxValue)
        return true
    }

    private fun snapAndClamp(raw: Double): Double {
        val safe = if (raw.isFinite()) raw else min
        val snapped = if (step != null && step > 0.0) {
            min + (((safe - min) / step).roundToInt() * step)
        } else {
            safe
        }
        return snapped.coerceIn(min, max)
    }
}

/**
 * Immutable snapshot of [DropdownPopoverState] for safe cross-thread rendering on the GL thread.
 */
data class DropdownSnapshot(
    val openSettingId: String? = null,
    val popoverRect: Dim2i = Dim2i(0, 0, 0, 0),
    val itemRects: List<Pair<String, Dim2i>> = emptyList()
) {
    val isOpen: Boolean
        get() = openSettingId != null
}

/**
 * Dropdown popover state with outside-click and Escape dismissal (TDD-034.5.1 §3.3).
 */
class DropdownPopoverState {
    private val lock = Any()

    @Volatile
    private var state: DropdownSnapshot = DropdownSnapshot()

    val openSettingId: String?
        get() = state.openSettingId
    val popoverRect: Dim2i
        get() = state.popoverRect
    val itemRects: List<Pair<String, Dim2i>>
        get() = state.itemRects

    val isOpen: Boolean
        get() = state.isOpen

    fun snapshot(): DropdownSnapshot = state

    fun open(settingId: String, anchor: Dim2i, optionValues: List<String>, itemHeight: Int, frameBounds: Dim2i) {
        synchronized(lock) {
            val rect = SettingsLayoutCalculator.computePopoverRect(anchor, optionValues.size, itemHeight, frameBounds)
            val items = optionValues.mapIndexed { idx, value ->
                value to Dim2i(rect.x, rect.y + idx * itemHeight, rect.width, itemHeight)
            }
            state = DropdownSnapshot(
                openSettingId = settingId,
                popoverRect = rect,
                itemRects = items
            )
        }
    }

    fun dismiss() {
        synchronized(lock) {
            state = DropdownSnapshot()
        }
    }

    fun handleEscape(): Boolean = synchronized(lock) {
        if (!state.isOpen) return false
        state = DropdownSnapshot()
        true
    }

    /** Returns selected option value on item tap, or null (still dismissing on outside click). */
    fun handlePointerDown(x: Int, y: Int): Pair<Boolean, String?> = synchronized(lock) {
        val current = state
        if (!current.isOpen) return false to null
        val hit = current.itemRects.firstOrNull { it.second.contains(x, y) }
        if (hit != null) {
            state = DropdownSnapshot()
            return true to hit.first
        }
        if (!current.popoverRect.contains(x, y)) {
            state = DropdownSnapshot()
            return true to null
        }
        return true to null
    }
}

/**
 * Non-fuzzy, case-insensitive substring search state (TDD-034.5.1 §3.2).
 */
class SettingsSearchState {
    var query: String = ""
        private set
    var isFocused: Boolean = false
        private set

    val isActive: Boolean
        get() = query.isNotEmpty()

    fun setQuery(newQuery: String) {
        query = newQuery
    }

    fun setFocused(focused: Boolean) {
        isFocused = focused
    }

    fun clear() {
        query = ""
    }

    fun matches(label: String, id: String, groupName: String): Boolean {
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return false
        return label.lowercase().contains(needle) ||
            id.lowercase().contains(needle) ||
            groupName.lowercase().contains(needle)
    }
}

/**
 * Per-setting invalid recovery record (TDD-034.5.1 §8).
 */
data class SettingRecoveryEntry(
    val settingId: String,
    val invalidValue: String,
    val reason: String
)

/**
 * Accessibility / TalkBack semantics node exposed per focusable control (TDD-034.5.1 §9).
 */
data class AccessibilityControlNode(
    val id: String,
    val label: String,
    val valueText: String,
    val controlType: SettingControlType?,
    val focusScope: SettingsFocusScope,
    val bounds: Dim2i,
    val enabled: Boolean = true,
    val isFocused: Boolean = false
)

enum class SettingsFocusScope {
    TAB_RAIL,
    PAGE_FRAME
}

/**
 * Separate focus scopes for rail and page with explicit scope switching, arrow/Tab traversal,
 * Enter/Space activation, Escape/back handling, and auto-scroll integration (TDD-034.5.1 §9).
 */
class SettingsFocusController {
    var activeScope: SettingsFocusScope = SettingsFocusScope.TAB_RAIL
        private set
    var focusedRailId: String? = null
        private set
    var focusedPageId: String? = null
        private set

    val activeFocusedId: String?
        get() = if (activeScope == SettingsFocusScope.TAB_RAIL) focusedRailId else focusedPageId

    fun switchScope(target: SettingsFocusScope, railIds: List<String>, pageIds: List<String>) {
        activeScope = target
        reconcile(railIds, pageIds)
    }

    fun reconcile(railIds: List<String>, pageIds: List<String>) {
        if (focusedRailId != null && focusedRailId !in railIds) {
            focusedRailId = railIds.firstOrNull()
        } else if (focusedRailId == null) {
            focusedRailId = railIds.firstOrNull()
        }
        if (focusedPageId != null && focusedPageId !in pageIds) {
            focusedPageId = pageIds.firstOrNull()
        } else if (focusedPageId == null) {
            focusedPageId = pageIds.firstOrNull()
        }
    }

    fun moveFocus(direction: Int, railIds: List<String>, pageIds: List<String>): String? {
        val list = if (activeScope == SettingsFocusScope.TAB_RAIL) railIds else pageIds
        if (list.isEmpty()) return null
        val cur = activeFocusedId
        val curIdx = list.indexOf(cur).let { if (it < 0) 0 else it }
        val nextIdx = (curIdx + direction).coerceIn(0, list.lastIndex)
        val nextId = list[nextIdx]
        if (activeScope == SettingsFocusScope.TAB_RAIL) {
            focusedRailId = nextId
        } else {
            focusedPageId = nextId
        }
        return nextId
    }

    fun setFocus(id: String, scope: SettingsFocusScope) {
        activeScope = scope
        if (scope == SettingsFocusScope.TAB_RAIL) {
            focusedRailId = id
        } else {
            focusedPageId = id
        }
    }
}

/**
 * Helper to validate a persisted setting entry cleanly without blocking other settings (TDD-034.5.1 §8).
 */
fun recoverNumericSetting(
    settingId: String,
    raw: Any?,
    min: Double,
    max: Double,
    defaultValue: Double,
    recoveryLog: MutableList<SettingRecoveryEntry>
): Double {
    val num = (raw as? Number)?.toDouble() ?: (raw as? String)?.toDoubleOrNull()
    if (num == null || !num.isFinite() || num < min || num > max) {
        recoveryLog.add(
            SettingRecoveryEntry(
                settingId = settingId,
                invalidValue = raw?.toString() ?: "null",
                reason = "Value out of range [$min, $max] or malformed; reverted to default $defaultValue."
            )
        )
        return defaultValue
    }
    return num
}

/** Convenience mapper for rendering [SettingDefinition] control types in accessibility announcements. */
fun describeControlType(type: SettingControlType?): String = when (type) {
    SettingControlType.TOGGLE -> "Toggle"
    SettingControlType.SLIDER -> "Slider"
    SettingControlType.SELECTOR, SettingControlType.CYCLING -> "Cycling option"
    SettingControlType.DROPDOWN -> "Dropdown"
    SettingControlType.TEXT_FIELD -> "Text field"
    SettingControlType.VARIANCE -> "Range variance"
    SettingControlType.KEYBIND -> "Keybind"
    SettingControlType.COLOR_PICKER -> "Color picker"
    SettingControlType.BUTTON -> "Button"
    null -> "Tab"
}
