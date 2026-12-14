package com.nitrous.tessellate.modding

import android.content.Context
import android.util.Log
import com.nitrous.tessellate.save.WorldSaveManager
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.util.zip.ZipInputStream

/**
 * Individual Lua source file discovered inside a mod package with its manifest `core` flag.
 */
data class ModScriptSource(
    val path: String,
    val source: String,
    val core: Boolean = false
)

/**
 * Intermediate package discovered by [ModScanner] prior to dependency resolution and Lua execution.
 */
data class DiscoveredModPackage(
    val format: ModPackageFormat,
    val sourceFile: File,
    val manifest: ModManifest?,
    val luaSource: String = "",
    val discoveredScripts: List<ModScriptSource> = emptyList(),
    val permissionsYml: String? = null,
    val hasPermissionsJson: Boolean = false,
    val hasConfigJson: Boolean = false,
    val configJsonText: String? = null,
    val iconBytes: ByteArray? = null,
    val scanError: String? = null,
    val scanErrorStatus: ModStatus? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DiscoveredModPackage) return false
        return format == other.format &&
            sourceFile == other.sourceFile &&
            manifest == other.manifest &&
            luaSource == other.luaSource &&
            discoveredScripts == other.discoveredScripts &&
            permissionsYml == other.permissionsYml &&
            hasPermissionsJson == other.hasPermissionsJson &&
            hasConfigJson == other.hasConfigJson &&
            configJsonText == other.configJsonText &&
            iconBytes.contentEqualsNullable(other.iconBytes) &&
            scanError == other.scanError &&
            scanErrorStatus == other.scanErrorStatus
    }

    override fun hashCode(): Int {
        var result = format.hashCode()
        result = 31 * result + sourceFile.hashCode()
        result = 31 * result + (manifest?.hashCode() ?: 0)
        result = 31 * result + luaSource.hashCode()
        result = 31 * result + discoveredScripts.hashCode()
        result = 31 * result + (permissionsYml?.hashCode() ?: 0)
        result = 31 * result + hasPermissionsJson.hashCode()
        result = 31 * result + hasConfigJson.hashCode()
        result = 31 * result + (configJsonText?.hashCode() ?: 0)
        result = 31 * result + (iconBytes?.contentHashCode() ?: 0)
        result = 31 * result + (scanError?.hashCode() ?: 0)
        result = 31 * result + (scanErrorStatus?.hashCode() ?: 0)
        return result
    }

    private fun ByteArray?.contentEqualsNullable(other: ByteArray?): Boolean {
        if (this === other) return true
        if (this == null || other == null) return false
        return this.contentEquals(other)
    }
}

/**
 * Scans `Android/data/com.nitrous.tessellate/files/mods/` for unzipped folders and
 * `.zip` / `.tmod` archives, streaming entries directly via [ZipInputStream] with
 * zero disk extraction and strict path-traversal validation.
 */
object ModScanner {

    private const val TAG = "ModLoader.Scanner"
    const val MODS_DIR_NAME = "mods"
    const val NOMEDIA_FILE_NAME = ".nomedia"
    const val MANIFEST_FILE_NAME = "manifest.yml"
    const val PERMISSIONS_JSON_NAME = "Permissions.json"
    const val PERMISSIONS_YML_NAME = "permissions.yml"
    const val CONFIG_JSON_NAME = "config.json"

    private const val MAX_ARCHIVE_ENTRIES = 2048
    private const val MAX_ENTRY_BYTES = 2 * 1024 * 1024

    private val DEFAULT_ICON_NAMES = listOf("icon.png", "pack_icon.png", "logo.png")

    fun resolveModsDir(context: Context): File {
        return File(WorldSaveManager.getBaseFilesDir(context), MODS_DIR_NAME)
    }

    fun ensureModsDirectory(modsDir: File): File {
        if (!modsDir.exists()) {
            modsDir.mkdirs()
        }
        val noMediaFile = File(modsDir, NOMEDIA_FILE_NAME)
        if (!noMediaFile.exists()) {
            try {
                noMediaFile.createNewFile()
            } catch (t: Throwable) {
                Log.w(TAG, "Failed creating .nomedia inside ${modsDir.absolutePath}", t)
            }
        }
        return modsDir
    }

