package com.nitrous.tessellate.modding

import android.content.Context
import android.util.Log
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.settings.SettingsIslandLoader
import com.nitrous.tessellate.karmi.dom.KarmiJsonObject as JSONObject
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Central mod registry holding all discovered/loaded mods, dependency states, and
 * persisted enabled/disabled flags (`mods_state.json`).
 *
 * Toggling a mod saves its flag cleanly to disk and raises a `"Restart Required"` notice
 * WITHOUT hot-reloading or unloading active session mods.
 */
class ModRegistry(
    private val context: Context,
    private val luaModRuntime: LuaModRuntime? = null,
    val modsDir: File = ModScanner.resolveModsDir(context),
    val modsStateFile: File = File(WorldSaveManager.getBaseFilesDir(context), MODS_STATE_FILE_NAME)
) {
    private val lock = Any()
    private val _mods = CopyOnWriteArrayList<LoadedMod>()

    val consentStore: ModConsentStore = ModConsentStore(
        File(WorldSaveManager.getBaseFilesDir(context), ModConsentStore.CONSENTS_FILE_NAME)
    ).apply {
        onRevocationChanged = { modId, capability ->
            if (capability == null) {
                luaModRuntime?.revokeAllCapabilities(modId)
            } else {
                luaModRuntime?.revokeCapability(modId, capability)
            }
        }
    }

    val mods: List<LoadedMod>
        get() = _mods.toList()

    private var bootEnabledSnapshot: Map<String, Boolean> = emptyMap()
    private val currentPersistedStates = LinkedHashMap<String, Boolean>()
    private val _pendingRestartModIds = LinkedHashSet<String>()

    @Volatile
    var restartRequired: Boolean = false
        private set

    val pendingRestartModIds: Set<String>
        get() = synchronized(lock) { _pendingRestartModIds.toSet() }

    val restartBannerMessage: String?
        get() = if (restartRequired) RESTART_REQUIRED_BANNER else null

    var onRestartStateChanged: (() -> Unit)? = null

    fun initializeAndLoadAll(): List<LoadedMod> {
        ModScanner.ensureModsDirectory(modsDir)
        val persistedStates = readModsState(modsStateFile).toMutableMap()
        val discovered = ModScanner.scanModsDirectory(modsDir)

        val seenIds = HashSet<String>()
        val scannedFolderPaths = HashSet<String>()
        val validPackages = mutableListOf<DiscoveredModPackage>()
        val initialEntries = mutableListOf<LoadedMod>()

        for (pkg in discovered) {
            if (pkg.format == ModPackageFormat.FOLDER) {
                scannedFolderPaths.add(pkg.sourceFile.absolutePath)
            }
            val manifest = pkg.manifest
            if (manifest == null || pkg.scanError != null) {
                val fallbackId = pkg.sourceFile.nameWithoutExtension.ifBlank { pkg.sourceFile.name }
                initialEntries.add(
                    LoadedMod(
                        manifest = ModManifest(id = fallbackId, name = fallbackId),
                        format = pkg.format,
                        sourceFile = pkg.sourceFile,
                        status = pkg.scanErrorStatus ?: ModStatus.ERROR_INVALID_MANIFEST,
                        isEnabled = false,
                        isLoadedInSession = false,
                        errorMessage = pkg.scanError ?: "Invalid mod manifest",
                        hasPermissionsJson = pkg.hasPermissionsJson,
                        hasConfigJson = pkg.hasConfigJson,
                        configJsonText = pkg.configJsonText,
                        iconBytes = pkg.iconBytes
                    )
                )
            } else if (!seenIds.add(manifest.id)) {
                initialEntries.add(
                    LoadedMod(
                        manifest = manifest,
                        format = pkg.format,
                        sourceFile = pkg.sourceFile,
                        status = ModStatus.ERROR_DUPLICATE_ID,
                        isEnabled = false,
                        isLoadedInSession = false,
                        errorMessage = "Duplicate mod ID '${manifest.id}'.",
                        hasPermissionsJson = pkg.hasPermissionsJson,
                        hasConfigJson = pkg.hasConfigJson,
                        configJsonText = pkg.configJsonText,
                        iconBytes = pkg.iconBytes
                    )
                )
            } else {
                validPackages.add(pkg)
                if (!persistedStates.containsKey(manifest.id)) {
                    persistedStates[manifest.id] = true
                }
            }
        }

        val resolution = ModDependencyResolver.resolve(validPackages, persistedStates)
        val pkgById = validPackages.associateBy { it.manifest!!.id }
        val loadedById = LinkedHashMap<String, LoadedMod>()

        // 1. Execute enabled & dependency-satisfied mods in topological order
        for (modId in resolution.loadOrderIds) {
            val pkg = pkgById[modId] ?: continue
            val manifest = pkg.manifest ?: continue
            val enabled = persistedStates[modId] ?: true
            val needsConsent = (manifest.permissions.capabilities.isNotEmpty() || manifest.permissions.targetedGrants.isNotEmpty()) &&
                consentStore.requiresConsent(
                    manifest.id,
                    manifest.permissions.capabilities,
                    manifest.permissions.targetedGrants
                )
            val pendingEngine = needsConsent && manifest.hasEngineCapabilities()

            var luaResult: ModLoadResult? = null
            var finalStatus = if (needsConsent) ModStatus.DISABLED else ModStatus.LOADED
            var errorMsg: String? = null
            var loadedInSession = false

            if (!needsConsent && enabled && (pkg.luaSource.isNotBlank() || pkg.discoveredScripts.isNotEmpty())) {
                val rt = luaModRuntime
                if (rt != null) {
                    luaResult = rt.loadMod(
                        modId = manifest.id,
                        luaSource = pkg.luaSource,
                        displayName = manifest.name,
                        autoApproveDeclared = false,
                        manifestPermissions = manifest.permissions,
                        scripts = pkg.discoveredScripts,
                        modType = manifest.type,
                        manifestTypeLocked = true,
                        stableIdentity = manifest.effectiveStableIdentity()
                    )
                    if (luaResult.success) {
                        loadedInSession = true
                        if (pkg.sourceFile.isDirectory) {
                            SettingsIslandLoader.loadModIslandInto(manifest.id, pkg.sourceFile, rt.settingsIslandRegistry)
                        }
                    } else {
                        finalStatus = ModStatus.ERROR_LOAD_FAILED
                        errorMsg = luaResult.errors.firstOrNull() ?: "Failed loading ${manifest.name}"
                    }
                } else {
                    loadedInSession = true
                }
            } else if (!needsConsent && enabled) {
                loadedInSession = true
                if (pkg.sourceFile.isDirectory) {
                    luaModRuntime?.let { rt ->
                        SettingsIslandLoader.loadModIslandInto(manifest.id, pkg.sourceFile, rt.settingsIslandRegistry)
                    }
                }
            }

            loadedById[modId] = LoadedMod(
                manifest = manifest,
                format = pkg.format,
                sourceFile = pkg.sourceFile,
                status = finalStatus,
                isEnabled = if (needsConsent) false else enabled,
                isLoadedInSession = loadedInSession,
                errorMessage = errorMsg,
                hasPermissionsJson = pkg.hasPermissionsJson,
                luaLoadResult = luaResult,
                hasConfigJson = pkg.hasConfigJson,
                configJsonText = pkg.configJsonText,
                iconBytes = pkg.iconBytes,
                pendingConsent = needsConsent,
                pendingEngineConsent = pendingEngine
            )
        }

        // 2. Record disabled / error mods preserving discovery order
        val allResolved = mutableListOf<LoadedMod>()
        allResolved.addAll(initialEntries)
        for (pkg in validPackages) {
            val manifest = pkg.manifest ?: continue
            val modId = manifest.id
            val existing = loadedById[modId]
            if (existing != null) {
                allResolved.add(existing)
                continue
            }
            val depState = resolution.resultsById[modId]
            val enabled = persistedStates[modId] ?: true
            val needsConsent = (manifest.permissions.capabilities.isNotEmpty() || manifest.permissions.targetedGrants.isNotEmpty()) &&
                consentStore.requiresConsent(
                    manifest.id,
                    manifest.permissions.capabilities,
                    manifest.permissions.targetedGrants
                )
            val pendingEngine = needsConsent && manifest.hasEngineCapabilities()
            allResolved.add(
                LoadedMod(
                    manifest = manifest,
                    format = pkg.format,
                    sourceFile = pkg.sourceFile,
                    status = depState?.status ?: if (needsConsent || !enabled) ModStatus.DISABLED else ModStatus.ERROR_LOAD_FAILED,
                    isEnabled = if (needsConsent) false else enabled,
                    isLoadedInSession = false,
                    missingDependencies = depState?.missingDependencies.orEmpty(),
                    errorMessage = depState?.errorMessage,
                    hasPermissionsJson = pkg.hasPermissionsJson,
                    hasConfigJson = pkg.hasConfigJson,
                    configJsonText = pkg.configJsonText,
                    iconBytes = pkg.iconBytes,
                    pendingConsent = needsConsent,
                    pendingEngineConsent = pendingEngine
                )
            )
        }

        // Also support any legacy folders containing `.lua` scripts without manifest.yml
        luaModRuntime?.loadLegacyFoldersExcluding(modsDir, scannedFolderPaths)

        synchronized(lock) {
            _mods.clear()
            _mods.addAll(allResolved)
            currentPersistedStates.clear()
            currentPersistedStates.putAll(persistedStates)
            bootEnabledSnapshot = validPackages.associate { it.manifest!!.id to (persistedStates[it.manifest.id] ?: true) }
            _pendingRestartModIds.clear()
            restartRequired = false
        }

        onRestartStateChanged?.invoke()
        return mods
    }

    fun toggleMod(id: String, enabled: Boolean): Boolean {
        val cleanId = id.trim()
        var found = false
        var changedRestartState = false

        synchronized(lock) {
            val idx = _mods.indexOfFirst { it.manifest.id == cleanId }
            if (idx < 0) return false
            found = true

            val current = _mods[idx]
            if (!enabled) {
                consentStore.clearSessionGrant(cleanId)
            }
            if (current.isEnabled != enabled) {
                // Persist toggled flag WITHOUT hot-reloading or changing active session status!
                _mods[idx] = current.copy(isEnabled = enabled)
            }
            currentPersistedStates[cleanId] = enabled
            writeModsState(modsStateFile, currentPersistedStates)

            val bootEnabled = bootEnabledSnapshot[cleanId] ?: true
            if (enabled != bootEnabled) {
                _pendingRestartModIds.add(cleanId)
            } else {
                _pendingRestartModIds.remove(cleanId)
            }

            val nextRestart = _pendingRestartModIds.isNotEmpty()
            changedRestartState = (nextRestart != restartRequired)
            restartRequired = nextRestart
        }

        if (found) {
            if (changedRestartState || restartRequired) {
                onRestartStateChanged?.invoke()
            } else {
                onRestartStateChanged?.invoke()
            }
        }
        return found
    }

    fun grantConsent(id: String): Boolean {
        val cleanId = id.trim()
        val mod = getMod(cleanId) ?: return false
        val caps = mod.manifest.permissions.capabilities
        val grants = mod.manifest.permissions.targetedGrants
        val wasPendingEngine = mod.pendingEngineConsent
        consentStore.recordConsent(cleanId, caps, grants)
        luaModRuntime?.restoreCapabilities(cleanId, mod.manifest.permissions)
        synchronized(lock) {
            val idx = _mods.indexOfFirst { it.manifest.id == cleanId }
            if (idx >= 0) {
                val cur = _mods[idx]
                _mods[idx] = cur.copy(pendingConsent = false, pendingEngineConsent = false)
            }
        }
        val toggled = toggleMod(cleanId, true)
        if (wasPendingEngine) {
            synchronized(lock) {
                _pendingRestartModIds.add(cleanId)
                restartRequired = true
            }
            onRestartStateChanged?.invoke()
        }
        return toggled
    }

    fun denyConsent(id: String): Boolean {
        val cleanId = id.trim()
        val mod = getMod(cleanId) ?: return false
        consentStore.recordDenied(cleanId)
        for (cap in mod.manifest.permissions.capabilities) {
            luaModRuntime?.dispatchConsentChanged(cleanId, cap, false)
        }
        synchronized(lock) {
            val idx = _mods.indexOfFirst { it.manifest.id == cleanId }
            if (idx >= 0) {
                val cur = _mods[idx]
                _mods[idx] = cur.copy(pendingConsent = false, pendingEngineConsent = false)
            }
        }
        return toggleMod(cleanId, false)
    }

    fun setConsentPersistence(modId: String, persist: Boolean): Boolean {
        val cleanId = modId.trim()
        val mod = getMod(cleanId) ?: return false
        consentStore.setConsentPersistence(cleanId, persist, mod.manifest.permissions.capabilities)
        return true
    }

    fun getPendingEngineConsentMod(): LoadedMod? = _mods.firstOrNull { it.pendingEngineConsent }

    fun revokeCapability(id: String, capability: String): Boolean {
        val cleanId = id.trim()
        getMod(cleanId) ?: return false
        consentStore.revokeCapability(cleanId, capability)
        synchronized(lock) {
            val idx = _mods.indexOfFirst { it.manifest.id == cleanId }
            if (idx >= 0) {
                val cur = _mods[idx]
                _mods[idx] = cur.copy(pendingConsent = true)
            }
        }
        onRestartStateChanged?.invoke()
        return true
    }

    fun getAllMods(): List<LoadedMod> = _mods.toList()

    fun getMod(id: String): LoadedMod? = _mods.firstOrNull { it.manifest.id == id }

    fun getLoadedMods(): List<LoadedMod> = _mods.filter { it.status == ModStatus.LOADED }

    fun getErrorMods(): List<LoadedMod> = _mods.filter { it.status.isErrorStatus() }

    fun getMissingDependencyMods(): List<LoadedMod> = _mods.filter { it.status == ModStatus.ERROR_MISSING_DEPENDENCY }

    fun readModsState(file: File = modsStateFile): Map<String, Boolean> {
        if (!file.isFile) return emptyMap()
        return try {
            val text = file.readText(Charsets.UTF_8).trim()
            if (text.isEmpty()) return emptyMap()
            val root = JSONObject(text)
            val enabledObj = root.optJSONObject("enabled") ?: root
            val map = LinkedHashMap<String, Boolean>()
            val keys = enabledObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = enabledObj.opt(k)
                if (v is Boolean) {
                    map[k] = v
                }
            }
            map
        } catch (t: Throwable) {
            Log.w(TAG, "Failed reading mods_state.json at ${file.absolutePath}", t)
            emptyMap()
        }
    }

    private fun writeModsState(file: File, states: Map<String, Boolean>) {
        try {
            file.parentFile?.mkdirs()
            val root = JSONObject()
            for ((k, v) in states.toSortedMap()) {
                root.put(k, v)
            }
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(root.toString(2), Charsets.UTF_8)
            if (file.exists() && !file.delete()) {
                Log.w(TAG, "Could not remove old ${file.name} before atomic replace")
            }
            if (!tmp.renameTo(file)) {
                file.writeText(root.toString(2), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed writing mods_state.json", t)
        }
    }

    companion object {
        private const val TAG = "ModLoader.Registry"
        const val MODS_STATE_FILE_NAME = "mods_state.json"
        const val RESTART_REQUIRED_BANNER = "Restart Required"
    }
}
