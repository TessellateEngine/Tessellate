package com.nitrous.tessellate.modding

import com.nitrous.tessellate.karmi.dom.KarmiJsonArray as JSONArray
import com.nitrous.tessellate.karmi.dom.KarmiJsonObject as JSONObject
import java.io.File

/**
 * Parses `Permissions.json` safely without relying on reflection-sensitive defaults.
 * Supports legacy boolean maps (`allow_os_quit`, `allow_file_io`), capability arrays
 * (`["world.read", ...]`, `{"permissions": [...]}`), and capability maps (`{"world.read": true}`),
 * while ignoring JSON whitespace and comments so non-semantic formatting changes never alter
 * the canonical capability consent hash.
 */
object PermissionsJsonParser {

    const val MAX_REASON_LENGTH = 280

    fun parse(jsonText: String?): ModManifestPermissions {
        if (jsonText.isNullOrBlank()) return ModManifestPermissions()
        val stripped = stripComments(jsonText).trim()
        if (stripped.isEmpty()) return ModManifestPermissions()

        return try {
            val rawFlags = LinkedHashMap<String, Boolean>()
            val scopes = LinkedHashSet<String>()
            val capabilities = LinkedHashSet<String>()
            val reasons = LinkedHashMap<String, String>()
            val unknownCapabilities = LinkedHashSet<String>()
            val targetedGrants = mutableListOf<TargetedCapabilityGrant>()

            fun recordReason(cap: String, rawReason: Any?) {
                val cleaned = sanitizeReason(rawReason) ?: return
                reasons[cap] = cleaned
            }

            fun addCapability(
                cap: String,
                rawReason: Any? = null,
                targetModId: String? = null,
                force: Boolean = false
            ) {
                val trimmed = cap.trim()
                if (trimmed.isEmpty()) return
                if (trimmed.equals(ModManifestPermissions.KEY_ALLOW_OS_QUIT, ignoreCase = true) ||
                    trimmed.equals(ModManifestPermissions.KEY_ALLOW_FILE_IO, ignoreCase = true)
                ) {
                    val lower = trimmed.lowercase()
                    rawFlags[lower] = true
                    scopes.add(lower)
                    recordReason(lower, rawReason)
                } else if (ModCapabilities.isKnownCapability(trimmed)) {
                    capabilities.add(trimmed)
                    scopes.add(trimmed)
                    rawFlags[trimmed] = true
                    recordReason(trimmed, rawReason)
                    val cleanTarget = targetModId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                    if (cleanTarget != null || ModCapabilities.isAddonCapability(trimmed)) {
                        targetedGrants.add(TargetedCapabilityGrant(trimmed, cleanTarget, force))
                    }
                } else {
                    unknownCapabilities.add(trimmed)
                    recordReason(trimmed, rawReason)
                }
            }

            fun parseArray(arr: JSONArray) {
                for (i in 0 until arr.length()) {
                    val item = arr.opt(i)
                    when (item) {
                        is String -> {
                            val cap = item.trim()
                            if (cap.isNotEmpty()) {
                                addCapability(cap)
                            }
                        }
                        is JSONObject -> {
                            val rawId = item.opt("id") ?: item.opt("capability")
                            if (rawId is String) {
                                val cap = rawId.trim()
                                val grantedVal = when {
                                    item.has("granted") -> item.opt("granted") as? Boolean ?: false
                                    item.has("enabled") -> item.opt("enabled") as? Boolean ?: false
                                    item.has("allow") -> item.opt("allow") as? Boolean ?: false
                                    else -> true
                                }
                                val targetMod = (item.opt("targetModId") ?: item.opt("target")) as? String
                                val force = item.opt("force") as? Boolean ?: false
                                if (cap.isNotEmpty() && grantedVal) {
                                    addCapability(cap, item.opt("reason"), targetMod, force)
                                }
                            }
                        }
                        // Malformed non-string / non-object entries are ignored safely (fail closed)
                    }
                }
            }

            fun parseObject(obj: JSONObject) {
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = obj.opt(key)
                    when (value) {
                        is Boolean -> {
                            if (ModCapabilities.isKnownCapability(key.trim()) ||
                                key.equals(ModManifestPermissions.KEY_ALLOW_OS_QUIT, ignoreCase = true) ||
                                key.equals(ModManifestPermissions.KEY_ALLOW_FILE_IO, ignoreCase = true)
                            ) {
                                rawFlags[key] = value
                                if (value) {
                                    addCapability(key)
                                }
                            } else if (value) {
                                unknownCapabilities.add(key.trim())
                            }
                        }
                        is JSONObject -> {
                            val grantedVal = when {
                                value.has("granted") -> value.opt("granted") as? Boolean ?: false
                                value.has("enabled") -> value.opt("enabled") as? Boolean ?: false
                                value.has("allow") -> value.opt("allow") as? Boolean ?: false
                                else -> true
                            }
                            val targetMod = (value.opt("targetModId") ?: value.opt("target")) as? String
                            val force = value.opt("force") as? Boolean ?: false
                            if (grantedVal) {
                                addCapability(key, value.opt("reason"), targetMod, force)
                            }
                        }
                        // Malformed values (numbers, arrays, raw strings) do not grant access
                    }
                }
            }

            if (stripped.startsWith("[")) {
                val arr = JSONArray(stripped)
                parseArray(arr)
                return ModManifestPermissions(
                    allowOsQuit = rawFlags[ModManifestPermissions.KEY_ALLOW_OS_QUIT] ?: false,
                    allowFileIo = rawFlags[ModManifestPermissions.KEY_ALLOW_FILE_IO] ?: false,
                    grantedScopes = scopes,
                    rawFlags = rawFlags,
                    capabilities = capabilities,
                    reasons = reasons,
                    unknownCapabilities = unknownCapabilities,
                    targetedGrants = targetedGrants
                )
            }

            val root = JSONObject(stripped)

            val keys = root.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = root.opt(key)
                when {
                    (key == "permissions" || key == "capabilities") && value is JSONArray -> {
                        parseArray(value)
                    }
                    (key == "permissions" || key == "capabilities") && value is JSONObject -> {
                        parseObject(value)
                    }
                    key == "reasons" && value is JSONObject -> {
                        val rKeys = value.keys()
                        while (rKeys.hasNext()) {
                            val rKey = rKeys.next().trim()
                            if (rKey.isNotEmpty()) {
                                recordReason(rKey, value.opt(rKey))
                            }
                        }
                    }
                    value is Boolean -> {
                        if (ModCapabilities.isKnownCapability(key.trim()) ||
                            key.equals(ModManifestPermissions.KEY_ALLOW_OS_QUIT, ignoreCase = true) ||
                            key.equals(ModManifestPermissions.KEY_ALLOW_FILE_IO, ignoreCase = true)
                        ) {
                            rawFlags[key] = value
                            if (value) {
                                addCapability(key)
                            }
                        } else if (value) {
                            unknownCapabilities.add(key.trim())
                        }
                    }
                }
            }

