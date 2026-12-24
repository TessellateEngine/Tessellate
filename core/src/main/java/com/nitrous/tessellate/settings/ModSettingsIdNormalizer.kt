package com.nitrous.tessellate.settings

/**
 * Canonical ID normalization and validation rules for mod settings registration (TDD-035b §2.5).
 *
 * Rules:
 * - Lowercased once at registration; all lookups use normalized form.
 * - Allowed characters for mod ID and local ID: `[a-z0-9_-]`.
 * - Namespace separator is `:` (local ID may NOT contain `:`).
 * - Complete namespaced ID (`modid:local`) is capped at [MAX_FULL_ID_LENGTH] (128) characters.
 */
object ModSettingsIdNormalizer {
    const val SEPARATOR: Char = ':'
    const val MAX_FULL_ID_LENGTH: Int = 128

    private val SEGMENT_REGEX = Regex("^[a-z0-9_-]+$")

    /**
     * Normalizes and validates a mod ID or local ID segment (forbids `:`).
     * Returns `null` if blank or containing disallowed characters.
     */
    fun normalizeSegment(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val lower = raw.trim().lowercase()
        if (lower.indexOf(SEPARATOR) >= 0) return null
        return if (SEGMENT_REGEX.matches(lower)) lower else null
    }

    /**
     * Constructs and validates a canonical namespaced ID (`modid:local`).
     * Returns `null` if either segment is invalid or the full ID exceeds [MAX_FULL_ID_LENGTH].
     */
    fun buildNamespacedId(modId: String?, localId: String?): String? {
        val normMod = normalizeSegment(modId) ?: return null
        val normLocal = normalizeSegment(localId) ?: return null
        val full = "$normMod$SEPARATOR$normLocal"
        return if (full.length <= MAX_FULL_ID_LENGTH) full else null
    }

    /**
     * Normalizes a full lookup key (either `modid:local` or bare segment for non-mod vanilla keys).
     * For namespaced keys (`contains(':')`), enforces exact segment syntax and 128-char cap.
     */
    fun normalizeFullId(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val lower = raw.trim().lowercase()
        if (lower.length > MAX_FULL_ID_LENGTH) return null
        val colonIdx = lower.indexOf(SEPARATOR)
        if (colonIdx < 0) return null
        // Forbid multiple separators (local ID may not contain ':')
        if (lower.indexOf(SEPARATOR, colonIdx + 1) >= 0) return null
        val ns = lower.substring(0, colonIdx)
        val local = lower.substring(colonIdx + 1)
        if (!SEGMENT_REGEX.matches(ns) || !SEGMENT_REGEX.matches(local)) return null
        return "$ns$SEPARATOR$local"
    }

    /**
     * Resolves a lookup ID case-insensitively while enforcing canonical charset for namespaced IDs.
     */
    fun canonicalizeForLookup(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val lower = raw.trim().lowercase()
        if (lower.indexOf(SEPARATOR) >= 0) {
            return normalizeFullId(lower)
        }
        return normalizeSegment(lower)
    }

    /**
     * Allowed closed control-type set for TDD-035b mod settings registration (TDD-034.5 §2).
     * Explicitly excludes `button`, `selector`, and mod-defined control types.
     */
    val ALLOWED_MOD_CONTROL_TYPES: Set<SettingControlType> = setOf(
        SettingControlType.TOGGLE,
        SettingControlType.SLIDER,
        SettingControlType.CYCLING,
        SettingControlType.DROPDOWN,
        SettingControlType.TEXT_FIELD,
        SettingControlType.VARIANCE,
        SettingControlType.KEYBIND,
        SettingControlType.COLOR_PICKER
    )

    fun parseAllowedModControlType(raw: String?): SettingControlType? {
        val parsed = SettingControlType.fromWireName(raw) ?: return null
        return if (parsed in ALLOWED_MOD_CONTROL_TYPES) parsed else null
    }
}
