package com.nitrous.tessellate.modding

import com.squareup.moshi.Json
import org.json.JSONObject
import java.io.File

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
 * Parses `Permissions.json` safely without relying on reflection-sensitive defaults.
 */
object PermissionsJsonParser {

    fun parse(jsonText: String?): ModManifestPermissions {
        if (jsonText.isNullOrBlank()) return ModManifestPermissions()
        return try {
            val root = JSONObject(jsonText.trim())
            val rawFlags = LinkedHashMap<String, Boolean>()
            val scopes = LinkedHashSet<String>()

            val keys = root.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = root.opt(key)
                if (value is Boolean) {
                    rawFlags[key] = value
                    if (value) scopes.add(key)
                } else if (key == "permissions" && value is JSONObject) {
                    val nestedKeys = value.keys()
                    while (nestedKeys.hasNext()) {
                        val nk = nestedKeys.next()
                        val nv = value.opt(nk)
                        if (nv is Boolean) {
                            rawFlags[nk] = nv
                            if (nv) scopes.add(nk)
                        }
                    }
                }
            }

            val allowOsQuit = root.optBoolean(
                ModManifestPermissions.KEY_ALLOW_OS_QUIT,
                rawFlags[ModManifestPermissions.KEY_ALLOW_OS_QUIT] ?: false
            )
            val allowFileIo = root.optBoolean(
                ModManifestPermissions.KEY_ALLOW_FILE_IO,
                rawFlags[ModManifestPermissions.KEY_ALLOW_FILE_IO] ?: false
            )

            rawFlags[ModManifestPermissions.KEY_ALLOW_OS_QUIT] = allowOsQuit
            rawFlags[ModManifestPermissions.KEY_ALLOW_FILE_IO] = allowFileIo
            if (allowOsQuit) scopes.add(ModManifestPermissions.KEY_ALLOW_OS_QUIT)
            if (allowFileIo) scopes.add(ModManifestPermissions.KEY_ALLOW_FILE_IO)

            ModManifestPermissions(
                allowOsQuit = allowOsQuit,
                allowFileIo = allowFileIo,
                grantedScopes = scopes,
                rawFlags = rawFlags
            )
        } catch (t: Throwable) {
            throw IllegalArgumentException("Invalid Permissions.json: ${t.message}", t)
        }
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

/**
 * Zero-dependency deterministic YAML subset parser for `manifest.yml`.
 * Supports scalar fields, folded (`>`) and literal (`|`) multi-line blocks,
 * nested `links:` maps, and inline or bullet `dependencies:` lists.
 */
object ModManifestParser {