    fun scanModsDirectory(modsDir: File): List<DiscoveredModPackage> {
        ensureModsDirectory(modsDir)
        val children = modsDir.listFiles()?.sortedBy { it.name.lowercase() }.orEmpty()
        val discovered = mutableListOf<DiscoveredModPackage>()

        for (child in children) {
            val lower = child.name.lowercase()
            if (child.name.startsWith(".") || lower == ModRegistry.MODS_STATE_FILE_NAME || lower == ModConsentStore.CONSENTS_FILE_NAME) {
                continue
            }
            when {
                child.isDirectory -> {
                    val manifestFile = File(child, MANIFEST_FILE_NAME)
                    if (manifestFile.isFile) {
                        discovered.add(scanFolderMod(child))
                    }
                }
                child.isFile && lower.endsWith(".zip") -> {
                    discovered.add(scanArchiveMod(child, ModPackageFormat.ZIP))
                }
                child.isFile && lower.endsWith(".tmod") -> {
                    discovered.add(scanArchiveMod(child, ModPackageFormat.TMOD))
                }
            }
        }

        return discovered
    }

    fun scanFolderMod(dir: File): DiscoveredModPackage {
        val manifestFile = File(dir, MANIFEST_FILE_NAME)
        if (!manifestFile.isFile) {
            return DiscoveredModPackage(
                format = ModPackageFormat.FOLDER,
                sourceFile = dir,
                manifest = null,
                scanError = "Missing $MANIFEST_FILE_NAME in ${dir.name}",
                scanErrorStatus = ModStatus.ERROR_INVALID_MANIFEST
            )
        }

        val permsJsonFile = dir.listFiles()?.firstOrNull {
            it.isFile && it.name.equals(PERMISSIONS_JSON_NAME, ignoreCase = true)
        }
        val hasPermsJson = permsJsonFile != null
        val permissions = try {
            if (permsJsonFile != null) {
                PermissionsJsonParser.parse(permsJsonFile.readText(Charsets.UTF_8))
            } else {
                ModManifestPermissions()
            }
        } catch (t: Throwable) {
            return DiscoveredModPackage(
                format = ModPackageFormat.FOLDER,
                sourceFile = dir,
                manifest = null,
                hasPermissionsJson = hasPermsJson,
                scanError = t.message ?: "Invalid $PERMISSIONS_JSON_NAME",
                scanErrorStatus = ModStatus.ERROR_INVALID_MANIFEST
            )
        }

        val manifest = try {
            ModManifestParser.parse(manifestFile.readText(Charsets.UTF_8), permissions)
        } catch (t: Throwable) {
            return DiscoveredModPackage(
                format = ModPackageFormat.FOLDER,
                sourceFile = dir,
                manifest = null,
                hasPermissionsJson = hasPermsJson,
                scanError = t.message ?: "Invalid $MANIFEST_FILE_NAME",
                scanErrorStatus = ModStatus.ERROR_INVALID_MANIFEST
            )
        }

        val permsYmlFile = dir.listFiles()?.firstOrNull {
            it.isFile && it.name.equals(PERMISSIONS_YML_NAME, ignoreCase = true)
        }
        val permsYmlText = permsYmlFile?.readText(Charsets.UTF_8)

        val configFile = dir.listFiles()?.firstOrNull {
            it.isFile && it.name.equals(CONFIG_JSON_NAME, ignoreCase = true)
        }
        val configText = if (configFile != null && configFile.length() <= MAX_ENTRY_BYTES) {
            configFile.readText(Charsets.UTF_8)
        } else null

        val iconBytes = readFolderIconBytes(dir, manifest.icon)

        val discoveredScripts = mutableListOf<ModScriptSource>()
        if (manifest.scripts.isNotEmpty()) {
            val canonicalDir = dir.canonicalFile
            for (entry in manifest.scripts) {
                val rel = sanitizeArchiveEntryPath(entry.path.removePrefix("./"))
                    ?: return DiscoveredModPackage(
                        format = ModPackageFormat.FOLDER,
                        sourceFile = dir,
                        manifest = null,
                        hasPermissionsJson = hasPermsJson,
                        scanError = "Unsafe script path '${entry.path}' in ${manifest.id}",
                        scanErrorStatus = ModStatus.ERROR_INVALID_MANIFEST
                    )
                val target = File(dir, rel)
                val canonicalTarget = target.canonicalFile
                if (!canonicalTarget.path.startsWith(canonicalDir.path + File.separator) || !canonicalTarget.isFile) {
                    return DiscoveredModPackage(
                        format = ModPackageFormat.FOLDER,
                        sourceFile = dir,
                        manifest = null,
                        hasPermissionsJson = hasPermsJson,
                        scanError = "Declared script '${entry.path}' not found in ${manifest.id}",
                        scanErrorStatus = ModStatus.ERROR_INVALID_MANIFEST
                    )
                }
                discoveredScripts.add(
                    ModScriptSource(
                        path = rel,
                        source = canonicalTarget.readText(Charsets.UTF_8),
                        core = entry.core
                    )
                )
            }
        } else {
            val luaFiles = dir.listFiles { f ->
                f.isFile && f.name.endsWith(".lua", ignoreCase = true)
            }?.sortedWith(compareBy<File> { !it.name.equals("init.lua", ignoreCase = true) }.thenBy { it.name })
                .orEmpty()
            for (f in luaFiles) {
                discoveredScripts.add(
                    ModScriptSource(
                        path = f.name,
                        source = f.readText(Charsets.UTF_8),
                        core = false
                    )
                )
            }
        }

        val luaSource = discoveredScripts.joinToString("\n") { it.source }

        return DiscoveredModPackage(
            format = ModPackageFormat.FOLDER,
            sourceFile = dir,
            manifest = manifest,
            luaSource = luaSource,
            discoveredScripts = discoveredScripts,
            permissionsYml = permsYmlText,
            hasPermissionsJson = hasPermsJson,
            hasConfigJson = configText != null,
            configJsonText = configText,
            iconBytes = iconBytes
        )
    }

