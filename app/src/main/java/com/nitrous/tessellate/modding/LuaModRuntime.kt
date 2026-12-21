package com.nitrous.tessellate.modding

import android.os.Build
import android.util.Log
import com.nitrous.tessellate.command.CommandRegistry
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.entity.ItemDropEntity
import com.nitrous.tessellate.math.Vec3
import com.nitrous.tessellate.player.attribute.AttributeModifier
import com.nitrous.tessellate.player.attribute.AttributeOperation
import com.nitrous.tessellate.player.attribute.AttributeRegistry
import com.nitrous.tessellate.registry.DynamicContentLoader
import com.nitrous.tessellate.registry.GameRegistries
import com.nitrous.tessellate.save.EntityPersistenceRegistry
import com.nitrous.tessellate.save.SavedEntityData
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.worldgen.WorldGenRegistry
import com.nitrous.tessellate.settings.ReferenceActionResult
import com.nitrous.tessellate.settings.ReferenceOrigin
import com.nitrous.tessellate.settings.ReferenceValueType
import com.nitrous.tessellate.settings.SelectorOption
import com.nitrous.tessellate.settings.SettingCategory
import com.nitrous.tessellate.settings.SettingControlType
import com.nitrous.tessellate.settings.SettingDefinition
import com.nitrous.tessellate.settings.SettingScreenTarget
import com.nitrous.tessellate.settings.SettingsRegistry
import com.nitrous.tessellate.world.BlockPos
import com.nitrous.tessellate.world.BlockType
import com.nitrous.tessellate.world.Chunk
import com.nitrous.tessellate.world.TypedValue
import org.json.JSONArray
import org.json.JSONObject
import org.luaj.vm2.BudgetExceededLuaError
import org.luaj.vm2.Globals
import org.luaj.vm2.LoadState
import org.luaj.vm2.LuaError
import org.luaj.vm2.LuaFunction
import org.luaj.vm2.LuaTable
import org.luaj.vm2.LuaValue
import org.luaj.vm2.UraniumMeter
import org.luaj.vm2.Varargs
import org.luaj.vm2.compiler.LuaC
import org.luaj.vm2.lib.BaseLib
import org.luaj.vm2.lib.Bit32Lib
import org.luaj.vm2.lib.CoroutineLib
import org.luaj.vm2.lib.MathLib
import org.luaj.vm2.lib.OneArgFunction
import org.luaj.vm2.lib.StringLib
import org.luaj.vm2.lib.TableLib
import org.luaj.vm2.lib.TwoArgFunction
import org.luaj.vm2.lib.VarArgFunction
import org.luaj.vm2.lib.ZeroArgFunction
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.sqrt

/**
 * Specialized [LuaError] thrown on permission denials so Section 6's rule holds:
 * permission denials never trigger `core` script disablement.
 */
class PermissionDeniedLuaError(message: String) : LuaError(message)

data class ScriptExecutionState(
    val modId: String,
    val scriptPath: String,
    val globals: Globals,
    @Volatile var isCore: Boolean,
    @Volatile var isKilled: Boolean = false,
    @Volatile var remainingBudget: Int = UraniumMeter.DEFAULT_BUDGET,
    @Volatile var instructionsSinceHook: Int = 0,
    @Volatile var lastError: String? = null
) {
    val onLoadCallbacks = CopyOnWriteArrayList<LuaFunction>()
    val onTickCallbacks = CopyOnWriteArrayList<LuaFunction>()
    val onBlockBrokenCallbacks = CopyOnWriteArrayList<LuaFunction>()
    val onPlayerInteractCallbacks = CopyOnWriteArrayList<LuaFunction>()
    @Volatile var explicitOnLoadRegistered: Boolean = false
    @Volatile var explicitOnTickRegistered: Boolean = false
    @Volatile var explicitOnBlockBrokenRegistered: Boolean = false
    @Volatile var explicitOnPlayerInteractRegistered: Boolean = false
}

data class ModLoadResult(
    val modId: String,
    val success: Boolean,
    val permissionRecord: ModPermissionRecord,
    val registeredSettings: List<String> = emptyList(),
    val errors: List<String> = emptyList(),
    val disabledDueToCoreFailure: Boolean = false
)

/**
 * Consent-based, instruction-budgeted LuaKT runtime (`:luakt` fork).
 *
 * Enforces:
 * - Explicit standard library allowlist (`BaseLib`, `StringLib`, `MathLib`, `TableLib`,
 *   `CoroutineLib`, `Bit32Lib`, `TessellateOsLib`, `TessellateIoLib`)
 * - Uranium 500-instruction callback budget via [UraniumMeter] (C-1)
 * - Strict zero-Java-exposure C-2 isolation (primitives & freshly constructed LuaTables only)
 * - Capability enforcement for `world.*`, `player.*`, `camera.*`, `os.*`, `io.*`, `content.*`
 * - `core` & `tessellate.iAmCritical()` failure isolation (non-permission failures only)
 * - Persistent per-mod scratchpads with strict C-6 cycle/depth/entry/size guards
 * - Mutex-serialized dynamic content registration with C-7 validation & atomic writes
 */
