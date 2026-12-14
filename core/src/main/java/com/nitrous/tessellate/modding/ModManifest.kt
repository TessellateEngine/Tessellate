package com.nitrous.tessellate.modding

import com.squareup.moshi.Json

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
 * Runtime capabilities declared in a mod's `Permissions.json` file.
 */
data class ModManifestPermissions(
    @param:Json(name = "allow_os_quit")
    val allowOsQuit: Boolean = false,
    @param:Json(name = "allow_file_io")
    val allowFileIo: Boolean = false,
    val grantedScopes: Set<String> = emptySet(),
    val rawFlags: Map<String, Boolean> = emptyMap()
) {
    fun hasPermission(key: String): Boolean {
        return when (key.trim().lowercase()) {
            KEY_ALLOW_OS_QUIT -> allowOsQuit
            KEY_ALLOW_FILE_IO -> allowFileIo
            else -> rawFlags[key] == true || grantedScopes.contains(key)
        }
    }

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
 * Metadata parsed from a mod's `manifest.yml` plus associated `Permissions.json`.
 */
data class ModManifest(
    val id: String,
    val name: String,
    val version: String = "1.0.0",
    val author: String = "Unknown",
    val description: String = "",
    val links: Map<String, String> = emptyMap(),
    val dependencies: List<String> = emptyList(),
    val dependencyConstraints: List<ModDependencyConstraint> = emptyList(),
    val permissions: ModManifestPermissions = ModManifestPermissions(),
    val icon: String? = null
)
