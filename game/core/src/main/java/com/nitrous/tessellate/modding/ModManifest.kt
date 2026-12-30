package com.nitrous.tessellate.modding

import com.nitrous.tessellate.karmi.Json

/**
 * Packaging format of a discovered mod inside `files/mods/`.
 */
enum class ModPackageFormat {
    FOLDER,
    ZIP,
    TMOD
}

/**
 * Resolution and runtime lifecycle status of a scanned mod.
 */
enum class ModStatus {
    LOADED,
    DISABLED,
    ERROR_MISSING_DEPENDENCY,
    ERROR_INVALID_MANIFEST,
    ERROR_CYCLIC_DEPENDENCY,
    ERROR_DUPLICATE_ID,
    ERROR_LOAD_FAILED;

    fun isErrorStatus(): Boolean = this != LOADED && this != DISABLED
}

/**
 * Script entry declared in `manifest.yml` with optional `core` criticality flag.
 */
data class ModScriptEntry(
    val path: String,
    val core: Boolean = false
)

/**
 * Runtime capabilities declared in a mod's `Permissions.json` file.
 */
data class ModManifestPermissions(
    @param:Json(name = "allow_os_quit")
    val allowOsQuit: Boolean = false,
    @param:Json(name = "allow_file_io")
    val allowFileIo: Boolean = false,
    val grantedScopes: Set<String> = emptySet(),
    val rawFlags: Map<String, Boolean> = emptyMap(),
    val capabilities: Set<String> = emptySet(),
    val reasons: Map<String, String> = emptyMap(),
    val unknownCapabilities: Set<String> = emptySet(),
    val moreAudioBudgetGrants: Int = 0,
    val targetedGrants: List<TargetedCapabilityGrant> = emptyList()
) {
    fun hasPermission(key: String): Boolean {
        val trimmed = key.trim()
        if (ModCapabilities.isKnownCapability(trimmed) && capabilities.contains(trimmed)) return true
        return when (trimmed.lowercase()) {
            KEY_ALLOW_OS_QUIT -> allowOsQuit
            KEY_ALLOW_FILE_IO -> allowFileIo
            else -> false
        }
    }

    fun hasCapability(capability: String): Boolean {
        val trimmed = capability.trim()
        if (!ModCapabilities.isKnownCapability(trimmed)) return false
        return capabilities.contains(trimmed)
    }

    fun hasEngineCapabilities(): Boolean = ModCapabilities.containsEngine(capabilities)

    fun isAddonMod(): Boolean =
        targetedGrants.isNotEmpty() || capabilities.any { ModCapabilities.isAddonCapability(it) }

    fun effectiveMoreAudioBudgetGrants(): Int {
        if (moreAudioBudgetGrants > 0) return moreAudioBudgetGrants
        return if (hasCapability(ModCapabilities.AUDIO_MORE_BUDGET)) 1 else 0
    }

    fun consentHash(): String = ModCapabilities.computeConsentHashForGrants(capabilities, targetedGrants)

    fun reasonFor(capability: String): String? = reasons[capability.trim()]

    fun requiresConsentPrompt(): Boolean = capabilities.isNotEmpty() || targetedGrants.isNotEmpty()

    companion object {
        const val KEY_ALLOW_OS_QUIT = "allow_os_quit"
        const val KEY_ALLOW_FILE_IO = "allow_file_io"
    }
}

/**
 * Optional version-constrained dependency declaration from `manifest.yml`.
 */
data class ModDependencyConstraint(
    val modId: String,
    val versionConstraint: String? = null
)

/**
 * Mod privilege classification declared in `manifest.yml` or `mod.manifest({ type = ... })`.
 */
enum class ModType(val wireName: String) {
    CONTENT("content"),
    ENGINE("engine");

    companion object {
        fun fromWireName(raw: String?): ModType {
            return if (raw?.trim()?.equals("engine", ignoreCase = true) == true) ENGINE else CONTENT
        }
    }
}

/**
 * Metadata parsed from a mod's `manifest.yml` plus associated `Permissions.json`.
 * Note (TDD-035.2 §4.7): `addonsAllowed` opt-out policy has been removed — addons can always
 * attach while host existing content stays protected by runtime ownership validation.
 */
data class ModManifest(
    val id: String,
    val name: String,
    val version: String = "1.0.0",
    val author: String = "Unknown",
    val description: String = "",
    val type: ModType = ModType.CONTENT,
    val links: Map<String, String> = emptyMap(),
    val dependencies: List<String> = emptyList(),
    val dependencyConstraints: List<ModDependencyConstraint> = emptyList(),
    val permissions: ModManifestPermissions = ModManifestPermissions(),
    val icon: String? = null,
    val scripts: List<ModScriptEntry> = emptyList(),
    val stableIdentity: String = ""
) {
    fun isAddonMod(): Boolean = permissions.isAddonMod()
    fun hasEngineCapabilities(): Boolean = permissions.hasEngineCapabilities()

    /**
     * Returns the stable identity token binding persisted mod settings to this specific mod
     * rather than merely its textual [id] (TDD-035b §2.9).
     */
    fun effectiveStableIdentity(fallbackFingerprint: String? = null): String {
        val explicit = stableIdentity.trim()
        if (explicit.isNotEmpty()) return explicit
        val seed = buildString {
            append(id.trim().lowercase())
            append('|')
            append(author.trim().lowercase())
            if (!fallbackFingerprint.isNullOrBlank()) {
                append('|')
                append(fallbackFingerprint.trim())
            }
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(seed.toByteArray(Charsets.UTF_8))
        return "sha256:" + digest.joinToString("") { "%02x".format(it) }
    }
}