    fun scanArchiveMod(archiveFile: File, format: ModPackageFormat): DiscoveredModPackage {
        if (!archiveFile.isFile) {
            return DiscoveredModPackage(
                format = format,
                sourceFile = archiveFile,
                manifest = null,
                scanError = "Archive file not found: ${archiveFile.name}",
                scanErrorStatus = ModStatus.ERROR_INVALID_MANIFEST
            )
        }

        val entries = LinkedHashMap<String, ByteArray>()
        try {
            ZipInputStream(BufferedInputStream(FileInputStream(archiveFile))).use { zis ->
                var entryCount = 0
                while (true) {
                    val entry = zis.nextEntry ?: break
                    entryCount++
                    if (entryCount > MAX_ARCHIVE_ENTRIES) {
                        return DiscoveredModPackage(
                            format = format,
                            sourceFile = archiveFile,
                            manifest = null,
                            scanError = "Archive '${archiveFile.name}' exceeds maximum entry count ($MAX_ARCHIVE_ENTRIES).",
                            scanErrorStatus = ModStatus.ERROR_INVALID_MANIFEST
                        )
                    }

                    val normalized = sanitizeArchiveEntryPath(entry.name)
                    if (normalized == null) {
                        return DiscoveredModPackage(
                            format = format,
                            sourceFile = archiveFile,
                            manifest = null,
                            scanError = "Unsafe path traversal entry '${entry.name}' in archive '${archiveFile.name}'.",
                            scanErrorStatus = ModStatus.ERROR_INVALID_MANIFEST
                        )
                    }

                    if (!entry.isDirectory && normalized.isNotEmpty()) {
                        val bytes = readBoundedZipEntryBytes(zis, MAX_ENTRY_BYTES)
                        if (bytes == null) {
                            return DiscoveredModPackage(
                                format = format,
                                sourceFile = archiveFile,
                                manifest = null,
                                scanError = "Archive entry '$normalized' exceeds size limit ($MAX_ENTRY_BYTES bytes).",
                                scanErrorStatus = ModStatus.ERROR_INVALID_MANIFEST
                            )
                        }
                        entries[normalized] = bytes
                    }
                    zis.closeEntry()
                }
            }
        } catch (t: Throwable) {
            return DiscoveredModPackage(
                format = format,
                sourceFile = archiveFile,
                manifest = null,
                scanError = "Failed reading archive '${archiveFile.name}': ${t.message}",
                scanErrorStatus = ModStatus.ERROR_INVALID_MANIFEST
            )
        }

        // Locate manifest.yml either at archive root or nested one level deep (e.g., mod_root/manifest.yml)
        val manifestPath = entries.keys
            .filter { path ->
                val fileName = path.substringAfterLast('/')
                fileName.equals(MANIFEST_FILE_NAME, ignoreCase = true) && path.count { it == '/' } <= 1
            }
            .minByOrNull { it.count { c -> c == '/' } }

        if (manifestPath == null) {
            return DiscoveredModPackage(
                format = format,
                sourceFile = archiveFile,
                manifest = null,
                scanError = "Archive '${archiveFile.name}' is missing $MANIFEST_FILE_NAME.",
                scanErrorStatus = ModStatus.ERROR_INVALID_MANIFEST
            )
        }

        val rootPrefix = if (manifestPath.contains('/')) {
            manifestPath.substringBeforeLast('/') + "/"
        } else {
            ""
        }

        fun findRootEntry(targetName: String): ByteArray? {
            val expected = (rootPrefix + targetName).lowercase()
            return entries.entries.firstOrNull { it.key.lowercase() == expected }?.value
        }

        fun findRelativeEntry(relativePath: String): ByteArray? {
            val clean = sanitizeArchiveEntryPath(relativePath) ?: return null
            val withPrefix = (rootPrefix + clean).lowercase()
            return entries.entries.firstOrNull { it.key.lowercase() == withPrefix }?.value
                ?: entries.entries.firstOrNull { it.key.lowercase() == clean.lowercase() }?.value
        }

        val permsJsonBytes = findRootEntry(PERMISSIONS_JSON_NAME)
        val hasPermsJson = permsJsonBytes != null
        val permissions = try {
            if (permsJsonBytes != null) {
                PermissionsJsonParser.parse(permsJsonBytes.toString(Charsets.UTF_8))
            } else {
                ModManifestPermissions()
            }
        } catch (t: Throwable) {
            return DiscoveredModPackage(
                format = format,
                sourceFile = archiveFile,
                manifest = null,
                hasPermissionsJson = hasPermsJson,
                scanError = t.message ?: "Invalid $PERMISSIONS_JSON_NAME",
                scanErrorStatus = ModStatus.ERROR_INVALID_MANIFEST
            )
        }

        val manifest = try {
            val manifestText = entries[manifestPath]?.toString(Charsets.UTF_8).orEmpty()
            ModManifestParser.parse(manifestText, permissions)
        } catch (t: Throwable) {
            return DiscoveredModPackage(
                format = format,
                sourceFile = archiveFile,
                manifest = null,
                hasPermissionsJson = hasPermsJson,
                scanError = t.message ?: "Invalid $MANIFEST_FILE_NAME",
                scanErrorStatus = ModStatus.ERROR_INVALID_MANIFEST
            )
        }

        val permsYmlText = findRootEntry(PERMISSIONS_YML_NAME)?.toString(Charsets.UTF_8)
        val configBytes = findRootEntry(CONFIG_JSON_NAME)
        val configText = configBytes?.toString(Charsets.UTF_8)

        val iconBytes = manifest.icon?.let { findRelativeEntry(it) }
            ?: DEFAULT_ICON_NAMES.firstNotNullOfOrNull { findRootEntry(it) }

        val discoveredScripts = mutableListOf<ModScriptSource>()
        if (manifest.scripts.isNotEmpty()) {
            for (entry in manifest.scripts) {
                val clean = sanitizeArchiveEntryPath(entry.path.removePrefix("./"))
                    ?: return DiscoveredModPackage(
                        format = format,
                        sourceFile = archiveFile,
                        manifest = null,
                        hasPermissionsJson = hasPermsJson,
                        scanError = "Unsafe script path '${entry.path}' in ${manifest.id}",
                        scanErrorStatus = ModStatus.ERROR_INVALID_MANIFEST
                    )
                val bytes = findRelativeEntry(clean)
                    ?: return DiscoveredModPackage(
                        format = format,
                        sourceFile = archiveFile,
                        manifest = null,
                        hasPermissionsJson = hasPermsJson,
                        scanError = "Declared script '${entry.path}' not found in ${manifest.id}",
                        scanErrorStatus = ModStatus.ERROR_INVALID_MANIFEST
                    )
                discoveredScripts.add(
                    ModScriptSource(
                        path = clean,
                        source = bytes.toString(Charsets.UTF_8),
                        core = entry.core
                    )
                )
            }
        } else {
            val luaEntries = entries.entries
                .filter { (path, _) ->
                    path.startsWith(rootPrefix, ignoreCase = true) &&
                        path.endsWith(".lua", ignoreCase = true) &&
                        !path.removePrefix(rootPrefix).contains('/')
                }
                .sortedWith(
                    compareBy<Map.Entry<String, ByteArray>> {
                        !it.key.substringAfterLast('/').equals("init.lua", ignoreCase = true)
                    }.thenBy { it.key.lowercase() }
                )
            for ((path, bytes) in luaEntries) {
                discoveredScripts.add(
                    ModScriptSource(
                        path = path.removePrefix(rootPrefix),
                        source = bytes.toString(Charsets.UTF_8),
                        core = false
                    )
                )
            }
        }
        val luaSource = discoveredScripts.joinToString("\n") { it.source }

        return DiscoveredModPackage(
            format = format,
            sourceFile = archiveFile,
            manifest = manifest,
            luaSource = luaSource,
            discoveredScripts = discoveredScripts,
            permissionsYml = permsYmlText,
            hasPermissionsJson = hasPermsJson,
            hasConfigJson = configText != null,
            configJsonText = configText,
            iconBytes = iconBytes
        )
    }

