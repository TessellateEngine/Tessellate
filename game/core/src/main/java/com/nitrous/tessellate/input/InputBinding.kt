package com.nitrous.tessellate.input

import com.nitrous.tessellate.settings.DuplicateBindingPolicy
import com.nitrous.tessellate.settings.InputDeviceKind

/**
 * Normalized cross-platform input binding model (TDD-034.5.1 §6.1).
 * Core stores normalized string identifiers, never platform scan codes.
 */
sealed interface InputBinding {
    val identifier: String
    val deviceKind: InputDeviceKind

    fun toStorageString(): String = identifier
}

data class KeyboardBinding(override val identifier: String) : InputBinding {
    override val deviceKind: InputDeviceKind = InputDeviceKind.KEYBOARD
}

data class ControllerBinding(override val identifier: String) : InputBinding {
    override val deviceKind: InputDeviceKind = InputDeviceKind.CONTROLLER
}

data class MouseBinding(override val identifier: String) : InputBinding {
    override val deviceKind: InputDeviceKind = InputDeviceKind.MOUSE
}

data class TouchBinding(override val identifier: String) : InputBinding {
    override val deviceKind: InputDeviceKind = InputDeviceKind.TOUCH
}

/**
 * Parses text-entry / persisted identifiers into normalized [InputBinding] instances.
 */
object InputBindingParser {
    private val VALID_IDENTIFIER_REGEX = Regex("^[A-Z0-9_]+$")

    private val CONTROLLER_ALIASES = mapOf(
        "L2" to "PAD_L2",
        "L1" to "PAD_L1",
        "R1" to "PAD_R1",
        "R2" to "PAD_R2",
        "A" to "PAD_A",
        "B" to "PAD_B",
        "X" to "PAD_X",
        "Y" to "PAD_Y",
        "←" to "PAD_DPAD_LEFT",
        "↑" to "PAD_DPAD_UP",
        "↓" to "PAD_DPAD_DOWN",
        "→" to "PAD_DPAD_RIGHT",
        "LEFT" to "PAD_DPAD_LEFT",
        "UP" to "PAD_DPAD_UP",
        "DOWN" to "PAD_DPAD_DOWN",
        "RIGHT" to "PAD_DPAD_RIGHT",
        "DPAD_LEFT" to "PAD_DPAD_LEFT",
        "DPAD_UP" to "PAD_DPAD_UP",
        "DPAD_DOWN" to "PAD_DPAD_DOWN",
        "DPAD_RIGHT" to "PAD_DPAD_RIGHT"
    )

    private val KEY_ALIASES = mapOf(
        "SPACE" to "KEY_SPACE",
        "ENTER" to "KEY_ENTER",
        "ESCAPE" to "KEY_ESCAPE",
        "ESC" to "KEY_ESCAPE",
        "TAB" to "KEY_TAB",
        "SHIFT" to "KEY_LEFT_SHIFT",
        "LEFT SHIFT" to "KEY_LEFT_SHIFT",
        "RIGHT SHIFT" to "KEY_RIGHT_SHIFT",
        "CTRL" to "KEY_LEFT_CTRL",
        "ALT" to "KEY_LEFT_ALT",
        "←" to "KEY_LEFT",
        "↑" to "KEY_UP",
        "↓" to "KEY_DOWN",
        "→" to "KEY_RIGHT",
        "ARROWLEFT" to "KEY_LEFT",
        "ARROWUP" to "KEY_UP",
        "ARROWDOWN" to "KEY_DOWN",
        "ARROWRIGHT" to "KEY_RIGHT"
    )