class LuaModRuntime(
    private val engine: TessellateEngine,
    val settingsRegistry: SettingsRegistry = engine.settingsRegistry,
    val permissionManager: ModPermissionManager = ModPermissionManager()
) {
    private val modScripts = ConcurrentHashMap<String, CopyOnWriteArrayList<ScriptExecutionState>>()
    private val modDisabled = ConcurrentHashMap<String, Boolean>()
    private val modErrors = ConcurrentHashMap<String, CopyOnWriteArrayList<String>>()
    private val modManifestPermissions = ConcurrentHashMap<String, ModManifestPermissions>()
    private val modTypes = ConcurrentHashMap<String, ModType>()
    private val modTypeLocked = ConcurrentHashMap<String, Boolean>()
    private val modAutoApproveDeclared = ConcurrentHashMap<String, Boolean>()
    private val modHasExplicitPermissions = ConcurrentHashMap<String, Boolean>()
    private val modDisplayNames = ConcurrentHashMap<String, String>()
    private val revokedCapabilitiesByMod = ConcurrentHashMap<String, MutableSet<String>>()
    private val modScratchpads = ConcurrentHashMap<String, LuaTable>()
    private val worldScratchpads = ConcurrentHashMap<String, LuaTable>()
    private val activeSettingsByMod = ConcurrentHashMap<String, MutableList<String>>()
    private val activeWorldLock = Any()

    @Volatile
    private var activeWorldId: String? = null

    val loggingManager: ModLoggingManager = ModLoggingManager(
        baseFilesDir = WorldSaveManager.getBaseFilesDir(engine.appContext)
    )

    val filesystemAuthorizer: ModFilesystemAuthorizer by lazy {
        val baseFilesDir = WorldSaveManager.getBaseFilesDir(engine.appContext)
        val internalFilesDir = engine.appContext.filesDir
        val modsDir = File(baseFilesDir, ModScanner.MODS_DIR_NAME)
        ModFilesystemAuthorizer(
            baseFilesDir = baseFilesDir,
            internalFilesDir = internalFilesDir,
            modsDir = modsDir
        )
    }

    private val dynamicContentMutex = Any()
    private val dynamicSessionCounts = HashMap<String, Int>()
    private val dynamicRegisteredIds = HashSet<String>()
    private var dynamicIdsInitialized = false

    /** Optional listener invoked when a `core: true` / `iAmCritical()` failure disables a mod. */
    @Volatile
    var onModDisabledByCoreError: ((String, String) -> Unit)? = null

    fun loadModsFromDisk(): List<ModLoadResult> {
        val modsDir = File(WorldSaveManager.getBaseFilesDir(engine.appContext), "mods")
        return loadLegacyFoldersExcluding(modsDir, emptySet())
    }

    internal fun loadLegacyFoldersExcluding(
        modsDir: File,
        excludedFolderPaths: Set<String>
    ): List<ModLoadResult> {
        if (!modsDir.exists() || !modsDir.isDirectory) return emptyList()

        val modDirs = modsDir.listFiles { f -> f.isDirectory }?.sortedBy { it.name }.orEmpty()
        val results = mutableListOf<ModLoadResult>()
        for (dir in modDirs) {
            if (excludedFolderPaths.contains(dir.absolutePath)) continue
            if (dir.name.startsWith(".")) continue
            val luaFiles = dir.listFiles { f -> f.isFile && f.name.endsWith(".lua", ignoreCase = true) }
                ?.sortedWith(compareBy<File> { it.name != "init.lua" }.thenBy { it.name })
                .orEmpty()
            if (luaFiles.isEmpty()) continue

            val scriptSources = luaFiles.map { ModScriptSource(path = it.name, source = it.readText(Charsets.UTF_8), core = false) }
            val permsFile = File(dir, "permissions.yml")
            val permsText = if (permsFile.isFile) permsFile.readText(Charsets.UTF_8) else null
            results.add(
                loadMod(
                    modId = dir.name,
                    luaSource = scriptSources.joinToString("\n") { it.source },
                    permissionsYml = permsText,
                    displayName = dir.name,
                    autoApproveDeclared = false,
                    manifestPermissions = null,
                    scripts = scriptSources
                )
            )
        }
        return results
    }

    fun loadMod(
        modId: String,
        luaSource: String,
        permissionsYml: String? = null,
        displayName: String = modId,
        autoApproveDeclared: Boolean = true,
        manifestPermissions: ModManifestPermissions? = null,
        scripts: List<ModScriptSource>? = null,
        modType: ModType = ModType.CONTENT,
        manifestTypeLocked: Boolean = false
    ): ModLoadResult {
        val cleanModId = modId.trim()
        require(cleanModId.isNotEmpty()) { "modId must not be blank" }

        settingsRegistry.unregisterMod(cleanModId)
        val errors = CopyOnWriteArrayList<String>()
        modErrors[cleanModId] = errors
        modDisabled[cleanModId] = false
        revokedCapabilitiesByMod.remove(cleanModId)
        modDisplayNames[cleanModId] = displayName.ifBlank { cleanModId }
        modTypes[cleanModId] = modType
        modTypeLocked[cleanModId] = manifestTypeLocked
        modAutoApproveDeclared[cleanModId] = autoApproveDeclared
        modHasExplicitPermissions[cleanModId] = (manifestPermissions != null)
        if (manifestPermissions != null) {
            modManifestPermissions[cleanModId] = manifestPermissions
        } else {
            modManifestPermissions.remove(cleanModId)
        }

        val resolvedScripts = when {
            !scripts.isNullOrEmpty() -> scripts
            luaSource.isNotBlank() -> listOf(ModScriptSource(path = "init.lua", source = luaSource, core = false))
            else -> emptyList()
        }

        val combinedSource = if (luaSource.isNotBlank()) luaSource else resolvedScripts.joinToString("\n") { it.source }

        val permRecord = permissionManager.inspectAndRegisterMod(
            modId = cleanModId,
            displayName = displayName,
            luaSource = combinedSource,
            permissionsYmlText = permissionsYml,
            autoApproveDeclared = autoApproveDeclared,
            allowedCapabilities = manifestPermissions?.capabilities.orEmpty()
        )

        if (permRecord.disallowedTokens.isNotEmpty()) {
            errors.add("Blocked forbidden sandbox tokens: ${permRecord.disallowedTokens.joinToString(", ")}")
        }

        val registeredSettings = mutableListOf<String>()
        activeSettingsByMod[cleanModId] = registeredSettings

        // Load or initialize persistent scratchpad (and active world scratchpad if a world is open)
        modScratchpads[cleanModId] = loadScratchpadFromDisk(cleanModId)
        getActiveWorldId()?.let { wId ->
            synchronized(activeWorldLock) {
                worldScratchpads[cleanModId] = loadWorldScratchpadFromDisk(wId, cleanModId)
            }
        }

        val scriptList = CopyOnWriteArrayList<ScriptExecutionState>()
        modScripts[cleanModId] = scriptList

        var disabledByCore = false
        var anyFatalFailure = false

        for (scriptEntry in resolvedScripts) {
            if (modDisabled[cleanModId] == true) break

            lateinit var scriptState: ScriptExecutionState
            val globals = createSandboxedGlobals(
                modId = cleanModId,
                registeredSettings = registeredSettings,
                errors = errors,
                scriptStateProvider = { scriptState }
            )
            scriptState = ScriptExecutionState(
                modId = cleanModId,
                scriptPath = scriptEntry.path,
                globals = globals,
                isCore = scriptEntry.core
            )
            scriptList.add(scriptState)

            // 1. Execute top-level script chunk (500 instructions)
            val topOk = runScriptCallback(scriptState, errors) {
                val chunk = globals.load(scriptEntry.source, "$cleanModId/${scriptEntry.path}")
                chunk.call()
            }

            if (modDisabled[cleanModId] == true) {
                disabledByCore = true
                anyFatalFailure = true
                break
            }
            if (!topOk && !scriptState.isKilled) {
                // Permission denial on top-level kept script alive; record non-core status
            } else if (!topOk) {
                anyFatalFailure = true
            }

            // 2. Run onLoad callback(s) with a fresh 500-instruction Uranium budget
            if (!scriptState.isKilled && modDisabled[cleanModId] != true) {
                val onLoadFns = if (scriptState.explicitOnLoadRegistered) {
                    scriptState.onLoadCallbacks.toList()
                } else {
                    val globalOnLoad = globals.get("onLoad")
                    if (globalOnLoad.isfunction()) listOf(globalOnLoad.checkfunction()) else emptyList()
                }
                for (fn in onLoadFns) {
                    if (scriptState.isKilled || modDisabled[cleanModId] == true) break
                    val loadOk = runScriptCallback(scriptState, errors) {
                        fn.call()
                    }
                    if (modDisabled[cleanModId] == true) {
                        disabledByCore = true
                        anyFatalFailure = true
                        break
                    }
                    if (!loadOk && scriptState.isKilled) {
                        anyFatalFailure = true
                    }
                }
            }
        }

        // If a core script failed (or all scripts failed fatally with no alive instances when core=true), disable mod
        val allSuccess = !disabledByCore && !anyFatalFailure && errors.isEmpty()
        return ModLoadResult(
            modId = cleanModId,
            success = allSuccess,
            permissionRecord = permRecord,
            registeredSettings = registeredSettings.toList(),
            errors = errors.toList(),
            disabledDueToCoreFailure = disabledByCore
        )
    }

    /**
     * Executes an inline Lua snippet inside an already loaded mod's primary active [ScriptExecutionState],
     * or returns [LuaValue.NIL] if killed/disabled.
     */
    fun evalInMod(modId: String, snippet: String): LuaValue {
        if (modDisabled[modId] == true) {
            throw IllegalStateException("Mod '$modId' is disabled.")
        }
        val state = modScripts[modId]?.firstOrNull { !it.isKilled }
            ?: throw IllegalArgumentException("Mod '$modId' has no active script instance.")
        val errors = modErrors[modId] ?: CopyOnWriteArrayList()
        var out: LuaValue = LuaValue.NIL
        var thrown: Throwable? = null
        runScriptCallback(state, errors, rethrowToCaller = { thrown = it }) {
            out = state.globals.load(snippet, "$modId:eval").call()
        }
        thrown?.let { throw it }
        return out
    }

    fun getScriptStates(modId: String): List<ScriptExecutionState> {
        return modScripts[modId]?.toList().orEmpty()
    }

    fun isModDisabled(modId: String): Boolean = modDisabled[modId] == true

    /**
     * Dispatches `onTick(deltaTimeSeconds)` across all loaded, non-killed scripts in deterministic order.
     */
    fun dispatchTick(deltaTimeSeconds: Float) {
        if (!deltaTimeSeconds.isFinite()) return
        for (modId in modScripts.keys.sorted()) {
            if (modDisabled[modId] == true) continue
            val states = modScripts[modId] ?: continue
            val errors = modErrors[modId] ?: continue
            for (state in states) {
                if (state.isKilled || modDisabled[modId] == true) continue
                val callbacks = if (state.explicitOnTickRegistered) {
                    state.onTickCallbacks.toList()
                } else {
                    val fn = state.globals.get("onTick")
                    if (fn.isfunction()) listOf(fn.checkfunction()) else emptyList()
                }
                for (fn in callbacks) {
                    if (state.isKilled || modDisabled[modId] == true) break
                    runScriptCallback(state, errors) {
                        fn.call(LuaValue.valueOf(deltaTimeSeconds.toDouble()))
                    }
                }
            }
        }
    }

    /**
     * Dispatches `onBlockBroken(x, y, z, blockId)` across all active scripts.
     */
    fun dispatchBlockBroken(x: Long, y: Long, z: Long, blockId: String) {
        for (modId in modScripts.keys.sorted()) {
            if (modDisabled[modId] == true) continue
            val states = modScripts[modId] ?: continue
            val errors = modErrors[modId] ?: continue
            for (state in states) {
                if (state.isKilled || modDisabled[modId] == true) continue
                val callbacks = if (state.explicitOnBlockBrokenRegistered) {
                    state.onBlockBrokenCallbacks.toList()
                } else {
                    val fn = state.globals.get("onBlockBroken")
                    if (fn.isfunction()) listOf(fn.checkfunction()) else emptyList()
                }
                for (fn in callbacks) {
                    if (state.isKilled || modDisabled[modId] == true) break
                    runScriptCallback(state, errors) {
                        fn.invoke(
                            LuaValue.varargsOf(
                                arrayOf(
                                    LuaValue.valueOf(x.toDouble()),
                                    LuaValue.valueOf(y.toDouble()),
                                    LuaValue.valueOf(z.toDouble()),
                                    LuaValue.valueOf(blockId)
                                )
                            )
                        )
                    }
                }
            }
        }
    }

    /**
     * Dispatches `onPlayerInteract(x, y, z, face, itemId)`.
     * Returning `false` from any script callback cancels the interaction.
     */
    fun dispatchPlayerInteract(x: Long, y: Long, z: Long, face: String, itemId: String): Boolean {
        var allowed = true
        for (modId in modScripts.keys.sorted()) {
            if (modDisabled[modId] == true) continue
            val states = modScripts[modId] ?: continue
            val errors = modErrors[modId] ?: continue
            for (state in states) {
                if (state.isKilled || modDisabled[modId] == true) continue
                val callbacks = if (state.explicitOnPlayerInteractRegistered) {
                    state.onPlayerInteractCallbacks.toList()
                } else {
                    val fn = state.globals.get("onPlayerInteract")
                    if (fn.isfunction()) listOf(fn.checkfunction()) else emptyList()
                }
                for (fn in callbacks) {
                    if (state.isKilled || modDisabled[modId] == true) break
                    runScriptCallback(state, errors) {
                        val res = fn.invoke(
                            LuaValue.varargsOf(
                                arrayOf(
                                    LuaValue.valueOf(x.toDouble()),
                                    LuaValue.valueOf(y.toDouble()),
                                    LuaValue.valueOf(z.toDouble()),
                                    LuaValue.valueOf(face),
                                    LuaValue.valueOf(itemId)
                                )
                            )
                        ).arg1()
                        if (res.isboolean() && !res.toboolean()) {
                            allowed = false
                        }
                    }
                }
            }
        }
        return allowed
    }

    private inline fun runScriptCallback(
        state: ScriptExecutionState,
        errors: CopyOnWriteArrayList<String>,
        noinline rethrowToCaller: ((Throwable) -> Unit)? = null,
        budget: Int = UraniumMeter.DEFAULT_BUDGET,
        crossinline block: () -> Unit
    ): Boolean {
        if (state.isKilled || modDisabled[state.modId] == true) return false
        val meter = state.globals.uraniumMeter
        meter.beginCallback(budget)
        return try {
            block()
            true
        } catch (t: Throwable) {
            val isPermissionDenial = isPermissionDenialError(t)
            val msg = t.message ?: t::class.java.simpleName
            errors.add("Lua error in mod '${state.modId}' (${state.scriptPath}): $msg")
            state.lastError = msg
            Log.w(TAG, "Lua error in '${state.modId}/${state.scriptPath}': $msg", t)

            if (!isPermissionDenial) {
                // Kill this script instance on runtime error or budget exceedance
                killScriptInstance(state)
                if (state.isCore) {
                    disableModDueToCoreFailure(state.modId, msg)
                }
            }

            rethrowToCaller?.invoke(t)
            false
        } finally {
            meter.endCallback()
            state.remainingBudget = meter.remainingBudget
            state.instructionsSinceHook = meter.instructionsSinceHook
        }
    }

    private fun isPermissionDenialError(t: Throwable): Boolean {
        if (t is PermissionDeniedLuaError || t is SecurityException) return true
        val msg = t.message ?: return false
        return msg.contains("Permission Denied", ignoreCase = true)
    }

    private fun killScriptInstance(state: ScriptExecutionState) {
        state.isKilled = true
        state.onLoadCallbacks.clear()
        state.onTickCallbacks.clear()
        state.onBlockBrokenCallbacks.clear()
        state.onPlayerInteractCallbacks.clear()
    }

    private fun disableModDueToCoreFailure(modId: String, reason: String) {
        if (modDisabled.put(modId, true) != true) {
            modScripts[modId]?.forEach { killScriptInstance(it) }
            settingsRegistry.unregisterMod(modId)
            onModDisabledByCoreError?.invoke(modId, reason)
        }
    }

    fun hasCapability(modId: String, capability: String): Boolean {
        val cleanCap = capability.trim()
        if (!ModCapabilities.isKnownCapability(cleanCap)) return false
        if (ModCapabilities.isEngineCapability(cleanCap) && getModType(modId) != ModType.ENGINE) {
            return false
        }
        val revoked = revokedCapabilitiesByMod[modId]
        if (revoked != null && (revoked.contains(REVOKED_ALL_MARKER) || revoked.contains(cleanCap))) {
            return false
        }
        return modManifestPermissions[modId]?.hasCapability(cleanCap) == true
    }

    fun getModType(modId: String): ModType = modTypes[modId] ?: ModType.CONTENT

    /**
     * Runtime revocation is strictly forbidden (TDD-033.5 Part E3).
     * Permissions cannot be revoked while the game is running; a restart is required.
     */
    fun revokeCapability(modId: String, capability: String) {
        Log.w(TAG, "Blocked runtime revocation of '$capability' for mod '$modId'; restart required.")
        throw IllegalStateException(
            "Runtime permission revocation is forbidden for '$modId' ('$capability'). Restart the game to change permissions."
        )
    }

    /**
     * Runtime revocation is strictly forbidden (TDD-033.5 Part E3).
     * Permissions cannot be revoked while the game is running; a restart is required.
     */
    fun revokeAllCapabilities(modId: String) {
        Log.w(TAG, "Blocked runtime revocation of all capabilities for mod '$modId'; restart required.")
        throw IllegalStateException(
            "Runtime permission revocation is forbidden for '$modId'. Restart the game to change permissions."
        )
    }

    fun restoreCapabilities(modId: String, permissions: ModManifestPermissions) {
        revokedCapabilitiesByMod.remove(modId)
        modManifestPermissions[modId] = permissions
    }

    private fun requireCapability(modId: String, capability: String) {
        if (!hasCapability(modId, capability)) {
            throw PermissionDeniedLuaError("Permission Denied: $capability required.")
        }
    }

    private fun requireEngineCapability(modId: String, capability: String) {
        if (getModType(modId) != ModType.ENGINE) {
            throw PermissionDeniedLuaError("Permission Denied: type = \"engine\" manifest required for $capability.")
        }
        if (!hasCapability(modId, capability)) {
            throw PermissionDeniedLuaError("Permission Denied: $capability required.")
        }
    }

    private fun createSandboxedGlobals(
        modId: String,
        registeredSettings: MutableList<String>,
        errors: CopyOnWriteArrayList<String>,
        scriptStateProvider: () -> ScriptExecutionState
    ): Globals {
        val globals = Globals()
        val baseFilesDir = WorldSaveManager.getBaseFilesDir(engine.appContext)
        val internalFilesDir = engine.appContext.filesDir
        val modsDir = File(baseFilesDir, ModScanner.MODS_DIR_NAME)

        // Explicit TDD-031 / TDD-032.5 standard library allowlist ONLY
        globals.load(BaseLib())
        globals.load(StringLib())
        globals.load(MathLib())
        globals.load(TableLib())
        globals.load(CoroutineLib())
        globals.load(Bit32Lib())
        globals.load(
            TessellateOsLib(
                hasOsQuit = { hasCapability(modId, ModCapabilities.OS_QUIT) },
                onQuitRequested = { engine.requestGracefulQuit() },
                hasOsInfoRead = { hasCapability(modId, ModCapabilities.OS_INFO_READ) },
                osInfoProvider = { buildOsInfoLuaTable() }
            )
        )
        globals.load(
            TessellateIoLib(
                modId = modId,
                baseFilesDir = baseFilesDir,
                internalFilesDir = internalFilesDir,
                modsDir = modsDir,
                hasCapability = { cap -> hasCapability(modId, cap) },
                authorizer = filesystemAuthorizer
            )
        )
        LoadState.install(globals)
        LuaC.install(globals)

        // Explicitly strip blocked globals (never load PackageLib, LuajavaLib, DebugLib)
        globals.set("dofile", LuaValue.NIL)
        globals.set("loadfile", LuaValue.NIL)
        globals.set("package", LuaValue.NIL)
        globals.set("luajava", LuaValue.NIL)
        globals.set("debug", LuaValue.NIL)
        globals.set("require", LuaValue.NIL)

        // Native LuaKT globals (TDD-031 + TDD-032.5 Section 6 without tessellate. prefix)
        globals.set("world", buildLowercaseWorldApiTable(modId))
        globals.set("player", buildLowercasePlayerApiTable(modId))
        globals.set("camera", buildLowercaseCameraApiTable(modId))
        globals.set("settings", buildLowercaseSettingsApiTable(modId))
        globals.set("game", buildGameInfoApiTable(modId))
        globals.set("logging", buildLoggingApiTable(modId))
        globals.set(
            "mod",
            LuaAudioApi.buildModNamespaceTable { declaredType, declaredCapabilities ->
                if (modTypeLocked[modId] != true) {
                    modTypes[modId] = declaredType
                    if (modAutoApproveDeclared[modId] == true &&
                        modHasExplicitPermissions[modId] != true &&
                        declaredCapabilities.isNotEmpty()
                    ) {
                        modManifestPermissions[modId] = ModManifestPermissions(
                            capabilities = declaredCapabilities,
                            grantedScopes = declaredCapabilities
                        )
                    }
                }
            }
        )
        globals.set(
            "audio",
            LuaAudioApi.buildAudioTable(
                modId = modId,
                audioManager = engine.audioManager,
                hasCapability = { cap -> hasCapability(modId, cap) },
                requireCapability = { cap -> requireCapability(modId, cap) },
                requireEngineCapability = { cap -> requireEngineCapability(modId, cap) },
                moreAudioBudgetGrantsProvider = {
                    modManifestPermissions[modId]?.effectiveMoreAudioBudgetGrants() ?: 0
                },
                runBudgeted = { budget, block ->
                    val meter = globals.uraniumMeter
                    meter.beginCallback(budget)
                    try {
                        block()
                    } finally {
                        meter.endCallback()
                    }
                }
            )
        )
        val tessTbl = buildTessellateApiTable(modId, scriptStateProvider)
        globals.set("tessellate", tessTbl)

        // Legacy TDD-016 / TDD-028 APIs preserved cleanly
        globals.set("Settings", buildSettingsApiTable(modId, registeredSettings, errors))
        globals.set("Commands", buildCommandsApiTable(modId))
        globals.set("Player", buildPlayerApiTable(modId))
        globals.set("World", buildWorldApiTable(modId))
        globals.set("Renderer", buildRendererApiTable(modId))
        globals.set("System", buildSystemApiTable(modId))
        return globals
    }

    // =========================================================================
    // TDD-031 Lowercase Namespaces (`world`, `player`, `camera`, `tessellate`)
    // =========================================================================

    private fun buildLowercaseWorldApiTable(modId: String): LuaTable {
        val table = LuaTable()

        table.set("getBlock", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                requireCapability(modId, ModCapabilities.WORLD_READ)
                val x = args.checkint(1)
                val y = args.checkint(2)
                val z = args.checkint(3)
                val bt = engine.worldScene.world.getBlock(x, y, z)
                return LuaValue.valueOf(bt.identifier.toCanonicalString())
            }
        })

        table.set("getIntendedLight", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                requireCapability(modId, ModCapabilities.WORLD_READ)
                val x = args.checkint(1)
                val y = args.checkint(2)
                val z = args.checkint(3)
                val light = engine.worldScene.world.getIntendedLight(x, y, z).toInt()
                return LuaValue.valueOf(light)
            }
        })

        table.set("getEntitiesInRadius", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                requireCapability(modId, ModCapabilities.WORLD_READ)
                val cx = args.checkdouble(1)
                val cy = args.checkdouble(2)
                val cz = args.checkdouble(3)
                val radius = args.checkdouble(4)
                if (!cx.isFinite() || !cy.isFinite() || !cz.isFinite() || !radius.isFinite() || radius < 0.0) {
                    throw LuaError("Invalid coordinates or radius in world.getEntitiesInRadius.")
                }
                val rSq = radius * radius
                val snapshot = ArrayList<com.nitrous.tessellate.entity.Entity>()
                engine.worldScene.world.copyEntitiesTo(snapshot)

                val out = LuaTable()
                var luaIndex = 1
                for (entity in snapshot) {
                    if (entity.isRemoved) continue
                    val dx = entity.position.x - cx
                    val dy = entity.position.y - cy
                    val dz = entity.position.z - cz
                    if (dx * dx + dy * dy + dz * dz <= rSq) {
                        val row = LuaTable()
                        row.set("typeId", LuaValue.valueOf(entity.typeId))
                        row.set("x", LuaValue.valueOf(entity.position.x))
                        row.set("y", LuaValue.valueOf(entity.position.y))
                        row.set("z", LuaValue.valueOf(entity.position.z))
                        row.set("vx", LuaValue.valueOf(entity.velocity.x))
                        row.set("vy", LuaValue.valueOf(entity.velocity.y))
                        row.set("vz", LuaValue.valueOf(entity.velocity.z))
                        row.set("distance", LuaValue.valueOf(sqrt(dx * dx + dy * dy + dz * dz)))
                        if (entity is ItemDropEntity) {
                            row.set("itemId", LuaValue.valueOf(entity.itemId))
                            row.set("count", LuaValue.valueOf(entity.count))
                        }
                        out.set(luaIndex++, row)
                    }
                }
                return out
            }
        })

        table.set("getBlockData", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                requireCapability(modId, ModCapabilities.WORLD_READ)
                val x = args.checkint(1)
                val y = args.checkint(2)
                val z = args.checkint(3)
                val w = engine.worldScene.world
                if (y !in 0 until w.sizeY) return LuaValue.NIL
                val chunk = w.getChunk(x shr 4, y shr 4, z shr 4) ?: return LuaValue.NIL
                val lx = x and Chunk.MASK
                val ly = y and Chunk.MASK
                val lz = z and Chunk.MASK
                val idx = chunk.getBlockIndex(lx, ly, lz)
                val entries = chunk.snapshotBlockData()[idx] ?: return LuaValue.NIL
                return typedValueMapToLuaTable(entries)
            }
        })

        table.set("setBlock", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                requireCapability(modId, ModCapabilities.WORLD_MODIFY)
                val x = args.checkint(1)
                val y = args.checkint(2)
                val z = args.checkint(3)
                val blockId = args.checkjstring(4)
                val bt = BlockType.fromIdentifier(blockId) ?: return LuaValue.FALSE
                return LuaValue.valueOf(engine.worldScene.world.setBlock(x, y, z, bt))
            }
        })

        table.set("spawnEntity", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                requireCapability(modId, ModCapabilities.WORLD_MODIFY)
                val typeId = args.checkjstring(1)
                val x = args.checkdouble(2)
                val y = args.checkdouble(3)
                val z = args.checkdouble(4)
                if (!x.isFinite() || !y.isFinite() || !z.isFinite()) {
                    throw LuaError("Entity spawn coordinates must be finite.")
                }
                val extra = if (args.narg() >= 5 && args.arg(5).istable()) {
                    luaTableToKotlinMap(args.checktable(5))
                } else {
                    emptyMap()
                }
                val saved = SavedEntityData(
                    typeId = typeId,
                    x = x,
                    y = y,
                    z = z,
                    extraData = extra
                )
                val entity = EntityPersistenceRegistry.deserialize(saved)
                    ?: if (typeId == ItemDropEntity.TYPE_ID) {
                        val itemId = (extra["itemId"] as? String) ?: "tessellate:dirt"
                        val count = (extra["count"] as? Number)?.toInt()?.coerceAtLeast(1) ?: 1
                        ItemDropEntity(Vec3(x, y, z), itemId = itemId, count = count)
                    } else {
                        null
                    }
                if (entity == null) {
                    return LuaValue.FALSE
                }
                engine.worldScene.world.spawnEntity(entity)
                return LuaValue.TRUE
            }
        })

        table.set("setBlockData", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                requireCapability(modId, ModCapabilities.WORLD_MODIFY)
                val x = args.checkint(1)
                val y = args.checkint(2)
                val z = args.checkint(3)
                val w = engine.worldScene.world
                if (y !in 0 until w.sizeY) return LuaValue.FALSE
                val chunk = w.getChunk(x shr 4, y shr 4, z shr 4) ?: return LuaValue.FALSE
                val lx = x and Chunk.MASK
                val ly = y and Chunk.MASK
                val lz = z and Chunk.MASK

                val arg4 = args.arg(4)
                if (arg4.istable()) {
                    val tbl = arg4.checktable()
                    for (k in tbl.keys()) {
                        val keyStr = k.tojstring()
                        val tv = luaValueToTypedValue(tbl.get(k))
                            ?: throw LuaError("Unsupported block data value for key '$keyStr'")
                        chunk.setBlockData(lx, ly, lz, keyStr, tv)
                    }
                    return LuaValue.TRUE
                }
                val key = args.checkjstring(4)
                val tv = luaValueToTypedValue(args.arg(5))
                    ?: throw LuaError("Unsupported block data value for key '$key'")
                chunk.setBlockData(lx, ly, lz, key, tv)
                return LuaValue.TRUE
            }
        })

        return table
    }

    private fun buildLowercasePlayerApiTable(modId: String): LuaTable {
        val table = LuaTable()

        table.set("getPosition", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireCapability(modId, ModCapabilities.PLAYER_READ)
                val p = engine.worldScene.player
                val out = LuaTable()
                out.set("x", LuaValue.valueOf(p.posX))
                out.set("y", LuaValue.valueOf(p.posY))
                out.set("z", LuaValue.valueOf(p.posZ))
                return out
            }
        })

        table.set("getHeldItem", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireCapability(modId, ModCapabilities.PLAYER_READ)
                val stack = engine.worldScene.player.inventory.getSelectedStack()
                val item = engine.worldScene.selectedItem
                val out = LuaTable()
                out.set("id", LuaValue.valueOf(stack?.itemId ?: item.identifier.toCanonicalString()))
                out.set("name", LuaValue.valueOf(item.displayName))
                out.set("count", LuaValue.valueOf(stack?.count ?: 0))
                return out
            }
        })

        table.set("getAttribute", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                requireCapability(modId, ModCapabilities.PLAYER_READ)
                val key = arg.checkjstring().trim()
                val value = try {
                    engine.worldScene.player.attributes.getFinalValue(key)
                } catch (t: Throwable) {
                    throw LuaError(t.message ?: "Unknown attribute '$key'")
                }
                return LuaValue.valueOf(value.toDouble())
            }
        })

        table.set("setAttribute", object : TwoArgFunction() {
            override fun call(arg1: LuaValue, arg2: LuaValue): LuaValue {
                requireCapability(modId, ModCapabilities.PLAYER_MODIFY)
                val key = arg1.checkjstring().trim()
                val value = arg2.checkdouble()
                if (!value.isFinite()) {
                    throw LuaError("Attribute calculation produced non-finite value.")
                }
                val finalVal = try {
                    engine.worldScene.player.attributes.setBaseValue(key, value.toFloat())
                    engine.worldScene.player.attributes.getFinalValue(key)
                } catch (le: LuaError) {
                    throw le
                } catch (t: Throwable) {
                    throw LuaError(t.message ?: "Failed setting attribute '$key'")
                }
                return LuaValue.valueOf(finalVal.toDouble())
            }
        })

        table.set("addModifier", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                requireCapability(modId, ModCapabilities.PLAYER_MODIFY)
                val attrKey = args.checkjstring(1).trim()
                val modifierId: String
                val rawValue: Double
                val opStr: String
                val duration: Float?

                if (args.narg() >= 2 && args.arg(2).istable()) {
                    val tbl = args.checktable(2)
                    modifierId = tbl.get("id").checkjstring().trim()
                    rawValue = tbl.get("value").checkdouble()
                    opStr = tbl.get("operation").optjstring("ADD")
                    val durVal = tbl.get("durationSeconds")
                    val durOpt = if (durVal.isnil()) tbl.get("duration") else durVal
                    duration = if (durOpt.isnil()) {
                        null
                    } else {
                        val d = durOpt.checkdouble()
                        if (!d.isFinite()) throw LuaError("Modifier duration must be finite.")
                        d.toFloat()
                    }
                } else {
                    modifierId = args.checkjstring(2).trim()
                    rawValue = args.checkdouble(3)
                    opStr = args.optjstring(4, "ADD")
                    duration = if (args.narg() >= 5 && !args.arg(5).isnil()) {
                        val d = args.checkdouble(5)
                        if (!d.isFinite()) throw LuaError("Modifier duration must be finite.")
                        d.toFloat()
                    } else {
                        null
                    }
                }

                if (!rawValue.isFinite()) {
                    throw LuaError("Modifier value must be finite (got $rawValue).")
                }
                val op = AttributeOperation.fromWireName(opStr)
                    ?: throw LuaError("Unknown modifier operation '$opStr'.")

                val modifier = AttributeModifier(
                    id = modifierId,
                    value = rawValue.toFloat(),
                    operation = op,
                    durationSeconds = duration
                )
                try {
                    engine.worldScene.player.attributes.addModifier(attrKey, modifier)
                } catch (t: IllegalArgumentException) {
                    throw LuaError(t.message ?: "Failed adding modifier")
                } catch (t: IllegalStateException) {
                    throw LuaError(t.message ?: "Attribute calculation produced non-finite value.")
                }
                return LuaValue.TRUE
            }
        })

        table.set("removeModifier", object : TwoArgFunction() {
            override fun call(arg1: LuaValue, arg2: LuaValue): LuaValue {
                requireCapability(modId, ModCapabilities.PLAYER_MODIFY)
                val attrKey = arg1.checkjstring().trim()
                val modifierId = arg2.checkjstring().trim()
                val removed = try {
                    engine.worldScene.player.attributes.removeModifier(attrKey, modifierId)
                } catch (t: Throwable) {
                    throw LuaError(t.message ?: "Failed removing modifier '$modifierId'")
                }
                return LuaValue.valueOf(removed)
            }
        })

        return table
    }

    private fun buildLowercaseCameraApiTable(modId: String): LuaTable {
        val table = LuaTable()

        table.set("getPosition", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireCapability(modId, ModCapabilities.CAMERA_READ)
                val cam = engine.camera
                val out = LuaTable()
                synchronized(cam) {
                    out.set("x", LuaValue.valueOf(cam.eyeX))
                    out.set("y", LuaValue.valueOf(cam.eyeY))
                    out.set("z", LuaValue.valueOf(cam.eyeZ))
                }
                return out
            }
        })

        table.set("getLookDirection", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireCapability(modId, ModCapabilities.CAMERA_READ)
                val cam = engine.camera
                val out = LuaTable()
                synchronized(cam) {
                    out.set("x", LuaValue.valueOf(cam.forwardX.toDouble()))
                    out.set("y", LuaValue.valueOf(cam.forwardY.toDouble()))
                    out.set("z", LuaValue.valueOf(cam.forwardZ.toDouble()))
                    out.set("yaw", LuaValue.valueOf(cam.yaw.toDouble()))
                    out.set("pitch", LuaValue.valueOf(cam.pitch.toDouble()))
                }
                return out
            }
        })

        table.set("wawla", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireCapability(modId, ModCapabilities.CAMERA_READ)
                val hit = engine.worldScene.currentTargetHit
                val revision = engine.worldScene.wawlaRevision
                val out = LuaTable()
                out.set("revision", LuaValue.valueOf(revision.toDouble()))
                if (hit == null) {
                    out.set("hit", LuaValue.FALSE)
                    return out
                }
                out.set("hit", LuaValue.TRUE)
                out.set("blockId", LuaValue.valueOf(hit.blockType.identifier.toCanonicalString()))
                out.set("x", LuaValue.valueOf(hit.blockPos.x.toDouble()))
                out.set("y", LuaValue.valueOf(hit.blockPos.y.toDouble()))
                out.set("z", LuaValue.valueOf(hit.blockPos.z.toDouble()))
                out.set("face", LuaValue.valueOf(hit.face.name))
                out.set("distance", LuaValue.valueOf(hit.distance.toDouble()))
                out.set("hardness", LuaValue.valueOf(hit.blockType.hardness.toDouble()))
                out.set("requiredPower", LuaValue.valueOf(hit.blockType.requiredPower.toDouble()))

                val chunk = engine.worldScene.world.getChunk(
                    hit.blockPos.x shr 4,
                    hit.blockPos.y shr 4,
                    hit.blockPos.z shr 4
                )
                if (chunk != null) {
                    val idx = chunk.getBlockIndex(
                        (hit.blockPos.x and Chunk.MASK.toLong()).toInt(),
                        (hit.blockPos.y and Chunk.MASK.toLong()).toInt(),
                        (hit.blockPos.z and Chunk.MASK.toLong()).toInt()
                    )
                    val entries = chunk.snapshotBlockData()[idx]
                    if (entries != null) {
                        out.set("blockData", typedValueMapToLuaTable(entries))
                    }
                }
                return out
            }
        })

        return table
    }

    private fun buildTessellateApiTable(
        modId: String,
        scriptStateProvider: () -> ScriptExecutionState
    ): LuaTable {
        val table = LuaTable()

        table.set("registerContent", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                requireCapability(modId, ModCapabilities.CONTENT_REGISTER)
                val jsonString = arg.checkjstring()
                registerDynamicContentForMod(modId, jsonString)
                return LuaValue.TRUE
            }
        })

        table.set("getScratchpad", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                return modScratchpads.getOrPut(modId) { LuaTable() }
            }
        })

        table.set("saveScratchpad", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                saveScratchpad(modId)
                return LuaValue.TRUE
            }
        })

        table.set("getWorldScratchpad", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                return getOrLoadWorldScratchpad(modId)
            }
        })

        table.set("saveWorldScratchpad", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                saveWorldScratchpad(modId)
                return LuaValue.TRUE
            }
        })

        table.set("iAmCritical", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                scriptStateProvider().isCore = true
                return LuaValue.TRUE
            }
        })

        table.set("onLoad", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                val fn = arg.checkfunction()
                val st = scriptStateProvider()
                st.explicitOnLoadRegistered = true
                st.onLoadCallbacks.add(fn)
                return LuaValue.TRUE
            }
        })

        table.set("onTick", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                val fn = arg.checkfunction()
                val st = scriptStateProvider()
                st.explicitOnTickRegistered = true
                st.onTickCallbacks.add(fn)
                return LuaValue.TRUE
            }
        })

        table.set("onBlockBroken", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                val fn = arg.checkfunction()
                val st = scriptStateProvider()
                st.explicitOnBlockBrokenRegistered = true
                st.onBlockBrokenCallbacks.add(fn)
                return LuaValue.TRUE
            }
        })

        table.set("onPlayerInteract", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                val fn = arg.checkfunction()
                val st = scriptStateProvider()
                st.explicitOnPlayerInteractRegistered = true
                st.onPlayerInteractCallbacks.add(fn)
                return LuaValue.TRUE
            }
        })

        table.set("getStartupTimings", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireCapability(modId, ModCapabilities.TESS_STARTUP_READ)
                val tracker = engine.startupLifecycleTracker
                val records = tracker.snapshotRecords()
                val out = LuaTable()
                out.set("cborCache", LuaValue.valueOf(tracker.cborCacheOutcome.label))
                out.set("isComplete", LuaValue.valueOf(tracker.isStartupComplete))
                out.set("totalElapsedNanos", LuaValue.valueOf(tracker.totalElapsedNanos.toDouble()))
                out.set("totalElapsedMs", LuaValue.valueOf(tracker.totalElapsedNanos / 1_000_000.0))
                val stagesTbl = LuaTable()
                for ((idx, rec) in records.withIndex()) {
                    val entry = LuaTable()
                    entry.set("name", LuaValue.valueOf(rec.name))
                    entry.set("status", LuaValue.valueOf(rec.status.name))
                    entry.set("startNanos", LuaValue.valueOf(rec.startNanos.toDouble()))
                    entry.set("endNanos", LuaValue.valueOf(rec.endNanos.toDouble()))
                    entry.set("elapsedNanos", LuaValue.valueOf(rec.elapsedNanos.toDouble()))
                    entry.set("elapsedMs", LuaValue.valueOf(rec.elapsedMs))
                    entry.set("completedUnits", LuaValue.valueOf(rec.completedUnits))
                    entry.set("totalUnits", LuaValue.valueOf(rec.totalUnits))
                    entry.set("error", if (rec.error != null) LuaValue.valueOf(rec.error) else LuaValue.NIL)
                    entry.set("detail", if (rec.detail != null) LuaValue.valueOf(rec.detail) else LuaValue.NIL)
                    stagesTbl.set(idx + 1, entry)
                }
                out.set("stages", stagesTbl)
                return out
            }
        })

        return table
    }

    // =========================================================================
    // C-7: Dynamic Content Registration
    // =========================================================================

    fun registerDynamicContentForMod(modId: String, jsonString: String): File {
        val escalated = hasCapability(modId, ModCapabilities.CONTENT_MORE_PROGRAMMATIC)
        val maxJsonBytes = if (escalated) MAX_DYNAMIC_JSON_ESCALATED_BYTES else MAX_DYNAMIC_JSON_DEFAULT_BYTES
        val maxFilesQuota = if (escalated) MAX_DYNAMIC_FILES_ESCALATED else MAX_DYNAMIC_FILES_DEFAULT

        val bytes = jsonString.toByteArray(Charsets.UTF_8)
        if (bytes.size > maxJsonBytes) {
            throw LuaError("Dynamic content JSON exceeds limit (${bytes.size} > $maxJsonBytes bytes).")
        }

        val dynamicDir = File(File(engine.appContext.filesDir, "content"), DynamicContentLoader.DYNAMIC_CONTENT_DIR_NAME)

        synchronized(dynamicContentMutex) {
            ensureDynamicIdsLoadedLocked(dynamicDir)

            val usedCount = dynamicSessionCounts[modId] ?: 0
            if (usedCount >= maxFilesQuota) {
                throw LuaError("Dynamic content quota exceeded ($maxFilesQuota files per session).")
            }

            val (kind, identifier) = try {
                DynamicContentLoader.validateSingleJsonObject(jsonString, expectedNamespace = modId)
            } catch (t: Throwable) {
                throw LuaError(t.message ?: "Invalid dynamic content JSON.")
            }

            val dedupKey = if (identifier != null) {
                "${kind.name}:${identifier.normalizedString}"
            } else {
                val cmdName = JSONObject(jsonString).optString("name", "").trim().lowercase()
                "${kind.name}:$cmdName"
            }

            if (dynamicRegisteredIds.contains(dedupKey)) {
                throw LuaError("Duplicate content ID '$dedupKey': dynamic registration refuses to overwrite.")
            }

            dynamicDir.mkdirs()
            val hash = sha256Hex(bytes).take(16)
            val targetFile = File(dynamicDir, "${modId}_${hash}.json")
            val tmpFile = File(dynamicDir, "${modId}_${hash}.json.tmp")

            tmpFile.writeBytes(bytes)
            if (targetFile.exists()) {
                targetFile.delete()
            }
            if (!tmpFile.renameTo(targetFile)) {
                targetFile.writeBytes(bytes)
                tmpFile.delete()
            }

            dynamicRegisteredIds.add(dedupKey)
            dynamicSessionCounts[modId] = usedCount + 1
            return targetFile
        }
    }

    private fun ensureDynamicIdsLoadedLocked(dynamicDir: File) {
        if (dynamicIdsInitialized) return
        dynamicIdsInitialized = true

        GameRegistries.ATTRIBUTES.getRegisteredIdentifiers().forEach {
            dynamicRegisteredIds.add("${DynamicContentLoader.ContentKind.ATTRIBUTE.name}:${it.normalizedString}")
        }
        GameRegistries.TOOL_MATERIALS.getRegisteredIdentifiers().forEach {
            dynamicRegisteredIds.add("${DynamicContentLoader.ContentKind.MATERIAL.name}:${it.normalizedString}")
        }
        GameRegistries.BLOCKS.getRegisteredIdentifiers().forEach {
            dynamicRegisteredIds.add("${DynamicContentLoader.ContentKind.BLOCK.name}:${it.normalizedString}")
        }
        GameRegistries.ITEMS.getRegisteredIdentifiers().forEach {
            dynamicRegisteredIds.add("${DynamicContentLoader.ContentKind.ITEM.name}:${it.normalizedString}")
        }
        GameRegistries.RECIPES.getRegisteredIdentifiers().forEach {
            dynamicRegisteredIds.add("${DynamicContentLoader.ContentKind.RECIPE.name}:${it.normalizedString}")
        }
        CommandRegistry.getAllCommands().forEach {
            dynamicRegisteredIds.add("${DynamicContentLoader.ContentKind.COMMAND.name}:${it.name.lowercase()}")
        }
        WorldGenRegistry.getPasses().forEach {
            dynamicRegisteredIds.add("${DynamicContentLoader.ContentKind.WORLDGEN_PASS.name}:${it.id.lowercase()}")
        }
        WorldGenRegistry.structoidPass.getStructoids().forEach {
            dynamicRegisteredIds.add("${DynamicContentLoader.ContentKind.STRUCTOID.name}:${it.id.lowercase()}")
        }

        if (dynamicDir.isDirectory) {
            val existing = dynamicDir.listFiles { f -> f.isFile && f.name.endsWith(".json", ignoreCase = true) }
                .orEmpty()
            for (file in existing) {
                try {
                    val raw = file.readText(Charsets.UTF_8)
                    val (kind, identifier) = DynamicContentLoader.validateSingleJsonObject(raw)
                    val dedupKey = if (identifier != null) {
                        "${kind.name}:${identifier.normalizedString}"
                    } else {
                        val cmdName = JSONObject(raw).optString("name", "").trim().lowercase()
                        "${kind.name}:$cmdName"
                    }
                    dynamicRegisteredIds.add(dedupKey)
                } catch (_: Throwable) {
                    // Corrupt pre-existing files will be quarantined at next RegistryBootstrap
                }
            }
        }
    }

    // =========================================================================
    // C-6 & TDD-032.5: Persistent Global & World-Scoped Mod Scratchpads
    // =========================================================================

    fun getScratchpadFile(modId: String): File {
        val modsDir = File(WorldSaveManager.getBaseFilesDir(engine.appContext), ModScanner.MODS_DIR_NAME)
        return File(File(modsDir, sanitizePathComponent(modId)), SCRATCHPAD_FILE_NAME)
    }

    fun getWorldScratchpadFile(worldId: String, modId: String): File {
        val savesDir = File(WorldSaveManager.getBaseFilesDir(engine.appContext), "saves")
        val worldModsDir = File(File(savesDir, sanitizePathComponent(worldId)), ModScanner.MODS_DIR_NAME)
        return File(File(worldModsDir, sanitizePathComponent(modId)), SCRATCHPAD_FILE_NAME)
    }

    fun getActiveWorldId(): String? {
        synchronized(activeWorldLock) {
            val fromScene = engine.worldScene.saveManager?.worldDir?.name?.trim()?.takeIf { it.isNotEmpty() }
            if (activeWorldId == null && fromScene != null) {
                activeWorldId = fromScene
            }
            return activeWorldId ?: fromScene
        }
    }

    fun onWorldOpened(worldId: String) {
        val cleanWorldId = worldId.trim().takeIf { it.isNotEmpty() } ?: return
        synchronized(activeWorldLock) {
            activeWorldId = cleanWorldId
            worldScratchpads.clear()
            for (modId in modScripts.keys) {
                worldScratchpads[modId] = loadWorldScratchpadFromDisk(cleanWorldId, modId)
            }
        }
    }

    fun onWorldClosed() {
        synchronized(activeWorldLock) {
            activeWorldId = null
            worldScratchpads.clear()
        }
    }

    fun getOrLoadWorldScratchpad(modId: String): LuaValue {
        val worldId = getActiveWorldId() ?: return LuaValue.NIL
        return synchronized(activeWorldLock) {
            worldScratchpads.getOrPut(modId) {
                loadWorldScratchpadFromDisk(worldId, modId)
            }
        }
    }

    fun saveWorldScratchpad(modId: String) {
        val worldId = getActiveWorldId()
            ?: throw LuaError("No active world loaded for world scratchpad.")
        val table = synchronized(activeWorldLock) {
            worldScratchpads[modId] ?: return
        }
        val maxBytes = MAX_SCRATCHPAD_DEFAULT_BYTES
        val json = serializeScratchpadValidated(table, maxBytes = maxBytes)
        val jsonBytes = json.toByteArray(Charsets.UTF_8)
        if (jsonBytes.size > maxBytes) {
            throw LuaError("World scratchpad exceeds max serialized size ($maxBytes bytes).")
        }
        writeBytesAtomically(getWorldScratchpadFile(worldId, modId), jsonBytes)
    }

    fun saveScratchpad(modId: String) {
        val table = modScratchpads[modId] ?: return
        val maxBytes = if (hasCapability(modId, ModCapabilities.CONTENT_MORE_SCRATCHPAD)) {
            MAX_SCRATCHPAD_ESCALATED_BYTES
        } else {
            MAX_SCRATCHPAD_DEFAULT_BYTES
        }
        val json = serializeScratchpadValidated(table, maxBytes = maxBytes)
        val jsonBytes = json.toByteArray(Charsets.UTF_8)
        if (jsonBytes.size > maxBytes) {
            throw LuaError("Scratchpad exceeds max serialized size ($maxBytes bytes).")
        }
        writeBytesAtomically(getScratchpadFile(modId), jsonBytes)
    }

    fun saveAllScratchpads(): List<String> {
        val failedMods = mutableListOf<String>()
        for (modId in modScratchpads.keys.sorted()) {
            if (modDisabled[modId] == true) continue
            try {
                saveScratchpad(modId)
            } catch (t: Throwable) {
                val msg = t.message ?: t::class.java.simpleName
                modErrors[modId]?.add("Scratchpad save error: $msg")
                Log.w(TAG, "Refused saving scratchpad for mod '$modId': $msg")
                failedMods.add(modId)
            }
        }
        if (getActiveWorldId() != null) {
            val worldModIds = synchronized(activeWorldLock) { worldScratchpads.keys.sorted() }
            for (modId in worldModIds) {
                if (modDisabled[modId] == true) continue
                try {
                    saveWorldScratchpad(modId)
                } catch (t: Throwable) {
                    val msg = t.message ?: t::class.java.simpleName
                    modErrors[modId]?.add("World scratchpad save error: $msg")
                    Log.w(TAG, "Refused saving world scratchpad for mod '$modId': $msg")
                    if (!failedMods.contains(modId)) {
                        failedMods.add(modId)
                    }
                }
            }
        }
        return failedMods
    }

    private fun writeBytesAtomically(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeBytes(bytes)
        try {
            Files.move(
                tmp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (_: Throwable) {
            if (target.exists()) {
                target.delete()
            }
            if (!tmp.renameTo(target)) {
                target.writeBytes(bytes)
                tmp.delete()
            }
        }
    }

    private fun loadWorldScratchpadFromDisk(worldId: String, modId: String): LuaTable {
        val file = getWorldScratchpadFile(worldId, modId)
        return loadScratchpadFileSafe(file, modId, MAX_SCRATCHPAD_DEFAULT_BYTES)
    }

    private fun loadScratchpadFromDisk(modId: String): LuaTable {
        val file = getScratchpadFile(modId)
        val maxBytes = if (hasCapability(modId, ModCapabilities.CONTENT_MORE_SCRATCHPAD)) {
            MAX_SCRATCHPAD_ESCALATED_BYTES
        } else {
            MAX_SCRATCHPAD_DEFAULT_BYTES
        }
        return loadScratchpadFileSafe(file, modId, maxBytes)
    }

    private fun loadScratchpadFileSafe(file: File, modId: String, maxBytes: Int): LuaTable {
        if (!file.isFile) return LuaTable()
        if (file.length() > maxBytes) {
            Log.w(TAG, "Scratchpad file '${file.name}' for '$modId' exceeds limit (${file.length()} bytes); starting fresh")
            return LuaTable()
        }
        return try {
            val raw = file.readText(Charsets.UTF_8).trim()
            if (raw.isEmpty()) return LuaTable()
            val obj = JSONObject(raw)
            val counter = IntArray(1)
            jsonObjectToLuaTableValidated(obj, depth = 0, entryCount = counter)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed loading scratchpad for '$modId' at '${file.absolutePath}': ${t.message}")
            LuaTable()
        }
    }

    private fun sanitizePathComponent(raw: String): String {
        val cleaned = raw.trim().replace('/', '_').replace('\\', '_').replace("..", "_")
        return cleaned.ifBlank { "_default" }
    }

    private fun serializeScratchpadValidated(root: LuaTable, maxBytes: Int): String {
        val activeAncestors = IdentityHashMap<LuaTable, Boolean>()
        val entryCounter = IntArray(1)
        val out = StringBuilder(256)
        writeLuaTableJson(
            table = root,
            depth = 0,
            activeAncestors = activeAncestors,
            entryCounter = entryCounter,
            maxBytes = maxBytes,
            out = out
        )
        return out.toString()
    }

    private fun writeLuaTableJson(
        table: LuaTable,
        depth: Int,
        activeAncestors: IdentityHashMap<LuaTable, Boolean>,
        entryCounter: IntArray,
        maxBytes: Int,
        out: StringBuilder
    ) {
        if (depth > MAX_SCRATCHPAD_DEPTH) {
            throw LuaError("Scratchpad exceeds max nesting depth ($MAX_SCRATCHPAD_DEPTH).")
        }
        if (activeAncestors.containsKey(table)) {
            throw LuaError("Scratchpad contains cyclic reference.")
        }
        activeAncestors[table] = java.lang.Boolean.TRUE
        try {
            out.append('{')
            val keys = table.keys()
            var first = true
            for (k in keys) {
                val v = table.get(k)
                if (v.isnil()) continue
                entryCounter[0]++
                if (entryCounter[0] > MAX_SCRATCHPAD_ENTRIES) {
                    throw LuaError("Scratchpad exceeds max entry limit ($MAX_SCRATCHPAD_ENTRIES).")
                }

                if (!first) out.append(',')
                first = false

                val keyStr = when {
                    k.isstring() || k.isnumber() -> k.tojstring()
                    else -> throw LuaError("Scratchpad keys must be strings or numbers.")
                }
                appendJsonString(keyStr, out)
                out.append(':')

                when {
                    v.isboolean() -> out.append(if (v.toboolean()) "true" else "false")
                    v.isint() -> out.append(v.toint())
                    v.isnumber() -> {
                        val d = v.todouble()
                        if (!d.isFinite()) throw LuaError("Scratchpad cannot store non-finite number.")
                        val longVal = d.toLong()
                        if (d == longVal.toDouble()) {
                            out.append(longVal)
                        } else {
                            out.append(d)
                        }
                    }
                    v.isstring() -> appendJsonString(v.tojstring(), out)
                    v.istable() -> {
                        writeLuaTableJson(
                            table = v.checktable(),
                            depth = depth + 1,
                            activeAncestors = activeAncestors,
                            entryCounter = entryCounter,
                            maxBytes = maxBytes,
                            out = out
                        )
                    }
                    else -> throw LuaError("Scratchpad contains unsupported value type '${v.typename()}'.")
                }

                if (out.length > maxBytes) {
                    throw LuaError("Scratchpad exceeds max serialized size ($maxBytes bytes).")
                }
            }
            out.append('}')
        } finally {
            activeAncestors.remove(table)
        }
    }

    private fun appendJsonString(s: String, out: StringBuilder) {
        out.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        out.append("\\u%04x".format(ch.code))
                    } else {
                        out.append(ch)
                    }
                }
            }
        }
        out.append('"')
    }

    private fun jsonObjectToLuaTableValidated(
        obj: JSONObject,
        depth: Int,
        entryCount: IntArray
    ): LuaTable {
        if (depth > MAX_SCRATCHPAD_DEPTH) {
            throw LuaError("Scratchpad exceeds max nesting depth ($MAX_SCRATCHPAD_DEPTH).")
        }
        val tbl = LuaTable()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            entryCount[0]++
            if (entryCount[0] > MAX_SCRATCHPAD_ENTRIES) {
                throw LuaError("Scratchpad exceeds max entry limit ($MAX_SCRATCHPAD_ENTRIES).")
            }
            val rawVal = obj.get(k)
            val luaKey: LuaValue = k.toIntOrNull()?.let { LuaValue.valueOf(it) } ?: LuaValue.valueOf(k)
            val luaVal: LuaValue = when (rawVal) {
                JSONObject.NULL -> LuaValue.NIL
                is Boolean -> LuaValue.valueOf(rawVal)
                is Int -> LuaValue.valueOf(rawVal)
                is Long -> LuaValue.valueOf(rawVal.toDouble())
                is Number -> LuaValue.valueOf(rawVal.toDouble())
                is String -> LuaValue.valueOf(rawVal)
                is JSONObject -> jsonObjectToLuaTableValidated(rawVal, depth + 1, entryCount)
                is JSONArray -> jsonArrayToLuaTableValidated(rawVal, depth + 1, entryCount)
                else -> LuaValue.valueOf(rawVal.toString())
            }
            tbl.set(luaKey, luaVal)
        }
        return tbl
    }

    private fun jsonArrayToLuaTableValidated(
        arr: JSONArray,
        depth: Int,
        entryCount: IntArray
    ): LuaTable {
        if (depth > MAX_SCRATCHPAD_DEPTH) {
            throw LuaError("Scratchpad exceeds max nesting depth ($MAX_SCRATCHPAD_DEPTH).")
        }
        val tbl = LuaTable()
        for (i in 0 until arr.length()) {
            entryCount[0]++
            if (entryCount[0] > MAX_SCRATCHPAD_ENTRIES) {
                throw LuaError("Scratchpad exceeds max entry limit ($MAX_SCRATCHPAD_ENTRIES).")
            }
            val rawVal = arr.get(i)
            val luaVal: LuaValue = when (rawVal) {
                JSONObject.NULL -> LuaValue.NIL
                is Boolean -> LuaValue.valueOf(rawVal)
                is Int -> LuaValue.valueOf(rawVal)
                is Long -> LuaValue.valueOf(rawVal.toDouble())
                is Number -> LuaValue.valueOf(rawVal.toDouble())
                is String -> LuaValue.valueOf(rawVal)
                is JSONObject -> jsonObjectToLuaTableValidated(rawVal, depth + 1, entryCount)
                is JSONArray -> jsonArrayToLuaTableValidated(rawVal, depth + 1, entryCount)
                else -> LuaValue.valueOf(rawVal.toString())
            }
            tbl.set(i + 1, luaVal)
        }
        return tbl
    }

    // =========================================================================
    // TDD-032.5 Section 6 Native LuaKT Globals (`settings`, `os.getInfo`, `game`, `logging`)
    // =========================================================================

    private fun isProtectedSetting(def: SettingDefinition): Boolean {
        if (PROTECTED_SETTING_IDS.contains(def.id)) return true
        if (def.controlType == SettingControlType.BUTTON) return true
        val ref = settingsRegistry.references.get(def.referenceId)
        if (ref != null && (ref.valueType == ReferenceValueType.COMMAND || ref.valueType == ReferenceValueType.ACTION)) {
            return true
        }
        return false
    }

    private fun buildLowercaseSettingsApiTable(modId: String): LuaTable {
        val table = LuaTable()

        table.set("get", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                val settingId = arg.checkjstring().trim()
                val def = settingsRegistry.getSetting(settingId)
                if (def == null) {
                    if (!hasCapability(modId, ModCapabilities.SETTINGS_READ) &&
                        !hasCapability(modId, ModCapabilities.SETTINGS_DEBUG_READ)
                    ) {
                        throw PermissionDeniedLuaError("Permission Denied: ${ModCapabilities.SETTINGS_READ} required.")
                    }
                    return LuaValue.NIL
                }
                if (def.screen == SettingScreenTarget.DEBUG_OPTIONS) {
                    requireCapability(modId, ModCapabilities.SETTINGS_DEBUG_READ)
                } else {
                    requireCapability(modId, ModCapabilities.SETTINGS_READ)
                }
                return toLuaValue(settingsRegistry.getValue(settingId))
            }
        })

        table.set("set", object : TwoArgFunction() {
            override fun call(arg1: LuaValue, arg2: LuaValue): LuaValue {
                val settingId = arg1.checkjstring().trim()
                val def = settingsRegistry.getSetting(settingId)
                if (def == null) {
                    if (!hasCapability(modId, ModCapabilities.SETTINGS_MODIFY) &&
                        !hasCapability(modId, ModCapabilities.SETTINGS_DEBUG_MODIFY)
                    ) {
                        throw PermissionDeniedLuaError("Permission Denied: ${ModCapabilities.SETTINGS_MODIFY} required.")
                    }
                    throw LuaError("Unknown setting '$settingId'.")
                }
                if (isProtectedSetting(def)) {
                    throw PermissionDeniedLuaError("Permission Denied: Protected setting '$settingId' cannot be modified.")
                }
                if (def.screen == SettingScreenTarget.DEBUG_OPTIONS) {
                    requireCapability(modId, ModCapabilities.SETTINGS_DEBUG_MODIFY)
                } else {
                    requireCapability(modId, ModCapabilities.SETTINGS_MODIFY)
                }
                if (def.isModSetting && def.ownerModId != modId) {
                    throw PermissionDeniedLuaError("Permission Denied: Mod '$modId' cannot modify setting '$settingId' owned by '${def.ownerModId}'.")
                }

                val kotlinVal: Any = when (def.controlType) {
                    SettingControlType.TOGGLE -> {
                        if (!arg2.isboolean()) {
                            throw LuaError("Invalid value for toggle setting '$settingId': expected boolean.")
                        }
                        arg2.toboolean()
                    }
                    SettingControlType.SLIDER -> {
                        if (!arg2.isnumber() || arg2.isboolean()) {
                            throw LuaError("Invalid value for slider setting '$settingId': expected finite number.")
                        }
                        val num = arg2.todouble()
                        if (!num.isFinite()) {
                            throw LuaError("Invalid value for slider setting '$settingId': non-finite number.")
                        }
                        val min = def.min
                        val max = def.max
                        if ((min != null && num < min) || (max != null && num > max)) {
                            throw LuaError("Value $num out of valid range [$min, $max] for setting '$settingId'.")
                        }
                        num
                    }
                    SettingControlType.SELECTOR,
                    SettingControlType.CYCLING,
                    SettingControlType.DROPDOWN,
                    SettingControlType.TEXT_FIELD,
                    SettingControlType.VARIANCE,
                    SettingControlType.KEYBIND,
                    SettingControlType.COLOR_PICKER -> {
                        if (arg2.isnil() || arg2.istable() || arg2.isfunction()) {
                            throw LuaError("Invalid value for ${def.controlType.name.lowercase()} setting '$settingId'.")
                        }
                        if (arg2.isint()) arg2.toint().toString()
                        else if (arg2.isnumber()) {
                            val d = arg2.todouble()
                            if (d == d.toLong().toDouble()) d.toLong().toString() else d.toString()
                        } else {
                            arg2.tojstring()
                        }
                    }
                    SettingControlType.BUTTON -> {
                        throw PermissionDeniedLuaError("Permission Denied: Button control '$settingId' cannot be assigned.")
                    }
                }

                val result = settingsRegistry.setValue(settingId, kotlinVal, persist = true)
                if (!result.isValid) {
                    throw LuaError(result.errorMessage ?: "Invalid setting value for '$settingId'.")
                }
                return LuaValue.TRUE
            }
        })

        table.set("list", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                val scopeArg = if (args.narg() >= 1 && !args.arg1().isnil()) {
                    args.checkjstring(1).trim().lowercase()
                } else {
                    "ordinary"
                }
                val wantDebug = scopeArg == "debug" || scopeArg == "all"
                val wantOrdinary = scopeArg == "ordinary" || scopeArg == "all"
                if (!wantDebug && !wantOrdinary) {
                    if (!hasCapability(modId, ModCapabilities.SETTINGS_READ) &&
                        !hasCapability(modId, ModCapabilities.SETTINGS_DEBUG_READ)
                    ) {
                        throw PermissionDeniedLuaError("Permission Denied: ${ModCapabilities.SETTINGS_READ} required.")
                    }
                    throw LuaError("Invalid settings scope '$scopeArg'; expected 'ordinary', 'debug', or 'all'.")
                }
                if (wantOrdinary) requireCapability(modId, ModCapabilities.SETTINGS_READ)
                if (wantDebug) requireCapability(modId, ModCapabilities.SETTINGS_DEBUG_READ)

                val out = LuaTable()
                var idx = 1
                for (def in settingsRegistry.getAllSettings()) {
                    val isDebug = def.screen == SettingScreenTarget.DEBUG_OPTIONS
                    if ((isDebug && wantDebug) || (!isDebug && wantOrdinary)) {
                        val entry = LuaTable()
                        entry.set("id", LuaValue.valueOf(def.id))
                        entry.set("label", LuaValue.valueOf(def.label))
                        entry.set("type", LuaValue.valueOf(def.controlType.name.lowercase()))
                        entry.set("debug", LuaValue.valueOf(isDebug))
                        entry.set("protected", LuaValue.valueOf(isProtectedSetting(def)))
                        entry.set("value", toLuaValue(settingsRegistry.getValue(def.id)))
                        out.set(idx++, entry)
                    }
                }
                return out
            }
        })

        return table
    }

    private fun buildOsInfoLuaTable(): LuaTable {
        val out = LuaTable()
        val osVersion = Build.VERSION.RELEASE?.takeIf { it.isNotBlank() }
            ?: System.getProperty("os.version")
            ?: "unknown"
        val osArch = System.getProperty("os.arch")?.takeIf { it.isNotBlank() } ?: "unknown"
        out.set("name", LuaValue.valueOf("Android"))
        out.set("version", LuaValue.valueOf(osVersion))
        out.set("apiLevel", LuaValue.valueOf(Build.VERSION.SDK_INT))
        out.set("architecture", LuaValue.valueOf(osArch))
        out.set("runtime", LuaValue.valueOf("LuaKT (Android ART)"))
        out.set("processors", LuaValue.valueOf(Runtime.getRuntime().availableProcessors()))
        return out
    }

    private fun buildGameInfoApiTable(modId: String): LuaTable {
        val table = LuaTable()

        fun populateBasicInfo(out: LuaTable) {
            val appVersion = try {
                @Suppress("DEPRECATION")
                engine.appContext.packageManager
                    .getPackageInfo(engine.appContext.packageName, 0)
                    ?.versionName
                    ?.takeIf { it.isNotBlank() }
                    ?: "1.0.0"
            } catch (_: Throwable) {
                "1.0.0"
            }
            val inWorld = !engine.worldScene.world.isDestroyed && engine.worldScene.currentSession != null
            out.set("gameVersion", LuaValue.valueOf(appVersion))
            out.set("engineVersion", LuaValue.valueOf("Tessellate Engine"))
            out.set("luaRuntime", LuaValue.valueOf("LuaKT"))
            out.set("platform", LuaValue.valueOf("Android"))
            out.set("gameState", LuaValue.valueOf(engine.currentAppState.name))
            out.set("sceneMode", LuaValue.valueOf(engine.currentSceneMode.name))
            out.set("isPaused", LuaValue.valueOf(engine.isPaused))
            out.set("inWorld", LuaValue.valueOf(inWorld))
        }

        table.set("getInfo", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                if (!hasCapability(modId, ModCapabilities.GAME_INFO_READ) &&
                    !hasCapability(modId, ModCapabilities.GAME_INFO_FULL_READ)
                ) {
                    throw PermissionDeniedLuaError("Permission Denied: ${ModCapabilities.GAME_INFO_READ} required.")
                }
                val out = LuaTable()
                populateBasicInfo(out)
                return out
            }
        })

        table.set("getFullInfo", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                requireCapability(modId, ModCapabilities.GAME_INFO_FULL_READ)
                val out = LuaTable()
                populateBasicInfo(out)
                out.set("renderDistance", LuaValue.valueOf(engine.currentSettings.renderDistance))
                out.set("maxFps", LuaValue.valueOf(engine.currentSettings.maxFps))
                out.set("fov", LuaValue.valueOf(engine.currentSettings.fov.toDouble()))

                val rendererTbl = LuaTable()
                rendererTbl.set("apiVersion", LuaValue.valueOf(engine.backend.apiVersion))
                rendererTbl.set("vendor", LuaValue.valueOf(engine.backend.vendorInfo))
                rendererTbl.set("renderer", LuaValue.valueOf(engine.backend.rendererInfo))
                out.set("renderer", rendererTbl)

                val session = engine.worldScene.currentSession
                if (session != null && !engine.worldScene.world.isDestroyed) {
                    val worldTbl = LuaTable()
                    worldTbl.set("worldId", LuaValue.valueOf(getActiveWorldId().orEmpty()))
                    worldTbl.set("name", LuaValue.valueOf(session.name))
                    worldTbl.set("gamemode", LuaValue.valueOf(session.gamemode.name))
                    worldTbl.set("worldType", LuaValue.valueOf(session.worldType.name))
                    worldTbl.set("loadedChunks", LuaValue.valueOf(engine.worldScene.world.getAllChunks().size))
                    out.set("world", worldTbl)
                } else {
                    out.set("world", LuaValue.NIL)
                }

                out.set("loadedModCount", LuaValue.valueOf(engine.modRegistry.getLoadedMods().size))
                out.set("registeredBlocks", LuaValue.valueOf(GameRegistries.BLOCKS.getRegisteredIdentifiers().size))
                out.set("registeredItems", LuaValue.valueOf(GameRegistries.ITEMS.getRegisteredIdentifiers().size))
                return out
            }
        })

        return table
    }

    private fun buildLoggingApiTable(modId: String): LuaTable {
        val table = LuaTable()

        fun writeLevel(level: ModLogLevel, arg: LuaValue): Varargs {
            requireCapability(modId, ModCapabilities.LOGS_WRITE)
            val msg = arg.checkjstring()
            val res = loggingManager.writeLog(modId, level, msg)
            return if (res.success) {
                LuaValue.TRUE
            } else {
                LuaValue.varargsOf(arrayOf(LuaValue.FALSE, LuaValue.valueOf(res.error ?: "Log write failed.")))
            }
        }

        table.set("info", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs = writeLevel(ModLogLevel.INFO, args.arg1())
        })

        table.set("warn", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs = writeLevel(ModLogLevel.WARN, args.arg1())
        })

        table.set("error", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs = writeLevel(ModLogLevel.ERROR, args.arg1())
        })

        table.set("read", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                requireCapability(modId, ModCapabilities.LOGS_READ)
                val maxLines = if (args.narg() >= 1 && !args.arg1().isnil()) {
                    args.checkint(1)
                } else {
                    ModLoggingManager.DEFAULT_READ_LINES
                }
                val lines = loggingManager.readStoredLogs(modId, maxLines)
                val out = LuaTable()
                for ((i, line) in lines.withIndex()) {
                    out.set(i + 1, LuaValue.valueOf(line))
                }
                return out
            }
        })

        table.set("readLive", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                requireCapability(modId, ModCapabilities.LOGS_READ_LIVE)
                val maxLines = if (args.narg() >= 1 && !args.arg1().isnil()) {
                    args.checkint(1)
                } else {
                    ModLoggingManager.DEFAULT_READ_LINES
                }
                val lines = loggingManager.readLiveLogs(modId, maxLines)
                val out = LuaTable()
                for ((i, line) in lines.withIndex()) {
                    out.set(i + 1, LuaValue.valueOf(line))
                }
                return out
            }
        })

        table.set("alert", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                requireCapability(modId, ModCapabilities.UI_ALERT)
                val msg = args.arg1().checkjstring()
                val modName = modDisplayNames[modId] ?: modId
                val result = engine.modAlertManager.postAlert(modId, modName, msg)
                if (!result.accepted) {
                    return LuaValue.varargsOf(
                        arrayOf(LuaValue.FALSE, LuaValue.valueOf(result.error ?: "Alert rejected."))
                    )
                }
                if (hasCapability(modId, ModCapabilities.LOGS_WRITE)) {
                    loggingManager.recordAlertBestEffort(modId, result.alert?.message ?: msg)
                }
                return LuaValue.TRUE
            }
        })

        table.set("readLogcat", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                requireCapability(modId, ModCapabilities.LOGCAT_READ_LIVE)
                val maxLines = if (args.narg() >= 1 && !args.arg1().isnil()) {
                    args.checkint(1)
                } else {
                    ModLoggingManager.DEFAULT_READ_LINES
                }
                val snap = loggingManager.readLiveLogcat(engine.logcatReader, maxLines)
                val out = LuaTable()
                for ((i, line) in snap.lines.withIndex()) {
                    out.set(i + 1, LuaValue.valueOf(line))
                }
                val status = LuaTable()
                status.set("available", LuaValue.valueOf(snap.available))
                if (snap.error != null) {
                    status.set("error", LuaValue.valueOf(snap.error))
                }
                return LuaValue.varargsOf(arrayOf(out, status))
            }
        })

        return table
    }

    // =========================================================================
    // Legacy TDD-016 APIs (preserved cleanly)
    // =========================================================================

    private fun buildSettingsApiTable(
        modId: String,
        registeredSettings: MutableList<String>,
        errors: MutableList<String>
    ): LuaTable {
        val table = LuaTable()

        table.set("registerCategory", object : TwoArgFunction() {
            override fun call(arg1: LuaValue, arg2: LuaValue): LuaValue {
                val catId = arg1.checkjstring().trim()
                val label: String
                val screen: SettingScreenTarget
                val order: Int

                if (arg2.istable()) {
                    val t = arg2.checktable()
                    label = t.get("label").optjstring(catId)
                    val screenRaw = t.get("screen").optjstring("settings").lowercase()
                    screen = if (screenRaw == "debug" || screenRaw == "debug_options") {
                        SettingScreenTarget.DEBUG_OPTIONS
                    } else {
                        SettingScreenTarget.SETTINGS
                    }
                    order = t.get("order").optint(200)
                } else {
                    label = arg2.optjstring(catId)
                    screen = SettingScreenTarget.SETTINGS
                    order = 200
                }

                val res = settingsRegistry.registerCategory(
                    SettingCategory(
                        id = catId,
                        label = label,
                        ownerModId = modId,
                        screen = screen,
                        order = order
                    ),
                    callerModId = modId
                )
                if (!res.isValid) {
                    val err = res.errorMessage ?: "Failed registering category '$catId'"
                    errors.add(err)
                    throw LuaError(err)
                }
                return LuaValue.TRUE
            }
        })

        table.set("registerReference", object : TwoArgFunction() {
            override fun call(arg1: LuaValue, arg2: LuaValue): LuaValue {
                val refId = arg1.checkjstring().trim()
                val cfg = arg2.checktable()
                val typeRaw = cfg.get("type").optjstring(cfg.get("valueType").optjstring("number")).lowercase()

                val res = when (typeRaw) {
                    "action", "button", "command" -> {
                        val fn = resolveActionFunction(cfg)
                            ?: throw LuaError("Action reference '$refId' requires an 'action' or 'run' function.")
                        settingsRegistry.references.registerAction(
                            id = refId,
                            ownerModId = modId
                        ) {
                            try {
                                val out = fn.call()
                                if (out.isstring()) {
                                    ReferenceActionResult(true, out.tojstring())
                                } else {
                                    ReferenceActionResult(true, "Executed '$refId'")
                                }
                            } catch (t: Throwable) {
                                ReferenceActionResult(false, t.message ?: "Lua action failed")
                            }
                        }
                    }
                    "boolean", "bool", "toggle" -> registerLuaPropertyRef(refId, modId, ReferenceValueType.BOOLEAN, cfg)
                    "string", "selector" -> registerLuaPropertyRef(refId, modId, ReferenceValueType.STRING, cfg)
                    "number", "float", "int", "slider" -> registerLuaPropertyRef(refId, modId, ReferenceValueType.NUMBER, cfg)
                    else -> throw LuaError("Unsupported reference type '$typeRaw' for '$refId'")
                }

                if (!res.isValid) {
                    val err = res.errorMessage ?: "Invalid reference registration '$refId'"
                    errors.add(err)
                    throw LuaError(err)
                }
                return LuaValue.TRUE
            }
        })

        table.set("register", object : TwoArgFunction() {
            override fun call(arg1: LuaValue, arg2: LuaValue): LuaValue {
                val settingId = arg1.checkjstring().trim()
                val cfg = arg2.checktable()

                val rawType = cfg.get("type").optjstring(cfg.get("controlType").optjstring("")).trim()
                val controlType = SettingControlType.fromWireName(rawType)
                    ?: run {
                        val err = "Unsupported setting control type '$rawType' for '$settingId'."
                        errors.add(err)
                        throw LuaError(err)
                    }

                val label = cfg.get("label").optjstring(settingId)
                val description = cfg.get("description").let { if (it.isnil()) null else it.tojstring() }

                val categoryId = cfg.get("category").let { catVal ->
                    if (!catVal.isnil() && catVal.tojstring().isNotBlank()) {
                        catVal.tojstring().trim()
                    } else {
                        val defaultModCat = "mod:$modId"
                        if (settingsRegistry.getCategory(defaultModCat) == null) {
                            settingsRegistry.registerCategory(
                                SettingCategory(
                                    id = defaultModCat,
                                    label = modId.replaceFirstChar { it.uppercase() },
                                    ownerModId = modId,
                                    screen = SettingScreenTarget.SETTINGS,
                                    order = 200
                                ),
                                callerModId = modId
                            )
                        }
                        defaultModCat
                    }
                }

                val screenRaw = cfg.get("screen").optjstring("settings").lowercase()
                val screen = if (screenRaw == "debug" || screenRaw == "debug_options") {
                    SettingScreenTarget.DEBUG_OPTIONS
                } else {
                    settingsRegistry.getCategory(categoryId)?.screen ?: SettingScreenTarget.SETTINGS
                }

                val hasInlineGetter = cfg.get("get").isfunction()
                val hasInlineSetter = cfg.get("set").isfunction()
                val inlineAction = resolveActionFunction(cfg)
                val explicitRef = cfg.get("reference").let { if (it.isnil()) null else it.tojstring().trim() }

                val resolvedRefId: String = when {
                    !explicitRef.isNullOrEmpty() -> {
                        val existingRef = settingsRegistry.references.get(explicitRef)
                        if (existingRef != null && existingRef.origin == ReferenceOrigin.VANILLA) {
                            permissionManager.requirePermission(modId, ModPermissions.SETTINGS_VANILLA_WRITE)
                        }
                        explicitRef
                    }
                    controlType == SettingControlType.BUTTON && inlineAction != null -> {
                        val syntheticRef = "$modId:action.${settingId.replace(':', '_')}"
                        val regRes = settingsRegistry.references.registerAction(
                            id = syntheticRef,
                            ownerModId = modId
                        ) {
                            try {
                                val out = inlineAction.call()
                                ReferenceActionResult(true, if (out.isstring()) out.tojstring() else "Executed $label")
                            } catch (t: Throwable) {
                                ReferenceActionResult(false, t.message ?: "Lua action error")
                            }
                        }
                        if (!regRes.isValid) {
                            errors.add(regRes.errorMessage ?: "Failed creating action ref")
                            throw LuaError(regRes.errorMessage ?: "Failed creating action ref")
                        }
                        syntheticRef
                    }
                    hasInlineGetter || hasInlineSetter -> {
                        val syntheticRef = "$modId:prop.${settingId.replace(':', '_')}"
                        val propType = when (controlType) {
                            SettingControlType.TOGGLE -> ReferenceValueType.BOOLEAN
                            SettingControlType.SLIDER -> ReferenceValueType.NUMBER
                            SettingControlType.SELECTOR,
                            SettingControlType.CYCLING,
                            SettingControlType.DROPDOWN,
                            SettingControlType.TEXT_FIELD,
                            SettingControlType.VARIANCE,
                            SettingControlType.KEYBIND,
                            SettingControlType.COLOR_PICKER -> ReferenceValueType.STRING
                            SettingControlType.BUTTON -> {
                                val err = "Button setting '$settingId' cannot use property getter/setter; provide 'action' or action 'reference'."
                                errors.add(err)
                                throw LuaError(err)
                            }
                        }
                        val regRes = registerLuaPropertyRef(syntheticRef, modId, propType, cfg)
                        if (!regRes.isValid) {
                            errors.add(regRes.errorMessage ?: "Failed creating property ref")
                            throw LuaError(regRes.errorMessage ?: "Failed creating property ref")
                        }
                        syntheticRef
                    }
                    else -> {
                        val err = "Setting '$settingId' must provide either a registered 'reference' or Lua callback functions."
                        errors.add(err)
                        throw LuaError(err)
                    }
                }

                val defaultVal: Any? = when (controlType) {
                    SettingControlType.TOGGLE -> cfg.get("default").let { if (it.isnil()) false else it.toboolean() }
                    SettingControlType.SLIDER -> cfg.get("default").let { if (it.isnil()) cfg.get("min").optdouble(0.0) else it.todouble() }
                    SettingControlType.SELECTOR,
                    SettingControlType.CYCLING,
                    SettingControlType.DROPDOWN,
                    SettingControlType.TEXT_FIELD,
                    SettingControlType.VARIANCE,
                    SettingControlType.KEYBIND,
                    SettingControlType.COLOR_PICKER -> cfg.get("default").let { if (it.isnil()) null else it.tojstring() }
                    SettingControlType.BUTTON -> null
                }

                val minVal = cfg.get("min").let { if (it.isnil()) null else it.todouble() }
                val maxVal = cfg.get("max").let { if (it.isnil()) null else it.todouble() }
                val stepVal = cfg.get("step").let { if (it.isnil()) null else it.todouble() }

                val optionsList = mutableListOf<SelectorOption>()
                val optTable = cfg.get("options")
                if (optTable.istable()) {
                    val tbl = optTable.checktable()
                    val len = tbl.length()
                    for (i in 1..len) {
                        val entry = tbl.get(i)
                        if (entry.istable()) {
                            val et = entry.checktable()
                            val v = et.get("value").tojstring()
                            val l = et.get("label").optjstring(v)
                            optionsList.add(SelectorOption(v, l))
                        } else if (!entry.isnil()) {
                            val v = entry.tojstring()
                            optionsList.add(SelectorOption(v, v))
                        }
                    }
                }

                val requiresConfirmation = cfg.get("requiresConfirmation").optboolean(false)
                val confirmationMessage = cfg.get("confirmationMessage").let { if (it.isnil()) null else it.tojstring() }
                val persist = cfg.get("persist").optboolean(controlType != SettingControlType.BUTTON)

                val definition = SettingDefinition(
                    id = settingId,
                    label = label,
                    description = description,
                    controlType = controlType,
                    referenceId = resolvedRefId,
                    defaultValue = defaultVal,
                    categoryId = categoryId,
                    min = minVal,
                    max = maxVal,
                    step = stepVal,
                    options = optionsList,
                    requiresConfirmation = requiresConfirmation,
                    confirmationMessage = confirmationMessage,
                    persist = persist,
                    ownerModId = modId,
                    screen = screen,
                    order = cfg.get("order").optint(200)
                )

                val regResult = settingsRegistry.registerSetting(definition, callerModId = modId)
                if (!regResult.isValid) {
                    val err = regResult.errorMessage ?: "Failed registering setting '$settingId'"
                    errors.add(err)
                    throw LuaError(err)
                }

                val savedModRaw = engine.currentSettings.modValues[settingId]
                if (savedModRaw != null && controlType != SettingControlType.BUTTON) {
                    settingsRegistry.setValue(settingId, savedModRaw, persist = false)
                }

                registeredSettings.add(settingId)
                return LuaValue.TRUE
            }
        })

        table.set("get", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                val settingId = arg.checkjstring().trim()
                val v = settingsRegistry.getValue(settingId)
                return toLuaValue(v)
            }
        })

        table.set("set", object : TwoArgFunction() {
            override fun call(arg1: LuaValue, arg2: LuaValue): LuaValue {
                val settingId = arg1.checkjstring().trim()
                val def = settingsRegistry.getSetting(settingId)
                    ?: throw LuaError("Unknown setting '$settingId'")
                if (!def.isModSetting) {
                    permissionManager.requirePermission(modId, ModPermissions.SETTINGS_VANILLA_WRITE)
                } else if (def.ownerModId != modId) {
                    throw LuaError("Mod '$modId' cannot modify setting '$settingId' owned by '${def.ownerModId}'.")
                }
                val kotlinVal = toKotlinValue(arg2)
                val res = settingsRegistry.setValue(settingId, kotlinVal, persist = true)
                if (!res.isValid) {
                    throw LuaError(res.errorMessage ?: "Failed setting '$settingId'")
                }
                return LuaValue.TRUE
            }
        })

        return table
    }

    private fun registerLuaPropertyRef(
        refId: String,
        modId: String,
        valueType: ReferenceValueType,
        cfg: LuaTable
    ) = run {
        val getFn = cfg.get("get").let { if (it.isfunction()) it.checkfunction() else null }
        val setFn = cfg.get("set").let { if (it.isfunction()) it.checkfunction() else null }
        if (getFn == null && setFn == null) {
            throw LuaError("Property reference '$refId' requires 'get' and/or 'set' Lua callbacks.")
        }
        var localFallback: Any? = toKotlinValue(cfg.get("default"))

        settingsRegistry.references.registerProperty(
            id = refId,
            valueType = valueType,
            ownerModId = modId,
            getter = {
                if (getFn != null) {
                    toKotlinValue(getFn.call())
                } else {
                    localFallback
                }
            },
            setter = { newVal ->
                localFallback = newVal
                if (setFn != null) {
                    setFn.call(toLuaValue(newVal))
                }
            }
        )
    }

    private fun buildCommandsApiTable(modId: String): LuaTable {
        val table = LuaTable()
        table.set("execute", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                permissionManager.requirePermission(modId, ModPermissions.COMMANDS_EXECUTE)
                val cmd = arg.checkjstring()
                val res = engine.executeCommand(cmd)
                val out = LuaTable()
                out.set("success", LuaValue.valueOf(res.success))
                out.set("message", LuaValue.valueOf(res.message))
                return out
            }
        })
        return table
    }

    private fun buildPlayerApiTable(modId: String): LuaTable {
        val table = LuaTable()
        table.set("isFlying", object : ZeroArgFunction() {
            override fun call(): LuaValue = LuaValue.valueOf(engine.worldScene.player.isFlying)
        })
        table.set("isInstaMine", object : ZeroArgFunction() {
            override fun call(): LuaValue = LuaValue.valueOf(engine.worldScene.player.isInstaMine)
        })
        table.set("setFlying", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                permissionManager.requirePermission(modId, ModPermissions.PLAYER_CHEATS)
                engine.worldScene.player.isFlying = arg.checkboolean()
                return LuaValue.TRUE
            }
        })
        table.set("setInstaMine", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                permissionManager.requirePermission(modId, ModPermissions.PLAYER_CHEATS)
                engine.worldScene.player.isInstaMine = arg.checkboolean()
                return LuaValue.TRUE
            }
        })
        table.set("giveItem", object : TwoArgFunction() {
            override fun call(arg1: LuaValue, arg2: LuaValue): LuaValue {
                permissionManager.requirePermission(modId, ModPermissions.PLAYER_CHEATS)
                val itemId = arg1.checkjstring()
                val count = arg2.optint(1).coerceAtLeast(1)
                val leftover = engine.worldScene.player.inventory.addItem(itemId, count)
                engine.worldScene.syncSelectedItemFromInventory()
                return LuaValue.valueOf(count - leftover)
            }
        })
        return table
    }

    private fun buildWorldApiTable(modId: String): LuaTable {
        val table = LuaTable()
        table.set("getRenderDistance", object : ZeroArgFunction() {
            override fun call(): LuaValue = LuaValue.valueOf(engine.worldScene.world.renderDistance)
        })
        table.set("vaporizeChunk", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                permissionManager.requirePermission(modId, ModPermissions.WORLD_MODIFY)
                val removed = engine.worldScene.vaporizeTargetedChunk(engine.camera)
                return LuaValue.valueOf(removed != null)
            }
        })
        table.set("setBlock", object : VarArgFunction() {
            override fun invoke(args: Varargs): Varargs {
                permissionManager.requirePermission(modId, ModPermissions.WORLD_MODIFY)
                val x = args.checkint(1)
                val y = args.checkint(2)
                val z = args.checkint(3)
                val blockId = args.checkjstring(4)
                val bt = BlockType.fromIdentifier(blockId) ?: return LuaValue.FALSE
                return LuaValue.valueOf(engine.worldScene.world.setBlock(x, y, z, bt))
            }
        })
        return table
    }

    private fun buildRendererApiTable(modId: String): LuaTable {
        val table = LuaTable()
        table.set("flushGPU", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                permissionManager.requirePermission(modId, ModPermissions.RENDERER_CONTROL)
                engine.worldScene.worldRenderer.requestSafeGpuFlush()
                return LuaValue.TRUE
            }
        })
        table.set("setHitboxes", object : OneArgFunction() {
            override fun call(arg: LuaValue): LuaValue {
                permissionManager.requirePermission(modId, ModPermissions.RENDERER_CONTROL)
                engine.worldScene.worldRenderer.showHitboxes = arg.checkboolean()
                return LuaValue.TRUE
            }
        })
        return table
    }

    private fun buildSystemApiTable(modId: String): LuaTable {
        val table = LuaTable()
        table.set("clearCache", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                permissionManager.requirePermission(modId, ModPermissions.SYSTEM_IO)
                val res = engine.clearCache()
                return LuaValue.valueOf(res.deletedFiles)
            }
        })
        table.set("openAppFolder", object : ZeroArgFunction() {
            override fun call(): LuaValue {
                permissionManager.requirePermission(modId, ModPermissions.SYSTEM_IO)
                return LuaValue.valueOf(engine.openAppFolder().success)
            }
        })
        return table
    }

    // =========================================================================
    // Conversion helpers (strict C-2 primitive / fresh LuaTable boundary)
    // =========================================================================

    private fun typedValueMapToLuaTable(entries: Map<String, TypedValue>): LuaTable {
        val out = LuaTable()
        for ((k, v) in entries) {
            when (v) {
                is TypedValue.BooleanValue -> out.set(k, LuaValue.valueOf(v.value))
                is TypedValue.StringValue -> out.set(k, LuaValue.valueOf(v.value))
                is TypedValue.IntValue -> out.set(k, LuaValue.valueOf(v.value))
            }
        }
        return out
    }

    private fun luaValueToTypedValue(v: LuaValue): TypedValue? {
        return when {
            v.isboolean() -> TypedValue.BooleanValue(v.toboolean())
            v.isint() -> TypedValue.IntValue(v.toint())
            v.isnumber() -> TypedValue.IntValue(v.todouble().toInt())
            v.isstring() -> TypedValue.StringValue(v.tojstring())
            else -> null
        }
    }

    private fun luaTableToKotlinMap(tbl: LuaTable): Map<String, Any?> {
        val map = LinkedHashMap<String, Any?>()
        for (k in tbl.keys()) {
            val key = k.tojstring()
            val v = tbl.get(k)
            map[key] = when {
                v.isnil() -> null
                v.isboolean() -> v.toboolean()
                v.isint() -> v.toint()
                v.isnumber() -> v.todouble()
                v.isstring() -> v.tojstring()
                else -> v.tojstring()
            }
        }
        return map
    }

    private fun resolveActionFunction(cfg: LuaTable): LuaFunction? {
        for (key in listOf("action", "onClick", "onPress", "run", "call")) {
            val v = cfg.get(key)
            if (v.isfunction()) return v.checkfunction()
        }
        return null
    }

    private fun toLuaValue(v: Any?): LuaValue {
        return when (v) {
            null -> LuaValue.NIL
            is Boolean -> LuaValue.valueOf(v)
            is Int -> LuaValue.valueOf(v)
            is Long -> LuaValue.valueOf(v.toDouble())
            is Float -> LuaValue.valueOf(v.toDouble())
            is Double -> LuaValue.valueOf(v)
            else -> LuaValue.valueOf(v.toString())
        }
    }

    private fun toKotlinValue(v: LuaValue): Any? {
        return when {
            v.isnil() -> null
            v.isboolean() -> v.toboolean()
            v.isint() -> v.toint()
            v.isnumber() -> v.todouble()
            else -> v.tojstring()
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun getModErrors(modId: String): List<String> = modErrors[modId]?.toList().orEmpty()

    fun getManifestPermissions(modId: String): ModManifestPermissions? = modManifestPermissions[modId]

    companion object {
        private const val TAG = "ModLoader.Lua"
        private const val REVOKED_ALL_MARKER = "*"
        const val SCRATCHPAD_FILE_NAME = "scratchpad.json"
        const val MAX_SCRATCHPAD_DEFAULT_BYTES = 4 * 1024 * 1024
        const val MAX_SCRATCHPAD_ESCALATED_BYTES = 32 * 1024 * 1024
        const val MAX_SCRATCHPAD_DEPTH = 32
        const val MAX_SCRATCHPAD_ENTRIES = 10_000
        const val MAX_DYNAMIC_JSON_DEFAULT_BYTES = 256 * 1024
        const val MAX_DYNAMIC_JSON_ESCALATED_BYTES = 2 * 1024 * 1024
        const val MAX_DYNAMIC_FILES_DEFAULT = 50
        const val MAX_DYNAMIC_FILES_ESCALATED = 500

        val PROTECTED_SETTING_IDS = setOf(
            "tessellate:enable_debug_options",
            "tessellate:open_debug_options",
            "tessellate:open_app_folder",
            "tessellate:clear_cache",
            "tessellate:reset_settings",
            "tessellate:debug_flight",
            "tessellate:debug_instamine",
            "tessellate:debug_give_dirt",
            "tessellate:debug_vaporize_chunk",
            "tessellate:debug_flush_gpu",
            "tessellate:debug_panorama_1080",
            "tessellate:debug_panorama_2048",
            "tessellate:debug_share_memory_profile"
        )
    }
}