    private fun readFolderIconBytes(dir: File, manifestIcon: String?): ByteArray? {
        if (!manifestIcon.isNullOrBlank()) {
            val normalized = sanitizeArchiveEntryPath(manifestIcon)
            if (normalized != null) {
                val target = File(dir, normalized)
                val canonicalDir = dir.canonicalFile
                val canonicalTarget = target.canonicalFile
                if (canonicalTarget.path.startsWith(canonicalDir.path + File.separator) &&
                    canonicalTarget.isFile &&
                    canonicalTarget.length() <= MAX_ENTRY_BYTES
                ) {
                    return canonicalTarget.readBytes()
                }
            }
        }
        val rootFiles = dir.listFiles()?.filter { it.isFile }.orEmpty()
        for (candidate in DEFAULT_ICON_NAMES) {
            val match = rootFiles.firstOrNull { it.name.equals(candidate, ignoreCase = true) }
            if (match != null && match.length() <= MAX_ENTRY_BYTES) {
                return match.readBytes()
            }
        }
        return null
    }

    /**
     * Validates relative archive or asset path segments against Zip-Slip (`..`), leading slashes,
     * backslashes, and control characters. Returns normalized `/` path or `null` if unsafe.
     */
    internal fun sanitizeArchiveEntryPath(rawPath: String): String? {
        if (rawPath.indexOf('\u0000') >= 0) return null
        val replaced = rawPath.replace('\\', '/')
        if (replaced.startsWith("/") || replaced.startsWith("\\")) return null
        if (replaced.length >= 2 && replaced[1] == ':') return null
        val trimmed = replaced.trimEnd('/')
        if (trimmed.isEmpty()) return ""
        val segments = trimmed.split('/')
        for (seg in segments) {
            if (seg.isEmpty() || seg == "." || seg == "..") return null
        }
        return segments.joinToString("/")
    }