            val allowOsQuit = root.opt(ModManifestPermissions.KEY_ALLOW_OS_QUIT) as? Boolean
                ?: rawFlags[ModManifestPermissions.KEY_ALLOW_OS_QUIT]
                ?: false
            val allowFileIo = root.opt(ModManifestPermissions.KEY_ALLOW_FILE_IO) as? Boolean
                ?: rawFlags[ModManifestPermissions.KEY_ALLOW_FILE_IO]
                ?: false

            rawFlags[ModManifestPermissions.KEY_ALLOW_OS_QUIT] = allowOsQuit
            rawFlags[ModManifestPermissions.KEY_ALLOW_FILE_IO] = allowFileIo
            if (allowOsQuit) scopes.add(ModManifestPermissions.KEY_ALLOW_OS_QUIT)
            if (allowFileIo) scopes.add(ModManifestPermissions.KEY_ALLOW_FILE_IO)

            ModManifestPermissions(
                allowOsQuit = allowOsQuit,
                allowFileIo = allowFileIo,
                grantedScopes = scopes,
                rawFlags = rawFlags,
                capabilities = capabilities,
                reasons = reasons,
                unknownCapabilities = unknownCapabilities,
                targetedGrants = targetedGrants
            )
        } catch (t: Throwable) {
            throw IllegalArgumentException("Invalid Permissions.json: ${t.message}", t)
        }
    }

    fun sanitizeReason(raw: Any?): String? {
        if (raw !is String) return null
        val sb = StringBuilder(raw.length.coerceAtMost(MAX_REASON_LENGTH + 16))
        var prevSpace = false
        for (ch in raw) {
            val mapped = when {
                ch == '\r' || ch == '\n' || ch == '\t' -> ' '
                ch < ' ' || ch == '\u007F' -> continue // strip control characters
                ch.isWhitespace() -> ' '
                else -> ch
            }
            if (mapped == ' ') {
                if (!prevSpace && sb.isNotEmpty()) {
                    sb.append(' ')
                }
                prevSpace = true
            } else {
                sb.append(mapped)
                prevSpace = false
            }
            if (sb.length > MAX_REASON_LENGTH + 8) break
        }
        val trimmed = sb.toString().trim()
        if (trimmed.isEmpty()) return null
        return if (trimmed.length > MAX_REASON_LENGTH) {
            trimmed.substring(0, MAX_REASON_LENGTH - 1).trimEnd() + "…"
        } else {
            trimmed
        }
    }

    private fun stripComments(input: String): String {
        val sb = StringBuilder(input.length)
        var inString = false
        var escaped = false
        var i = 0
        while (i < input.length) {
            val c = input[i]
            if (inString) {
                sb.append(c)
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
                i++
                continue
            }

            if (c == '"') {
                inString = true
                sb.append(c)
                i++
                continue
            }

            if (c == '/' && i + 1 < input.length) {
                val next = input[i + 1]
                if (next == '/') {
                    i += 2
                    while (i < input.length && input[i] != '\n') i++
                    continue
                }
                if (next == '*') {
                    i += 2
                    while (i + 1 < input.length && !(input[i] == '*' && input[i + 1] == '/')) i++
                    i = (i + 2).coerceAtMost(input.length)
                    continue
                }
            }

            sb.append(c)
            i++
        }
        return sb.toString()
    }
}