    // Common Android KeyEvent numeric codes accepted when pasted from clipboard.
    private val ANDROID_KEYCODE_MAP = mapOf(
        59 to "KEY_LEFT_SHIFT",
        60 to "KEY_RIGHT_SHIFT",
        62 to "KEY_SPACE",
        66 to "KEY_ENTER",
        61 to "KEY_TAB",
        111 to "KEY_ESCAPE",
        113 to "KEY_LEFT_CTRL",
        114 to "KEY_RIGHT_CTRL",
        19 to "KEY_UP",
        20 to "KEY_DOWN",
        21 to "KEY_LEFT",
        22 to "KEY_RIGHT",
        96 to "PAD_A",
        97 to "PAD_B",
        99 to "PAD_X",
        100 to "PAD_Y",
        102 to "PAD_L1",
        103 to "PAD_R1",
        104 to "PAD_L2",
        105 to "PAD_R2"
    )

    /**
     * Parses a user-entered string (display name, pasted identifier, or pasted keycode number)
     * into a normalized [InputBinding], or returns `null` if invalid/blank.
     */
    fun parseTextEntry(raw: String?, expectedDevice: InputDeviceKind? = null): InputBinding? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        val upper = trimmed.uppercase()

        // Numeric keycode paste (e.g., "59" -> KEY_LEFT_SHIFT)
        val numeric = trimmed.toIntOrNull()
        if (numeric != null) {
            val mapped = ANDROID_KEYCODE_MAP[numeric] ?: "KEY_CODE_$numeric"
            return fromNormalizedIdentifier(mapped)
        }

        // Direct normalized identifier paste
        if (upper.startsWith("KEY_") || upper.startsWith("PAD_") ||
            upper.startsWith("MOUSE_") || upper.startsWith("TOUCH_")
        ) {
            return if (VALID_IDENTIFIER_REGEX.matches(upper)) {
                fromNormalizedIdentifier(upper)
            } else {
                null
            }
        }

        if (expectedDevice == InputDeviceKind.CONTROLLER) {
            val padId = CONTROLLER_ALIASES[upper] ?: return null
            return ControllerBinding(padId)
        }

        if (expectedDevice == InputDeviceKind.MOUSE) {
            val mouseId = when (upper) {
                "LEFT", "LMB", "PRIMARY", "BUTTON_0" -> "MOUSE_LEFT"
                "RIGHT", "RMB", "SECONDARY", "BUTTON_1" -> "MOUSE_RIGHT"
                "MIDDLE", "MMB", "BUTTON_2" -> "MOUSE_MIDDLE"
                else -> return null
            }
            return MouseBinding(mouseId)
        }

        if (expectedDevice == InputDeviceKind.TOUCH) {
            val sanitized = upper.replace(' ', '_')
            return if (VALID_IDENTIFIER_REGEX.matches(sanitized)) TouchBinding("TOUCH_$sanitized") else null
        }

        // Check keyboard aliases and single alphanumeric characters
        KEY_ALIASES[upper]?.let { return KeyboardBinding(it) }
        if (trimmed.length == 1 && trimmed[0].isLetterOrDigit()) {
            return KeyboardBinding("KEY_${upper[0]}")
        }
        // Fallback: allow controller alias when expectedDevice is unspecified
        CONTROLLER_ALIASES[upper]?.let { return ControllerBinding(it) }

        return null
    }

    /**
     * Strictly parses a persisted normalized identifier. Invalid values return `null` for recovery.
     */
    fun fromNormalizedIdentifier(raw: String?): InputBinding? {
        if (raw.isNullOrBlank()) return null
        val norm = raw.trim().uppercase()
        if (!VALID_IDENTIFIER_REGEX.matches(norm)) return null
        return when {
            norm.startsWith("KEY_") -> KeyboardBinding(norm)
            norm.startsWith("PAD_") -> ControllerBinding(norm)
            norm.startsWith("MOUSE_") -> MouseBinding(norm)
            norm.startsWith("TOUCH_") -> TouchBinding(norm)
            else -> null
        }
    }
}

data class KeybindUpdateResult(
    val accepted: Boolean,
    val binding: InputBinding?,
    val warning: String? = null,
    val rejectedReason: String? = null,
    val conflictingSettingIds: List<String> = emptyList()
)

/**
 * Tracks active bindings, enforces duplicate policy (default allow-with-warning; unique opt-in),
 * and guarantees no silent rebinding of other settings (TDD-034.5.1 §6.3).
 */