    private fun readBoundedZipEntryBytes(zis: ZipInputStream, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        while (true) {
            val read = zis.read(buf)
            if (read <= 0) break
            total += read
            if (total > maxBytes) return null
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }
}

data class ResolvedDependencyState(
    val status: ModStatus,
    val missingDependencies: List<String> = emptyList(),
    val errorMessage: String? = null
)

data class DependencyResolutionResult(
    val loadOrderIds: List<String>,
    val resultsById: Map<String, ResolvedDependencyState>
)

/**
 * Resolves mod dependency graphs via Kahn's topological sort, detecting missing/disabled
 * dependencies, duplicate IDs, and cycles before any mod script executes.
 */
object ModDependencyResolver {

    fun resolve(
        packages: List<DiscoveredModPackage>,
        enabledStates: Map<String, Boolean>
    ): DependencyResolutionResult {
        val byId = LinkedHashMap<String, DiscoveredModPackage>()
        val results = LinkedHashMap<String, ResolvedDependencyState>()
        val duplicateIds = HashSet<String>()

        for (pkg in packages) {
            val m = pkg.manifest ?: continue
            if (byId.containsKey(m.id)) {
                duplicateIds.add(m.id)
                results[m.id] = ResolvedDependencyState(
                    status = ModStatus.ERROR_DUPLICATE_ID,
                    errorMessage = "Duplicate mod ID '${m.id}'."
                )
            } else {
                byId[m.id] = pkg
            }
        }

        // Partition disabled and duplicate mods first
        val candidateIds = LinkedHashSet<String>()
        for ((id, _) in byId) {
            if (duplicateIds.contains(id)) continue
            val enabled = enabledStates[id] ?: true
            if (!enabled) {
                results[id] = ResolvedDependencyState(status = ModStatus.DISABLED)
            } else {
                candidateIds.add(id)
            }
        }

        // Propagate missing/disabled/failed dependency failures iteratively so transitive dependents fail too
        val blockedMissing = LinkedHashMap<String, List<String>>()
        var changed = true
        while (changed) {
            changed = false
            for (id in candidateIds.toList()) {
                if (results.containsKey(id)) continue
                val manifest = byId[id]?.manifest ?: continue
                val missing = mutableListOf<String>()
                for (depId in manifest.dependencies) {
                    val depPkg = byId[depId]
                    val depEnabled = enabledStates[depId] ?: true
                    val depResult = results[depId]
                    val depUnavailable = depPkg == null ||
                        depPkg.scanError != null ||
                        !depEnabled ||
                        (depResult != null && depResult.status != ModStatus.LOADED)
                    if (depUnavailable) {
                        missing.add(depId)
                    }
                }
                if (missing.isNotEmpty()) {
                    blockedMissing[id] = missing
                    val displayDeps = missing.joinToString(", ") { depId ->
                        byId[depId]?.manifest?.name ?: depId
                    }
                    results[id] = ResolvedDependencyState(
                        status = ModStatus.ERROR_MISSING_DEPENDENCY,
                        missingDependencies = missing,
                        errorMessage = "${manifest.name} requires $displayDeps."
                    )
                    changed = true
                }
            }
        }

        // Build adjacency list & in-degree for remaining active candidates
        val activeIds = candidateIds.filter { !results.containsKey(it) }
        val inDegree = LinkedHashMap<String, Int>()
        val dependents = LinkedHashMap<String, MutableList<String>>()
        for (id in activeIds) {
            inDegree[id] = 0
            dependents[id] = mutableListOf()
        }
        for (id in activeIds) {
            val deps = byId[id]?.manifest?.dependencies.orEmpty()
            for (depId in deps) {
                if (inDegree.containsKey(depId)) {
                    dependents.getValue(depId).add(id)
                    inDegree[id] = (inDegree[id] ?: 0) + 1
                }
            }
        }

        // Deterministic Kahn's topological sort
        val queue = ArrayDeque(activeIds.filter { (inDegree[it] ?: 0) == 0 }.sorted())
        val loadOrder = mutableListOf<String>()
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            loadOrder.add(current)
            results[current] = ResolvedDependencyState(status = ModStatus.LOADED)
            val nextNodes = dependents[current].orEmpty().sorted()
            for (dep in nextNodes) {
                val deg = (inDegree[dep] ?: 0) - 1
                inDegree[dep] = deg
                if (deg == 0) {
                    queue.addLast(dep)
                }
            }
        }

        // Remaining active nodes form dependency cycles
        for (id in activeIds) {
            if (!results.containsKey(id)) {
                val name = byId[id]?.manifest?.name ?: id
                results[id] = ResolvedDependencyState(
                    status = ModStatus.ERROR_CYCLIC_DEPENDENCY,
                    errorMessage = "Cyclic dependency involving $name."
                )
            }
        }

        return DependencyResolutionResult(
            loadOrderIds = loadOrder,
            resultsById = results
        )
    }
}