/**
 * Zero-dependency deterministic YAML subset parser for `manifest.yml`.
 * Supports scalar fields, folded (`>`) and literal (`|`) multi-line blocks,
 * nested `links:` maps, inline or bullet `dependencies:` lists, and `scripts:` with optional `core` flag.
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
        var modType = ModType.CONTENT
        var icon: String? = null
        var stableIdentity = ""
        val links = LinkedHashMap<String, String>()
        val dependencies = mutableListOf<String>()
        val constraints = mutableListOf<ModDependencyConstraint>()
        val scripts = mutableListOf<ModScriptEntry>()

        var pendingScriptPath: String? = null
        var pendingScriptCore = false

        fun flushPendingScript() {
            val p = pendingScriptPath?.trim()?.takeIf { it.isNotEmpty() }
            if (p != null) {
                scripts.add(ModScriptEntry(path = p, core = pendingScriptCore))
            }
            pendingScriptPath = null
            pendingScriptCore = false
        }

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
                flushPendingScript()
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
                    "type", "mod_type" -> modType = ModType.fromWireName(rawVal.unquote().trim())
                    "icon", "icon_path", "logo", "logofile" -> {
                        val cleaned = rawVal.unquote().trim()
                        if (cleaned.isNotEmpty() && cleaned != "null" && cleaned != "~") {
                            icon = cleaned
                        }
                    }
                    "stable_id", "stableid", "identity" -> {
                        val cleaned = rawVal.unquote().trim()
                        if (cleaned.isNotEmpty() && cleaned != "null" && cleaned != "~") {
                            stableIdentity = cleaned
                        }
                    }
                    // TDD-035.2 §4.7: `addonsAllowed` opt-out removed; addons always attach.
                    "links" -> {
                        if (rawVal.isEmpty()) {
                            activeSection = "links"
                        }
                    }
                    "scripts" -> {
                        if (rawVal.isEmpty()) {
                            activeSection = "scripts"
                        } else if (rawVal.startsWith("[") && rawVal.endsWith("]")) {
                            val inner = rawVal.substring(1, rawVal.length - 1).trim()
                            if (inner.isNotEmpty()) {
                                inner.split(',')
                                    .map { it.trim().unquote() }
                                    .filter { it.isNotEmpty() }
                                    .forEach { scripts.add(ModScriptEntry(path = it, core = false)) }
                            }
                        } else if (rawVal != "[]" && rawVal != "none" && rawVal != "null") {
                            scripts.add(ModScriptEntry(path = rawVal.unquote().trim(), core = false))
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
                "scripts" -> {
                    if (trimmed.startsWith("-")) {
                        flushPendingScript()
                        val afterDash = trimmed.removePrefix("-").trim()
                        if (afterDash.isNotEmpty()) {
                            if (afterDash.contains(':')) {
                                val sk = afterDash.substringBefore(':').trim().unquote().lowercase()
                                val sv = afterDash.substringAfter(':').trim().unquote()
                                when (sk) {
                                    "path", "file", "script" -> pendingScriptPath = sv
                                    "core" -> pendingScriptCore = sv.equals("true", ignoreCase = true)
                                    else -> pendingScriptPath = afterDash.unquote()
                                }
                            } else {
                                pendingScriptPath = afterDash.unquote()
                            }
                        }
                    } else if (trimmed.contains(':')) {
                        val sk = trimmed.substringBefore(':').trim().unquote().lowercase()
                        val sv = trimmed.substringAfter(':').trim().unquote()
                        when (sk) {
                            "path", "file", "script" -> pendingScriptPath = sv
                            "core" -> pendingScriptCore = sv.equals("true", ignoreCase = true)
                        }
                    }
                }
            }
        }

        flushPendingScript()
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
            type = modType,
            links = links,
            dependencies = dependencies.distinct(),
            dependencyConstraints = constraints,
            permissions = permissions,
            icon = icon,
            scripts = scripts,
            stableIdentity = stableIdentity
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

data class ModLoadResult(
    val modId: String,
    val success: Boolean,
    val registeredSettings: List<String> = emptyList(),
    val errors: List<String> = emptyList(),
    val disabledDueToCoreFailure: Boolean = false
)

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
    val iconBytes: ByteArray? = null,
    val pendingConsent: Boolean = false,
    val pendingEngineConsent: Boolean = false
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
            pendingConsent == other.pendingConsent &&
            pendingEngineConsent == other.pendingEngineConsent &&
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
        result = 31 * result + pendingConsent.hashCode()
        result = 31 * result + pendingEngineConsent.hashCode()
        result = 31 * result + (iconBytes?.contentHashCode() ?: 0)
        return result
    }

    private fun ByteArray?.contentEqualsNullable(other: ByteArray?): Boolean {
        if (this === other) return true
        if (this == null || other == null) return false
        return this.contentEquals(other)
    }
}