class KeybindManager {
    private val bindings = LinkedHashMap<String, InputBinding?>()
    private val policies = HashMap<String, DuplicateBindingPolicy>()
    private val recoveryWarnings = LinkedHashMap<String, String>()

    fun registerPolicy(settingId: String, policy: DuplicateBindingPolicy) {
        policies[settingId] = policy
    }

    fun getBinding(settingId: String): InputBinding? = bindings[settingId]

    fun getAllBindings(): Map<String, InputBinding?> = bindings.toMap()

    fun getRecoveryWarnings(): Map<String, String> = recoveryWarnings.toMap()

    fun clearBindings() {
        bindings.clear()
        recoveryWarnings.clear()
    }

    /**
     * Loads persisted keybinds safely; invalid identifiers become unbound (`null`) with a warning.
     */
    fun loadPersisted(rawMap: Map<String, String>): List<String> {
        val warnings = mutableListOf<String>()
        recoveryWarnings.clear()
        for ((settingId, rawId) in rawMap) {
            if (rawId.isBlank()) {
                bindings[settingId] = null
                continue
            }
            val parsed = InputBindingParser.fromNormalizedIdentifier(rawId)
            if (parsed == null) {
                val msg = "Invalid keybind identifier '$rawId' for '$settingId'; reset to unbound."
                bindings[settingId] = null
                recoveryWarnings[settingId] = msg
                warnings.add(msg)
            } else {
                bindings[settingId] = parsed
            }
        }
        return warnings
    }

    fun toPersistedMap(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((id, binding) in bindings) {
            if (binding != null) {
                out[id] = binding.toStorageString()
            }
        }
        return out
    }

    /**
     * Attempts to bind [settingId] to [newBinding].
     * Never silently unbinds or rebinds another setting.
     */
    fun setBinding(settingId: String, newBinding: InputBinding?): KeybindUpdateResult {
        if (newBinding == null) {
            bindings[settingId] = null
            recoveryWarnings.remove(settingId)
            return KeybindUpdateResult(accepted = true, binding = null)
        }

        val myPolicy = policies[settingId] ?: DuplicateBindingPolicy.ALLOW_WITH_WARNING
        val conflicts = bindings.entries
            .filter { (otherId, otherBinding) -> otherId != settingId && otherBinding == newBinding }
            .map { it.key }

        if (conflicts.isNotEmpty()) {
            val conflictHasUnique = conflicts.any { policies[it] == DuplicateBindingPolicy.UNIQUE }
            if (myPolicy == DuplicateBindingPolicy.UNIQUE || conflictHasUnique) {
                val reason = "Binding '${newBinding.identifier}' conflicts with unique binding: ${conflicts.joinToString()}"
                return KeybindUpdateResult(
                    accepted = false,
                    binding = bindings[settingId],
                    rejectedReason = reason,
                    conflictingSettingIds = conflicts
                )
            }
            bindings[settingId] = newBinding
            recoveryWarnings.remove(settingId)
            return KeybindUpdateResult(
                accepted = true,
                binding = newBinding,
                warning = "Duplicate binding '${newBinding.identifier}' shared with: ${conflicts.joinToString()}",
                conflictingSettingIds = conflicts
            )
        }

        bindings[settingId] = newBinding
        recoveryWarnings.remove(settingId)
        return KeybindUpdateResult(accepted = true, binding = newBinding)
    }

    fun getDuplicateWarnings(): Map<String, List<String>> {
        val byBinding = HashMap<String, MutableList<String>>()
        for ((id, binding) in bindings) {
            if (binding != null) {
                byBinding.getOrPut(binding.identifier) { mutableListOf() }.add(id)
            }
        }
        val warnings = LinkedHashMap<String, List<String>>()
        for (ids in byBinding.values) {
            if (ids.size > 1) {
                for (id in ids) {
                    warnings[id] = ids.filter { it != id }
                }
            }
        }
        return warnings
    }
}