    fun parse(
        yamlText: String,
        permissions: ModManifestPermissions = ModManifestPermissions()
    ): ModManifest {
        if (yamlText.isBlank()) {
            throw IllegalArgumentException("manifest.yml is empty.")
        }

        var id: String? = null
        var name: String? = null
        var version = "1.0.0"
        var author = "Unknown"
        var description = ""
        var icon: String? = null
        val links = LinkedHashMap<String, String>()
        val dependencies = mutableListOf<String>()
        val constraints = mutableListOf<ModDependencyConstraint>()

        var activeSection: String? = null
        var blockScalarKey: String? = null
        var blockScalarFolded = true
        val blockLines = mutableListOf<String>()

        fun flushBlockScalar() {
            val key = blockScalarKey ?: return
            val joined = if (blockScalarFolded) {
                blockLines.joinToString(" ") { it.trim() }.trim()
            } else {
                blockLines.joinToString("\n").trimEnd()
            }
            when (key) {
                "description" -> description = joined
            }
            blockScalarKey = null
            blockLines.clear()
        }

        val lines = yamlText.lines()
        for (rawLine in lines) {
            val stripped = stripYamlComment(rawLine)
            val trimmed = stripped.trim()
            val indent = rawLine.indexOfFirst { !it.isWhitespace() }.let { if (it < 0) 0 else it }

            if (blockScalarKey != null) {
                if (trimmed.isEmpty()) {
                    blockLines.add("")
                    continue
                }
                if (indent > 0) {
                    blockLines.add(stripped.trimStart())
                    continue
                }
                flushBlockScalar()
            }

            if (trimmed.isEmpty()) continue

            if (indent == 0) {
                activeSection = null
                val colonIdx = trimmed.indexOf(':')
                if (colonIdx <= 0) continue

                val key = trimmed.substring(0, colonIdx).trim().lowercase()
                val rawVal = trimmed.substring(colonIdx + 1).trim()

                if (rawVal == ">" || rawVal == ">-" || rawVal == "|" || rawVal == "|-") {
                    blockScalarKey = key
                    blockScalarFolded = rawVal.startsWith(">")
                    blockLines.clear()
                    continue
                }

                when (key) {
                    "id", "mod_id" -> id = rawVal.unquote().trim()
                    "name", "display_name" -> name = rawVal.unquote().trim()
                    "version" -> if (rawVal.isNotEmpty()) version = rawVal.unquote().trim()
                    "author", "authors" -> {
                        if (rawVal.startsWith("[") && rawVal.endsWith("]")) {
                            author = rawVal.substring(1, rawVal.length - 1)
                                .split(',')
                                .joinToString(", ") { it.trim().unquote() }
                                .ifBlank { "Unknown" }
                        } else if (rawVal.isNotEmpty()) {
                            author = rawVal.unquote().trim()
                        }
                    }
                    "description" -> description = rawVal.unquote().trim()
                    "icon", "icon_path", "logo", "logofile" -> {
                        val cleaned = rawVal.unquote().trim()
                        if (cleaned.isNotEmpty() && cleaned != "null" && cleaned != "~") {
                            icon = cleaned
                        }
                    }
                    "links" -> {
                        if (rawVal.isEmpty()) {
                            activeSection = "links"
                        }
                    }
                    "dependencies", "depends", "requires" -> {
                        if (rawVal.isEmpty()) {
                            activeSection = "dependencies"
                        } else if (rawVal.startsWith("[") && rawVal.endsWith("]")) {
                            val inner = rawVal.substring(1, rawVal.length - 1).trim()
                            if (inner.isNotEmpty()) {
                                inner.split(',')
                                    .map { it.trim().unquote() }
                                    .filter { it.isNotEmpty() }
                                    .forEach { addDependencyToken(it, dependencies, constraints) }
                            }
                        } else if (rawVal != "[]" && rawVal != "none" && rawVal != "null") {
                            addDependencyToken(rawVal.unquote(), dependencies, constraints)
                        }
                    }
                }
                continue
            }

            when (activeSection) {
                "links" -> {
                    val colonIdx = trimmed.indexOf(':')
                    if (colonIdx > 0) {
                        val linkKey = trimmed.substring(0, colonIdx).trim().unquote()
                        val linkUrl = trimmed.substring(colonIdx + 1).trim().unquote()
                        if (linkKey.isNotEmpty() && linkUrl.isNotEmpty()) {
                            links[linkKey] = linkUrl
                        }
                    }
                }
                "dependencies" -> {
                    if (trimmed.startsWith("-")) {
                        val depRaw = trimmed.removePrefix("-").trim().unquote()
                        if (depRaw.isNotEmpty()) {
                            addDependencyToken(depRaw, dependencies, constraints)
                        }
                    } else if (trimmed.contains(':')) {
                        val depId = trimmed.substringBefore(':').trim().unquote()
                        val ver = trimmed.substringAfter(':').trim().unquote().ifBlank { null }
                        if (depId.isNotEmpty()) {
                            if (!dependencies.contains(depId)) dependencies.add(depId)
                            constraints.add(ModDependencyConstraint(depId, ver))
                        }
                    }
                }
            }
        }

        flushBlockScalar()

        val resolvedId = id?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("manifest.yml is missing required 'id' field.")
        val resolvedName = name?.takeIf { it.isNotBlank() } ?: resolvedId

        return ModManifest(
            id = resolvedId,
            name = resolvedName,
            version = version.ifBlank { "1.0.0" },
            author = author.ifBlank { "Unknown" },
            description = description,
            links = links,
            dependencies = dependencies.distinct(),
            dependencyConstraints = constraints,
            permissions = permissions,
            icon = icon
        )
    }

