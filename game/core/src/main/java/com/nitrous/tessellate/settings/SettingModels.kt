package com.nitrous.tessellate.settings

/**
 * UI control types supported by the data-driven settings renderer.
 */
enum class SettingControlType(val wireName: String) {
    TOGGLE("toggle"),
    SLIDER("slider"),
    SELECTOR("selector"),
    CYCLING("cycling"),
    DROPDOWN("dropdown"),
    TEXT_FIELD("text_field"),
    VARIANCE("variance"),
    KEYBIND("keybind"),
    COLOR_PICKER("color_picker"),
    BUTTON("button");

    companion object {
        fun fromWireName(raw: String?): SettingControlType? {
            if (raw.isNullOrBlank()) return null
            val normalized = raw.trim().lowercase()
            return entries.firstOrNull { it.wireName == normalized }
        }
    }
}

/**
 * Locked top-level Settings tab order (TDD-035.6 §5):
 * General → Graphics → Quality → Accessibility → Controls → Culling → Audio → Miscellaneous → Experiments → Debug.
 * Uses full word "Miscellaneous" in the UI.
 */
enum class SettingsTabId(val wireId: String, val displayName: String, val order: Int) {
    GENERAL("general", "General", 1),
    GRAPHICS("graphics", "Graphics", 2),
    QUALITY("quality", "Quality", 3),
    ACCESSIBILITY("accessibility", "Accessibility", 4),
    CONTROLS("controls", "Controls", 5),
    CULLING("culling", "Culling", 6),
    AUDIO("audio", "Audio", 7),
    MISCELLANEOUS("miscellaneous", "Miscellaneous", 8),
    EXPERIMENTS("experiments", "Experiments", 9),
    DEBUG("debug", "Debug", 10);

    companion object {
        fun fromWireId(raw: String?): SettingsTabId? {
            if (raw.isNullOrBlank()) return null
            val norm = raw.trim().lowercase()
            return entries.firstOrNull { it.wireId == norm }
        }
    }
}

/**
 * Color picker presentation subtype per setting (TDD-034.5 §2.8 & §8).
 * Invalid subtypes recover to [HEX].
 */
enum class ColorPickerSubtype(val wireName: String) {
    HSV_TRIANGLE("hsv_triangle"),
    HSV_SQUARE("hsv_square"),
    HSV_CIRCLE("hsv_circle"),
    HEX("hex"),
    SWATCHES("swatches"),
    GRADIENT_VARIANCE("gradient_variance");

    companion object {
        fun fromWireNameOrFallback(raw: String?): Pair<ColorPickerSubtype, Boolean> {
            if (raw.isNullOrBlank()) return HEX to false
            val norm = raw.trim().lowercase()
            val match = entries.firstOrNull { it.wireName == norm }
            return if (match != null) match to false else HEX to true
        }
    }
}

/**
 * Policy for duplicate keybind detection (TDD-034.5.1 §6.3).
 */
enum class DuplicateBindingPolicy {
    ALLOW_WITH_WARNING,
    UNIQUE
}

/**
 * Input device category for Controls tab sections and keybinds.
 */
enum class InputDeviceKind(val wireName: String, val displayName: String) {
    TOUCH("touch", "Touch"),
    KEYBOARD("keyboard", "Keyboard"),
    MOUSE("mouse", "Mouse"),
    CONTROLLER("controller", "Controller")
}

/**
 * Screen destination that owns a setting category/entry.
 */
enum class SettingScreenTarget {
    SETTINGS,
    DEBUG_OPTIONS
}

/**
 * Logical tab/group for organizing vanilla and mod settings.
 */
data class SettingCategory(
    val id: String,
    val label: String,
    val ownerModId: String? = null,
    val screen: SettingScreenTarget = SettingScreenTarget.SETTINGS,
    val order: Int = 100,
    val tabId: SettingsTabId? = null,
    val collapsible: Boolean = true,
    val deviceKind: InputDeviceKind? = null
)

/**
 * Choice item for [SettingControlType.SELECTOR], [SettingControlType.CYCLING], and [SettingControlType.DROPDOWN] settings.
 */
data class SelectorOption(
    val value: String,
    val label: String
)

/**
 * Optional configuration for [SettingControlType.COLOR_PICKER] settings.
 */
data class ColorPickerConfig(
    val subtype: ColorPickerSubtype = ColorPickerSubtype.HEX,
    val hasAlpha: Boolean = false,
    val swatches: List<Int> = DEFAULT_SWATCHES,
    val showSecondarySlider: Boolean = false
) {
    companion object {
        val DEFAULT_SWATCHES = listOf(
            0xFFFFFFFF.toInt(), 0xFFD9D9D9.toInt(), 0xFF8C8C8C.toInt(), 0xFF262626.toInt(),
            0xFFE05252.toInt(), 0xFFE09F3E.toInt(), 0xFF66B266.toInt(), 0xFF4F8CC9.toInt()
        )
    }
}

/**
 * Structured definition of a single data-driven setting control.
 */
data class SettingDefinition(
    val id: String,
    val label: String,
    val description: String? = null,
    val controlType: SettingControlType,
    val referenceId: String,
    val defaultValue: Any? = null,
    val categoryId: String,
    val min: Double? = null,
    val max: Double? = null,
    val step: Double? = null,
    val options: List<SelectorOption> = emptyList(),
    val requiresConfirmation: Boolean = false,
    val confirmationMessage: String? = null,
    val persist: Boolean = (controlType != SettingControlType.BUTTON),
    val ownerModId: String? = null,
    val screen: SettingScreenTarget = SettingScreenTarget.SETTINGS,
    val order: Int = 100,
    val visibleWhen: (() -> Boolean)? = null,
    val valueFormatter: ((Any?) -> String)? = null,
    // TDD-034.5 / 034.5.1 optional metadata
    val precision: Int = 1,
    val continuousChange: Boolean = false,
    val colorPickerConfig: ColorPickerConfig? = null,
    val duplicateBindingPolicy: DuplicateBindingPolicy = DuplicateBindingPolicy.ALLOW_WITH_WARNING,
    val keybindDevice: InputDeviceKind? = null,
    val modInputNotice: String? = null,
    // TDD-035.5b §3 qualitative three-axis impact metadata (engine-owned 0..15 ladder or Variable)
    val performanceImpact: SettingImpact = SettingImpact.Variable,
    val memoryImpact: SettingImpact = SettingImpact.Variable,
    val thermalImpact: SettingImpact = SettingImpact.Variable
) {
    val isModSetting: Boolean
        get() = ownerModId != null

    val isTextFieldAllowed: Boolean
        get() = controlType != SettingControlType.TEXT_FIELD || isModSetting

    fun effectiveDescription(): String =
        description?.takeIf { it.isNotBlank() } ?: ImpactLadder.VANILLA_DESCRIPTION_PLACEHOLDER
}

/**
 * Result of validating a setting definition or registered reference.
 */
data class SettingValidationResult(
    val isValid: Boolean,
    val errorMessage: String? = null
)

/**
 * Outcome returned when invoking an action or command reference from a setting button or toggle.
 */
data class ReferenceActionResult(
    val success: Boolean,
    val message: String = ""
)
