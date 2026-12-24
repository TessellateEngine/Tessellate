package com.nitrous.tessellate.settings

import android.content.Context
import android.util.Log
import com.nitrous.tessellate.logging.TessellateLogcatReader
import com.nitrous.tessellate.save.WorldSaveManager
import com.squareup.moshi.Moshi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * Manages asynchronous persistent JSON storage of [GameSettings] in user-accessible external app storage
 * (`files/settings.json`), applying per-field defaults cleanly when individual values are missing or invalid.
 */
class SettingsManager(
    context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main
) {

    val settingsFile: File = resolveSettingsFile(context)

    private val ioExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        if (throwable !is CancellationException) {
            Log.e(TAG, "Async settings operation failed safely", throwable)
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher + ioExceptionHandler)
    private val fileLock = Any()
    private val stateLock = Any()

    enum class SettingsLoadSource {
        PRIMARY,
        BACKUP,
        SALVAGED_PARTIAL,
        DEFAULTS,
        MISSING
    }

    data class SettingsLoadOutcome(
        val settings: GameSettings,
        val source: SettingsLoadSource,
        val reason: String? = null
    )

    enum class SettingsWriteStage {
        BEFORE_TMP_CREATE,
        DURING_TMP_WRITE,
        BEFORE_SYNC,
        AFTER_SYNC_BEFORE_SWAP,
        DURING_BACKUP_STAGE,
        DURING_TARGET_RENAME,
        BEFORE_BACKUP_CLEANUP,
        DURING_BACKUP_RESTORE
    }

    @Volatile
    internal var testWriteBoundaryHook: ((stage: SettingsWriteStage, targetFile: File, tmpFile: File) -> Unit)? = null

    @Volatile
    internal var testForceBackupSwapFallback: Boolean = false

    @Volatile
    internal var testFailOnTargetRename: Boolean = false

    @Volatile
    var lastSaveJob: Job? = null
        private set

    @Volatile
    var lastLoadOutcome: SettingsLoadOutcome = SettingsLoadOutcome(GameSettings(), SettingsLoadSource.MISSING)
        private set

    @Volatile
    private var saveVersion: Int = 0

    @Volatile
    private var lastWrittenVersion: Int = 0

    private val moshi: Moshi = Moshi.Builder().build()

    private val adapter = moshi.adapter(GameSettings::class.java).indent("  ")

    private val _settingsFlow = MutableStateFlow(GameSettings())
    val settingsFlow: StateFlow<GameSettings> = _settingsFlow.asStateFlow()

    @Volatile
    var settings: GameSettings = GameSettings()
        private set

    /**
     * Fetches [GameSettings] from disk asynchronously on [Dispatchers.IO] and updates
     * [settings] and [settingsFlow] on [Dispatchers.Main], trying primary -> validated backup ->
     * per-field salvage -> defaults without destroying malformed files during read.
     */
    fun loadSettings(onLoaded: ((GameSettings) -> Unit)? = null): Job {
        val loadStartVersion = synchronized(stateLock) { saveVersion }
        return scope.launch(ioDispatcher) {
            val outcome = readSettingsWithOutcomeFromDisk()
            withContext(mainDispatcher) {
                val applied = synchronized(stateLock) {
                    if (saveVersion == loadStartVersion) {
                        settings = outcome.settings
                        _settingsFlow.value = outcome.settings
                        lastLoadOutcome = outcome
                        true
                    } else {
                        false
                    }
                }
                if (applied) {
                    onLoaded?.invoke(outcome.settings)
                }
            }
        }
    }

    /**
     * Reads [GameSettings] synchronously from disk (useful on initial startup or tests).
     */
    fun loadSettingsBlocking(): GameSettings {
        return loadSettingsWithOutcomeBlocking().settings
    }

    /**
     * Reads [GameSettings] synchronously from disk along with its recovery [SettingsLoadSource].
     */
    fun loadSettingsWithOutcomeBlocking(): SettingsLoadOutcome {
        val outcome = readSettingsWithOutcomeFromDisk()
        synchronized(stateLock) {
            settings = outcome.settings
            _settingsFlow.value = outcome.settings
            lastLoadOutcome = outcome
        }
        return outcome
    }

    /**
     * Writes [newSettings] to disk asynchronously via [ioDispatcher].
     */
    fun saveSettings(
        newSettings: GameSettings = settings,
        onComplete: ((Boolean) -> Unit)? = null
    ): Job {
        val sanitized = sanitize(newSettings)
        synchronized(stateLock) {
            saveVersion++
            settings = sanitized
            _settingsFlow.value = sanitized
        }
        val job = scope.launch(ioDispatcher) {
            val success = writeLatestSettingsToDisk()
            if (onComplete != null) {
                withContext(mainDispatcher) {
                    onComplete(success)
                }
            }
        }
        lastSaveJob = job
        return job
    }

    private fun writeLatestSettingsToDisk(): Boolean = synchronized(fileLock) {
        val (targetVersion, snapshot) = synchronized(stateLock) {
            saveVersion to settings
        }
        if (targetVersion <= lastWrittenVersion) {
            return true
        }
        val ok = writeSettingsToDisk(snapshot)
        if (ok) {
            synchronized(stateLock) {
                if (targetVersion > lastWrittenVersion) {
                    lastWrittenVersion = targetVersion
                }
            }
        }
        return ok
    }

    /**
     * Restores all settings to default values and persists immediately.
     */
    fun resetToDefaults(onComplete: ((Boolean) -> Unit)? = null): Job {
        return saveSettings(GameSettings(), onComplete)
    }

    sealed class SettingsValidationResult {
        data object Missing : SettingsValidationResult()
        data class Valid(val settings: GameSettings) : SettingsValidationResult()
        data class Malformed(
            val reason: String,
            val repairedSettings: GameSettings,
            val usedFullDefaults: Boolean,
            val hasValidBackup: Boolean = false
        ) : SettingsValidationResult()
    }

    private data class EvaluatedSettings(
        val validation: SettingsValidationResult,
        val outcome: SettingsLoadOutcome
    )

    /**
     * Strictly inspects `files/settings.json` for empty contents, invalid JSON syntax,
     * trailing corruption, or malformed field types/ranges, and builds a repaired fallback
     * preferring a validated `.bak` over partial salvage/defaults.
     */
    fun inspectSettingsFile(): SettingsValidationResult = synchronized(fileLock) {
        evaluateSettingsOnDiskLocked().validation
    }

    /**
     * Single unified inspection + fallback evaluator shared by both [inspectSettingsFile] and
     * [readSettingsWithOutcomeFromDisk] so validation and recovery rules never diverge.
     *
     * Never deletes or overwrites malformed primary or backup files during evaluation.
     */
    private fun evaluateSettingsOnDiskLocked(): EvaluatedSettings {
        val primaryExists = settingsFile.exists()
        val backupValid = readStrictValidBackupLocked()

        if (!primaryExists) {
            if (backupValid != null) {
                val reason = "Primary settings.json missing; validated backup is available"
                return EvaluatedSettings(
                    validation = SettingsValidationResult.Malformed(
                        reason = reason,
                        repairedSettings = backupValid,
                        usedFullDefaults = false,
                        hasValidBackup = true
                    ),
                    outcome = SettingsLoadOutcome(
                        settings = backupValid,
                        source = SettingsLoadSource.BACKUP,
                        reason = reason
                    )
                )
            }
            return EvaluatedSettings(
                validation = SettingsValidationResult.Missing,
                outcome = SettingsLoadOutcome(GameSettings(), SettingsLoadSource.MISSING)
            )
        }

        if (!settingsFile.isFile || settingsFile.length() == 0L) {
            val reason = "File is empty or unreadable"
            return fallbackFromInvalidPrimary(reason = reason, rawText = null, backupValid = backupValid)
        }

        val raw = try {
            settingsFile.readText()
        } catch (e: Exception) {
            val reason = e.message ?: "Unreadable file"
            return fallbackFromInvalidPrimary(reason = reason, rawText = null, backupValid = backupValid)
        }

        if (raw.isBlank()) {
            return fallbackFromInvalidPrimary(
                reason = "File contains only whitespace",
                rawText = null,
                backupValid = backupValid
            )
        }

        val parsedObj = try {
            val tokener = org.json.JSONTokener(raw)
            val root = tokener.nextValue()
            if (root !is JSONObject) {
                return fallbackFromInvalidPrimary(
                    reason = "Root JSON value is not an object",
                    rawText = null,
                    backupValid = backupValid
                )
            }
            if (tokener.nextClean() != '\u0000') {
                return fallbackFromInvalidPrimary(
                    reason = "Unexpected trailing characters after JSON object",
                    rawText = raw,
                    backupValid = backupValid
                )
            }
            root
        } catch (e: Exception) {
            return fallbackFromInvalidPrimary(
                reason = e.message ?: "Invalid JSON syntax",
                rawText = null,
                backupValid = backupValid
            )
        }

        val schemaError = validateSchema(parsedObj)
        if (schemaError != null) {
            return fallbackFromInvalidPrimary(
                reason = schemaError,
                rawText = raw,
                backupValid = backupValid
            )
        }

        val validSettings = parseLenientPerField(raw)
        return EvaluatedSettings(
            validation = SettingsValidationResult.Valid(validSettings),
            outcome = SettingsLoadOutcome(validSettings, SettingsLoadSource.PRIMARY)
        )
    }

    private fun fallbackFromInvalidPrimary(
        reason: String,
        rawText: String?,
        backupValid: GameSettings?
    ): EvaluatedSettings {
        if (backupValid != null) {
            return EvaluatedSettings(
                validation = SettingsValidationResult.Malformed(
                    reason = reason,
                    repairedSettings = backupValid,
                    usedFullDefaults = false,
                    hasValidBackup = true
                ),
                outcome = SettingsLoadOutcome(
                    settings = backupValid,
                    source = SettingsLoadSource.BACKUP,
                    reason = reason
                )
            )
        }
        val salvaged = rawText?.let { trySalvagePartialObject(it) }
        if (salvaged != null) {
            return EvaluatedSettings(
                validation = SettingsValidationResult.Malformed(
                    reason = reason,
                    repairedSettings = salvaged,
                    usedFullDefaults = false,
                    hasValidBackup = false
                ),
                outcome = SettingsLoadOutcome(
                    settings = salvaged,
                    source = SettingsLoadSource.SALVAGED_PARTIAL,
                    reason = reason
                )
            )
        }
        val defaults = GameSettings()
        return EvaluatedSettings(
            validation = SettingsValidationResult.Malformed(
                reason = reason,
                repairedSettings = defaults,
                usedFullDefaults = true,
                hasValidBackup = false
            ),
            outcome = SettingsLoadOutcome(
                settings = defaults,
                source = SettingsLoadSource.DEFAULTS,
                reason = reason
            )
        )
    }

    private fun trySalvagePartialObject(raw: String): GameSettings? {
        return try {
            JSONObject(raw)
            parseLenientPerField(raw)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Restores `settings.json` directly from a validated `settings.json.bak` if present and valid.
     * Preserves any malformed primary copy as `.corrupt` for diagnostics.
     */
    fun restoreBackupBlocking(): Boolean = synchronized(fileLock) {
        val backupValid = readStrictValidBackupLocked() ?: return@synchronized false
        return@synchronized repairAndSaveBlocking(backupValid)
    }

    /**
     * Repairs and atomically persists [repairedSettings] to `files/settings.json` synchronously.
     * If `settings.json` currently exists and is malformed, preserves a `.corrupt` copy for diagnostics.
     */
    fun repairAndSaveBlocking(repairedSettings: GameSettings): Boolean {
        val sanitized = sanitize(repairedSettings)
        val ok = synchronized(fileLock) {
            preserveMalformedPrimaryCopyLocked()
            val wrote = writeSettingsToDisk(sanitized, preserveExistingAsBackup = false)
            if (wrote) {
                val bakFile = File(settingsFile.parentFile, "${settingsFile.name}.bak")
                if (bakFile.exists() && !isFileStrictlyValidLocked(bakFile)) {
                    bakFile.delete()
                }
                val tmpFile = File(settingsFile.parentFile, "${settingsFile.name}.tmp")
                if (tmpFile.exists()) tmpFile.delete()
            }
            wrote
        }
        synchronized(stateLock) {
            saveVersion++
            if (ok && saveVersion > lastWrittenVersion) {
                lastWrittenVersion = saveVersion
            }
            settings = sanitized
            _settingsFlow.value = sanitized
            lastLoadOutcome = SettingsLoadOutcome(sanitized, SettingsLoadSource.PRIMARY)
        }
        return ok
    }

    private fun preserveMalformedPrimaryCopyLocked() {
        if (!settingsFile.exists() || !settingsFile.isFile) return
        if (isFileStrictlyValidLocked(settingsFile)) return
        val parent = settingsFile.parentFile ?: return
        val corruptCopy = File(parent, "${settingsFile.name}.corrupt")
        try {
            settingsFile.copyTo(corruptCopy, overwrite = true)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to preserve malformed settings diagnostic copy", e)
        }
    }

    private fun isFileStrictlyValidLocked(file: File): Boolean {
        return readStrictValidFileLocked(file) != null
    }

    private fun readStrictValidBackupLocked(): GameSettings? {
        val backup = File(settingsFile.parentFile, "${settingsFile.name}.bak")
        return readStrictValidFileLocked(backup)
    }

    private fun readStrictValidFileLocked(file: File): GameSettings? {
        if (!file.exists() || !file.isFile || file.length() == 0L) return null
        return try {
            val text = file.readText()
            if (text.isBlank()) return null
            val tokener = org.json.JSONTokener(text)
            val root = tokener.nextValue() as? JSONObject ?: return null
            if (tokener.nextClean() != '\u0000') return null
            if (validateSchema(root) != null) return null
            parseLenientPerField(text)
        } catch (_: Exception) {
            null
        }
    }

    private fun validateSchema(obj: JSONObject): String? {
        fun checkIntRange(key: String, range: IntRange): String? {
            if (!obj.has(key)) return null
            if (obj.isNull(key)) return "'$key' is null"
            val v = obj.opt(key)
            if (v !is Number) return "'$key' is not a number"
            val d = v.toDouble()
            if (!d.isFinite() || d % 1.0 != 0.0 || d.toInt() !in range) {
                return "'$key' out of valid range $range"
            }
            return null
        }

        fun checkFloatRange(key: String, min: Float, max: Float): String? {
            if (!obj.has(key)) return null
            if (obj.isNull(key)) return "'$key' is null"
            val v = obj.opt(key)
            if (v !is Number) return "'$key' is not a number"
            val f = v.toFloat()
            if (!f.isFinite() || f < min || f > max) {
                return "'$key' out of valid range $min..$max"
            }
            return null
        }

        fun checkBool(key: String): String? {
            if (!obj.has(key)) return null
            if (obj.isNull(key)) return "'$key' is null"
            if (obj.opt(key) !is Boolean) return "'$key' is not a boolean"
            return null
        }

        checkIntRange("renderDistance", GameSettings.RENDER_DISTANCE_RANGE)?.let { return it }
        checkFloatRange("sensitivity", GameSettings.MIN_SENSITIVITY, GameSettings.MAX_SENSITIVITY)?.let { return it }
        checkFloatRange("fov", GameSettings.MIN_FOV, GameSettings.MAX_FOV)?.let { return it }
        checkFloatRange("soundVolume", GameSettings.MIN_SOUND_VOLUME, GameSettings.MAX_SOUND_VOLUME)?.let { return it }
        if (obj.has("maxFps")) {
            if (obj.isNull("maxFps")) return "'maxFps' is null"
            val v = obj.opt("maxFps")
            if (v !is Number) return "'maxFps' is not a number"
            val d = v.toDouble()
            if (!d.isFinite() || d % 1.0 != 0.0 || d.toInt() !in GameSettings.VALID_MAX_FPS) {
                return "'maxFps' is not an allowed frame cap"
            }
        }
        checkFloatRange("uiScale", GameSettings.MIN_UI_SCALE, GameSettings.MAX_UI_SCALE)?.let { return it }
        checkIntRange(
            "logcatBufferSize",
            TessellateLogcatReader.MIN_BUFFER_SIZE..TessellateLogcatReader.MAX_BUFFER_SIZE
        )?.let { return it }

        val boolKeys = listOf(
            "viewBobbing",
            "mipmapping",
            "anisotropicFiltering",
            "invertYAxis",
            "autoJump",
            "showCoordinates",
            "enableDebugOptions",
            "showDebugHud",
            "showHitboxes",
            "showRamUsage",
            "enableNanoTimeProfiler",
            "useNativeMemoryPooling",
            "parallelChunkMeshing",
            "asyncMeshPrebuild",
            "enableVerboseLogging",
            "occlusionDepthPrePass",
            "enableOcclusionCulling",
            "enableUiFrequencyDecoupling",
            "enableFastBootPrefetch",
            "enableTextLayoutCache",
            "enableChunkSubDataUpload",
            "showDebugTab",
            "enableExperiments",
            "debugForceKeyboardSection",
            "debugForceMouseSection",
            "debugForceControllerSection",
            "enableSimd",
            "simdMeshingVisibilityMasks",
            "simdDirectSkylightInit",
            "simdAudioBulkProcessing",
            "simdBatchedFrustumTests",
            "simdBatchedTerrainNoise"
        )
        for (k in boolKeys) {
            checkBool(k)?.let { return it }
        }
        if (obj.has("hudFrequencyHz")) {
            if (obj.isNull("hudFrequencyHz")) return "'hudFrequencyHz' is null"
            val v = obj.opt("hudFrequencyHz")
            if (v !is Number) return "'hudFrequencyHz' is not a number"
            val d = v.toDouble()
            if (!d.isFinite() || d % 1.0 != 0.0 || d.toInt() !in GameSettings.VALID_HUD_FREQUENCY_HZ) {
                return "'hudFrequencyHz' is not an allowed HUD frequency"
            }
        }

        if (obj.has("keybinds") && !obj.isNull("keybinds") && obj.opt("keybinds") !is JSONObject) {
            return "'keybinds' is not a JSON object"
        }

        if (obj.has("modValues") && !obj.isNull("modValues") && obj.opt("modValues") !is JSONObject) {
            return "'modValues' is not a JSON object"
        }

        if (obj.has("modValueOwners") && !obj.isNull("modValueOwners") && obj.opt("modValueOwners") !is JSONObject) {
            return "'modValueOwners' is not a JSON object"
        }
        return null
    }

    private fun readSettingsWithOutcomeFromDisk(): SettingsLoadOutcome = synchronized(fileLock) {
        val evaluated = evaluateSettingsOnDiskLocked()
        if (evaluated.outcome.source != SettingsLoadSource.PRIMARY &&
            evaluated.outcome.source != SettingsLoadSource.MISSING
        ) {
            Log.w(
                TAG,
                "Settings loaded from ${evaluated.outcome.source} (${evaluated.outcome.reason ?: "fallback"})."
            )
        }
        evaluated.outcome
    }

    /**
     * Parses each setting field independently so one bad/corrupted field falls back to its
     * own default without wiping other valid user settings.
     */
    private fun parseLenientPerField(json: String): GameSettings {
        val defaults = GameSettings()
        val obj = try {
            JSONObject(json)
        } catch (e: Exception) {
            Log.w(TAG, "Malformed JSON in settings.json; falling back to defaults.", e)
            return defaults
        }

        fun readInt(key: String, defaultVal: Int): Int {
            if (!obj.has(key) || obj.isNull(key)) return defaultVal
            val raw = obj.opt(key)
            return when (raw) {
                is Number -> raw.toInt()
                is String -> raw.toIntOrNull() ?: defaultVal
                else -> defaultVal
            }
        }

        fun readFloat(key: String, defaultVal: Float): Float {
            if (!obj.has(key) || obj.isNull(key)) return defaultVal
            val raw = obj.opt(key)
            return when (raw) {
                is Number -> raw.toFloat()
                is String -> raw.toFloatOrNull() ?: defaultVal
                else -> defaultVal
            }
        }

        fun readBoolean(key: String, defaultVal: Boolean): Boolean {
            if (!obj.has(key) || obj.isNull(key)) return defaultVal
            val raw = obj.opt(key)
            return when (raw) {
                is Boolean -> raw
                is String -> when (raw.trim().lowercase()) {
                    "true" -> true
                    "false" -> false
                    else -> defaultVal
                }
                else -> defaultVal
            }
        }

        val keybindMap = LinkedHashMap<String, String>()
        val keybindObj = obj.optJSONObject("keybinds")
        if (keybindObj != null) {
            val keys = keybindObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (!keybindObj.isNull(key)) {
                    val rawId = keybindObj.opt(key)?.toString().orEmpty()
                    val parsed = com.nitrous.tessellate.input.InputBindingParser.fromNormalizedIdentifier(rawId)
                    if (parsed != null) {
                        keybindMap[key] = parsed.toStorageString()
                    } else if (rawId.isNotBlank()) {
                        Log.w(TAG, "Recovered invalid keybind '$rawId' for '$key' to unbound.")
                    }
                }
            }
        }

        val modMap = LinkedHashMap<String, String>()
        val modObj = obj.optJSONObject("modValues")
        if (modObj != null) {
            val keys = modObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (!modObj.isNull(key)) {
                    modMap[key] = modObj.opt(key)?.toString() ?: ""
                }
            }
        }

        val modOwnerMap = LinkedHashMap<String, String>()
        val modOwnerObj = obj.optJSONObject("modValueOwners")
        if (modOwnerObj != null) {
            val keys = modOwnerObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (!modOwnerObj.isNull(key)) {
                    modOwnerMap[key] = modOwnerObj.opt(key)?.toString() ?: ""
                }
            }
        }

        return sanitize(
            GameSettings(
                renderDistance = readInt("renderDistance", defaults.renderDistance),
                sensitivity = readFloat("sensitivity", defaults.sensitivity),
                fov = readFloat("fov", defaults.fov),
                soundVolume = readFloat("soundVolume", defaults.soundVolume),
                maxFps = readInt("maxFps", defaults.maxFps),
                viewBobbing = readBoolean("viewBobbing", defaults.viewBobbing),
                mipmapping = readBoolean("mipmapping", defaults.mipmapping),
                anisotropicFiltering = readBoolean("anisotropicFiltering", defaults.anisotropicFiltering),
                uiScale = readFloat("uiScale", defaults.uiScale),
                invertYAxis = readBoolean("invertYAxis", defaults.invertYAxis),
                autoJump = readBoolean("autoJump", defaults.autoJump),
                showCoordinates = readBoolean("showCoordinates", defaults.showCoordinates),
                enableDebugOptions = readBoolean("enableDebugOptions", defaults.enableDebugOptions),
                showDebugHud = readBoolean("showDebugHud", defaults.showDebugHud),
                showHitboxes = readBoolean("showHitboxes", defaults.showHitboxes),
                showRamUsage = readBoolean("showRamUsage", defaults.showRamUsage),
                enableNanoTimeProfiler = readBoolean("enableNanoTimeProfiler", defaults.enableNanoTimeProfiler),
                useNativeMemoryPooling = readBoolean("useNativeMemoryPooling", defaults.useNativeMemoryPooling),
                parallelChunkMeshing = readBoolean("parallelChunkMeshing", defaults.parallelChunkMeshing),
                asyncMeshPrebuild = readBoolean("asyncMeshPrebuild", defaults.asyncMeshPrebuild),
                logcatBufferSize = readInt("logcatBufferSize", defaults.logcatBufferSize),
                enableVerboseLogging = readBoolean("enableVerboseLogging", defaults.enableVerboseLogging),
                occlusionDepthPrePass = readBoolean("occlusionDepthPrePass", defaults.occlusionDepthPrePass),
                hudFrequencyHz = readInt("hudFrequencyHz", defaults.hudFrequencyHz),
                enableOcclusionCulling = readBoolean("enableOcclusionCulling", defaults.enableOcclusionCulling),
                enableUiFrequencyDecoupling = readBoolean("enableUiFrequencyDecoupling", defaults.enableUiFrequencyDecoupling),
                enableFastBootPrefetch = readBoolean("enableFastBootPrefetch", defaults.enableFastBootPrefetch),
                enableTextLayoutCache = readBoolean("enableTextLayoutCache", defaults.enableTextLayoutCache),
                enableChunkSubDataUpload = readBoolean("enableChunkSubDataUpload", defaults.enableChunkSubDataUpload),
                showDebugTab = readBoolean("showDebugTab", defaults.showDebugTab),
                enableExperiments = readBoolean("enableExperiments", defaults.enableExperiments),
                debugForceKeyboardSection = readBoolean("debugForceKeyboardSection", defaults.debugForceKeyboardSection),
                debugForceMouseSection = readBoolean("debugForceMouseSection", defaults.debugForceMouseSection),
                debugForceControllerSection = readBoolean("debugForceControllerSection", defaults.debugForceControllerSection),
                enableSimd = readBoolean("enableSimd", defaults.enableSimd),
                simdMeshingVisibilityMasks = readBoolean("simdMeshingVisibilityMasks", defaults.simdMeshingVisibilityMasks),
                simdDirectSkylightInit = readBoolean("simdDirectSkylightInit", defaults.simdDirectSkylightInit),
                simdAudioBulkProcessing = readBoolean("simdAudioBulkProcessing", defaults.simdAudioBulkProcessing),
                simdBatchedFrustumTests = readBoolean("simdBatchedFrustumTests", defaults.simdBatchedFrustumTests),
                simdBatchedTerrainNoise = readBoolean("simdBatchedTerrainNoise", defaults.simdBatchedTerrainNoise),
                keybinds = keybindMap,
                modValues = modMap,
                modValueOwners = modOwnerMap
            )
        )
    }

    private fun writeSettingsToDisk(
        sanitized: GameSettings,
        preserveExistingAsBackup: Boolean = true
    ): Boolean = synchronized(fileLock) {
        val parent = settingsFile.parentFile ?: settingsFile.absoluteFile.parentFile
        val tmpFile = File(parent, "${settingsFile.name}.tmp")
        val backupFile = File(parent, "${settingsFile.name}.bak")
        val backupTmpFile = File(parent, "${settingsFile.name}.bak.tmp")
        var promoted = false
        return try {
            if (parent != null && !parent.exists()) {
                parent.mkdirs()
            }
            val json = adapter.toJson(sanitized)
            val bytes = json.toByteArray(Charsets.UTF_8)

            testWriteBoundaryHook?.invoke(SettingsWriteStage.BEFORE_TMP_CREATE, settingsFile, tmpFile)

            java.io.FileOutputStream(tmpFile).use { fos ->
                fos.write(bytes)
                testWriteBoundaryHook?.invoke(SettingsWriteStage.DURING_TMP_WRITE, settingsFile, tmpFile)
                fos.flush()
                testWriteBoundaryHook?.invoke(SettingsWriteStage.BEFORE_SYNC, settingsFile, tmpFile)
                try {
                    fos.fd.sync()
                } catch (_: java.io.SyncFailedException) {
                    // Best-effort fsync: some virtualized/FUSE filesystems reject fd.sync().
                }
            }

            // Never overwrite a valid primary/backup with an unvalidated temp file
            if (readStrictValidFileLocked(tmpFile) == null) {
                throw IllegalStateException("Refusing to promote invalid temporary settings file")
            }

            testWriteBoundaryHook?.invoke(SettingsWriteStage.AFTER_SYNC_BEFORE_SWAP, settingsFile, tmpFile)

            // Snapshot known-valid primary to .bak via .bak.tmp so primary never disappears during swap
            // and a valid prior version remains retained even after atomic POSIX rename.
            val retainedValidBackup = if (preserveExistingAsBackup && isFileStrictlyValidLocked(settingsFile)) {
                testWriteBoundaryHook?.invoke(SettingsWriteStage.DURING_BACKUP_STAGE, settingsFile, tmpFile)
                val existingBytes = settingsFile.readBytes()
                java.io.FileOutputStream(backupTmpFile).use { bakFos ->
                    bakFos.write(existingBytes)
                    bakFos.flush()
                    try {
                        bakFos.fd.sync()
                    } catch (_: java.io.SyncFailedException) {
                        // Best-effort fsync: some virtualized/FUSE filesystems reject fd.sync().
                    }
                }
                if (backupTmpFile.renameTo(backupFile) ||
                    (backupFile.delete() && backupTmpFile.renameTo(backupFile))
                ) {
                    true
                } else {
                    backupTmpFile.delete()
                    false
                }
            } else {
                false
            }

            testWriteBoundaryHook?.invoke(SettingsWriteStage.DURING_TARGET_RENAME, settingsFile, tmpFile)

            val ok = if (!testForceBackupSwapFallback && !testFailOnTargetRename && tmpFile.renameTo(settingsFile)) {
                promoted = true
                if (!retainedValidBackup && backupFile.exists() && !isFileStrictlyValidLocked(backupFile)) {
                    testWriteBoundaryHook?.invoke(SettingsWriteStage.BEFORE_BACKUP_CLEANUP, settingsFile, tmpFile)
                    backupFile.delete()
                }
                true
            } else if (settingsFile.exists()) {
                val primaryWasValid = isFileStrictlyValidLocked(settingsFile)
                val movedOldToBak = if (primaryWasValid) {
                    if (backupFile.exists()) backupFile.delete()
                    settingsFile.renameTo(backupFile)
                } else {
                    // Preserve existing valid .bak if primary was already corrupt
                    settingsFile.delete()
                    false
                }
                if (!testFailOnTargetRename && tmpFile.renameTo(settingsFile)) {
                    promoted = true
                    if (!primaryWasValid && backupFile.exists() && !isFileStrictlyValidLocked(backupFile)) {
                        testWriteBoundaryHook?.invoke(SettingsWriteStage.BEFORE_BACKUP_CLEANUP, settingsFile, tmpFile)
                        backupFile.delete()
                    }
                    true
                } else {
                    if (movedOldToBak && backupFile.exists()) {
                        testWriteBoundaryHook?.invoke(SettingsWriteStage.DURING_BACKUP_RESTORE, settingsFile, tmpFile)
                        backupFile.renameTo(settingsFile)
                    }
                    false
                }
            } else {
                false
            }
            if (ok) {
                Log.i(TAG, "Settings saved successfully.")
            }
            ok
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save settings.json.", e)
            false
        } finally {
            if (!promoted && tmpFile.exists()) {
                tmpFile.delete()
            }
            if (backupTmpFile.exists()) {
                backupTmpFile.delete()
            }
        }
    }

    fun sanitize(candidate: GameSettings): GameSettings {
        val defaults = GameSettings()
        val safeRenderDistance = if (candidate.renderDistance in GameSettings.RENDER_DISTANCE_RANGE) {
            candidate.renderDistance
        } else {
            defaults.renderDistance
        }
        val safeSensitivity = if (candidate.sensitivity.isFinite()) {
            candidate.sensitivity.coerceIn(GameSettings.MIN_SENSITIVITY, GameSettings.MAX_SENSITIVITY)
        } else {
            defaults.sensitivity
        }
        val safeFov = if (candidate.fov.isFinite()) {
            candidate.fov.coerceIn(GameSettings.MIN_FOV, GameSettings.MAX_FOV)
        } else {
            defaults.fov
        }
        val safeVolume = if (candidate.soundVolume.isFinite()) {
            candidate.soundVolume.coerceIn(GameSettings.MIN_SOUND_VOLUME, GameSettings.MAX_SOUND_VOLUME)
        } else {
            defaults.soundVolume
        }
        val safeMaxFps = if (candidate.maxFps in GameSettings.VALID_MAX_FPS) {
            candidate.maxFps
        } else {
            defaults.maxFps
        }
        val safeUiScale = if (candidate.uiScale.isFinite()) {
            candidate.uiScale.coerceIn(GameSettings.MIN_UI_SCALE, GameSettings.MAX_UI_SCALE)
        } else {
            defaults.uiScale
        }
        val safeLogcatBufferSize = if (
            candidate.logcatBufferSize in
            TessellateLogcatReader.MIN_BUFFER_SIZE..TessellateLogcatReader.MAX_BUFFER_SIZE
        ) {
            candidate.logcatBufferSize
        } else {
            defaults.logcatBufferSize
        }
        return GameSettings(
            renderDistance = safeRenderDistance,
            sensitivity = safeSensitivity,
            fov = safeFov,
            soundVolume = safeVolume,
            maxFps = safeMaxFps,
            viewBobbing = candidate.viewBobbing,
            mipmapping = candidate.mipmapping,
            anisotropicFiltering = candidate.anisotropicFiltering,
            uiScale = safeUiScale,
            invertYAxis = candidate.invertYAxis,
            autoJump = candidate.autoJump,
            showCoordinates = candidate.showCoordinates,
            enableDebugOptions = candidate.enableDebugOptions,
            showDebugHud = candidate.showDebugHud,
            showHitboxes = candidate.showHitboxes,
            showRamUsage = candidate.showRamUsage,
            enableNanoTimeProfiler = candidate.enableNanoTimeProfiler,
            useNativeMemoryPooling = candidate.useNativeMemoryPooling,
            parallelChunkMeshing = candidate.parallelChunkMeshing,
            asyncMeshPrebuild = candidate.asyncMeshPrebuild,
            logcatBufferSize = safeLogcatBufferSize,
            enableVerboseLogging = candidate.enableVerboseLogging,
            occlusionDepthPrePass = candidate.occlusionDepthPrePass,
            hudFrequencyHz = if (candidate.hudFrequencyHz in GameSettings.VALID_HUD_FREQUENCY_HZ) {
                candidate.hudFrequencyHz
            } else {
                defaults.hudFrequencyHz
            },
            enableOcclusionCulling = candidate.enableOcclusionCulling,
            enableUiFrequencyDecoupling = candidate.enableUiFrequencyDecoupling,
            enableFastBootPrefetch = candidate.enableFastBootPrefetch,
            enableTextLayoutCache = candidate.enableTextLayoutCache,
            enableChunkSubDataUpload = candidate.enableChunkSubDataUpload,
            showDebugTab = candidate.showDebugTab,
            enableExperiments = candidate.enableExperiments,
            debugForceKeyboardSection = candidate.debugForceKeyboardSection,
            debugForceMouseSection = candidate.debugForceMouseSection,
            debugForceControllerSection = candidate.debugForceControllerSection,
            enableSimd = candidate.enableSimd,
            simdMeshingVisibilityMasks = candidate.simdMeshingVisibilityMasks,
            simdDirectSkylightInit = candidate.simdDirectSkylightInit,
            simdAudioBulkProcessing = candidate.simdAudioBulkProcessing,
            simdBatchedFrustumTests = candidate.simdBatchedFrustumTests,
            simdBatchedTerrainNoise = candidate.simdBatchedTerrainNoise,
            keybinds = candidate.keybinds.mapNotNull { (k, v) ->
                com.nitrous.tessellate.input.InputBindingParser.fromNormalizedIdentifier(v)
                    ?.let { k to it.toStorageString() }
            }.toMap(),
            modValues = candidate.modValues.toMap(),
            modValueOwners = candidate.modValueOwners.toMap()
        )
    }

    companion object {
        const val TAG = "SettingsManager"
        const val SETTINGS_FILE_NAME = "settings.json"

        fun resolveSettingsFile(context: Context): File {
            return File(WorldSaveManager.getBaseFilesDir(context), SETTINGS_FILE_NAME)
        }
    }
}