    private fun addDependencyToken(
        raw: String,
        dependencies: MutableList<String>,
        constraints: MutableList<ModDependencyConstraint>
    ) {
        val cleaned = raw.trim()
        if (cleaned.isEmpty()) return
        val splitIdx = cleaned.indexOfFirst { it.isWhitespace() || it == '(' || it == '<' || it == '>' || it == '=' }
        val depId: String
        val constraint: String?
        if (splitIdx > 0) {
            depId = cleaned.substring(0, splitIdx).trim()
            constraint = cleaned.substring(splitIdx).trim().trim('(', ')').ifBlank { null }
        } else {
            depId = cleaned
            constraint = null
        }
        if (depId.isNotEmpty()) {
            if (!dependencies.contains(depId)) {
                dependencies.add(depId)
            }
            constraints.add(ModDependencyConstraint(depId, constraint))
        }
    }

    private fun stripYamlComment(line: String): String {
        var inSingle = false
        var inDouble = false
        for (i in line.indices) {
            val c = line[i]
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle
            } else if (c == '"' && !inSingle) {
                inDouble = !inDouble
            } else if (c == '#' && !inSingle && !inDouble) {
                if (i == 0 || line[i - 1].isWhitespace()) {
                    return line.substring(0, i)
                }
            }
        }
        return line
    }

    private fun String.unquote(): String {
        if (length >= 2 && ((first() == '"' && last() == '"') || (first() == '\'' && last() == '\''))) {
            return substring(1, length - 1)
        }
        return this
    }
}

/**
 * Runtime record of a discovered mod in [ModRegistry], including load/error status,
 * optional icon bytes, and optional `config.json` payload.
 */
data class LoadedMod(
    val manifest: ModManifest,
    val format: ModPackageFormat,
    val sourceFile: File,
    val status: ModStatus,
    val isEnabled: Boolean,
    val isLoadedInSession: Boolean = false,
    val missingDependencies: List<String> = emptyList(),
    val errorMessage: String? = null,
    val hasPermissionsJson: Boolean = false,
    val luaLoadResult: ModLoadResult? = null,
    val hasConfigJson: Boolean = false,
    val configJsonText: String? = null,
    val iconBytes: ByteArray? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LoadedMod) return false
        return manifest == other.manifest &&
            format == other.format &&
            sourceFile == other.sourceFile &&
            status == other.status &&
            isEnabled == other.isEnabled &&
            isLoadedInSession == other.isLoadedInSession &&
            missingDependencies == other.missingDependencies &&
            errorMessage == other.errorMessage &&
            hasPermissionsJson == other.hasPermissionsJson &&
            luaLoadResult == other.luaLoadResult &&
            hasConfigJson == other.hasConfigJson &&
            configJsonText == other.configJsonText &&
            iconBytes.contentEqualsNullable(other.iconBytes)
    }

    override fun hashCode(): Int {
        var result = manifest.hashCode()
        result = 31 * result + format.hashCode()
        result = 31 * result + sourceFile.hashCode()
        result = 31 * result + status.hashCode()
        result = 31 * result + isEnabled.hashCode()
        result = 31 * result + isLoadedInSession.hashCode()
        result = 31 * result + missingDependencies.hashCode()
        result = 31 * result + (errorMessage?.hashCode() ?: 0)
        result = 31 * result + hasPermissionsJson.hashCode()
        result = 31 * result + (luaLoadResult?.hashCode() ?: 0)
        result = 31 * result + hasConfigJson.hashCode()
        result = 31 * result + (configJsonText?.hashCode() ?: 0)
        result = 31 * result + (iconBytes?.contentHashCode() ?: 0)
        return result
    }

    private fun ByteArray?.contentEqualsNullable(other: ByteArray?): Boolean {
        if (this === other) return true
        if (this == null || other == null) return false
        return this.contentEquals(other)
    }
}
