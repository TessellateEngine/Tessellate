package com.nitrous.tessellate.settings

import android.content.Context
import android.util.Log
import com.nitrous.tessellate.logging.TessellateLogcatReader
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.karmi.Moshi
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
import com.nitrous.tessellate.karmi.dom.KarmiJsonObject as JSONObject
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
            val tokener = com.nitrous.tessellate.karmi.dom.KarmiJsonTokener(raw)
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
            val tokener = com.nitrous.tessellate.karmi.dom.KarmiJsonTokener(text)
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
        checkIntRange("meshingWorkerThreads", GameSettings.MESHING_WORKER_RANGE)?.let { return it }
        checkIntRange("lightingProcessingBudgetUs", GameSettings.LIGHTING_BUDGET_US_RANGE)?.let { return it }
        checkIntRange("simulationTimeBudgetMs", GameSettings.SIMULATION_BUDGET_MS_RANGE)?.let { return it }
        checkFloatRange("nearClipDistance", GameSettings.MIN_NEAR_CLIP, GameSettings.MAX_NEAR_CLIP)?.let { return it }
        checkFloatRange("farClipDistance", GameSettings.MIN_FAR_CLIP, GameSettings.MAX_FAR_CLIP)?.let { return it }
        checkFloatRange("spatialReferenceDistance", GameSettings.MIN_REF_DISTANCE, GameSettings.MAX_REF_DISTANCE)?.let { return it }
        checkFloatRange("spatialDistanceRolloff", GameSettings.MIN_ROLLOFF, GameSettings.MAX_ROLLOFF)?.let { return it }
        checkIntRange("toastDisplayDurationMs", GameSettings.TOAST_DURATION_MS_RANGE)?.let { return it }
        checkIntRange("meshingInFlightLimit", GameSettings.MESHING_IN_FLIGHT_RANGE)?.let { return it }
        checkIntRange("lightingFallbackThresholdUs", GameSettings.LIGHTING_FALLBACK_US_RANGE)?.let { return it }
        checkFloatRange("voiceTierThresholdScale", GameSettings.MIN_VOICE_TIER_SCALE, GameSettings.MAX_VOICE_TIER_SCALE)?.let { return it }
        checkIntRange("nativePoolCapacity", GameSettings.NATIVE_POOL_CAPACITY_RANGE)?.let { return it }
        checkIntRange("simulationCatchUpLimit", GameSettings.SIMULATION_CATCHUP_RANGE)?.let { return it }
        checkBool("voiceQualityAdaptationEnabled")?.let { return it }
        if (obj.has("nativeBufferSizeKb")) {
            val v = obj.opt("nativeBufferSizeKb")
            if (v !is Number || v.toInt() !in GameSettings.VALID_NATIVE_BUFFER_KB) {
                return "'nativeBufferSizeKb' is not an allowed buffer size"
            }
        }
        if (obj.has("spatialAttenuationModel")) {
            val v = obj.opt("spatialAttenuationModel")
            if (v !is String || v !in GameSettings.VALID_ATTENUATION_MODELS) {
                return "'spatialAttenuationModel' is not a valid attenuation model"
            }
        }
        if (obj.has("forceLightingPath")) {
            val v = obj.opt("forceLightingPath")
            if (v !is String || v !in GameSettings.VALID_FORCE_LIGHTING_PATHS) {
                return "'forceLightingPath' is not a valid lighting path"
            }
        }
        if (obj.has("uiFrequencyHz")) {
            val v = obj.opt("uiFrequencyHz")
            if (v !is Number || v.toInt() !in GameSettings.VALID_UI_GUI_FREQUENCY_HZ) {
                return "'uiFrequencyHz' is not an allowed UI frequency"
            }
        }
        if (obj.has("guiFrequencyHz")) {
            val v = obj.opt("guiFrequencyHz")
            if (v !is Number || v.toInt() !in GameSettings.VALID_UI_GUI_FREQUENCY_HZ) {
                return "'guiFrequencyHz' is not an allowed GUI frequency"
            }
        }
        checkBool("smoothLightingEnabled")?.let { return it }
        checkBool("smoothLightingInterpolation")?.let { return it }
        checkBool("smoothLightingBitwiseOpt")?.let { return it }
        checkBool("smoothLightingBitwiseSimd")?.let { return it }
        checkBool("ambientOcclusionEnabled")?.let { return it }
        if (obj.has("smoothLightingProfile")) {
            val v = obj.opt("smoothLightingProfile")
            if (v !is String || v !in GameSettings.VALID_SMOOTH_LIGHTING_PROFILES) {
                return "'smoothLightingProfile' is not a valid profile"
            }
        }
        if (obj.has("smoothLightingBlockShapeEval")) {
            val v = obj.opt("smoothLightingBlockShapeEval")
            if (v !is String || v !in GameSettings.VALID_BLOCK_SHAPE_EVAL_MODES) {
                return "'smoothLightingBlockShapeEval' is not a valid block shape eval mode"
            }
        }
        if (obj.has("minificationFilter")) {
            val v = obj.opt("minificationFilter")
            if (v !is String || v !in GameSettings.VALID_MIN_FILTERS) {
                return "'minificationFilter' is not a valid minification filter"
            }
        }
        if (obj.has("magnificationFilter")) {
            val v = obj.opt("magnificationFilter")
            if (v !is String || v !in GameSettings.VALID_MAG_FILTERS) {
                return "'magnificationFilter' is not a valid magnification filter"
            }
        }
        if (obj.has("anisotropicLevel")) {
            val v = obj.opt("anisotropicLevel")
            if (v !is Number || !v.toDouble().isFinite() || v.toDouble() % 1.0 != 0.0 || v.toInt() < 1) {
                return "'anisotropicLevel' must be a positive integer"
            }
        }
        checkFloatRange("lodBias", GameSettings.MIN_LOD_BIAS, GameSettings.MAX_LOD_BIAS)?.let { return it }
        checkIntRange("mipCap", GameSettings.MIP_CAP_RANGE)?.let { return it }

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

    @Volatile
    internal var testDiskReadOverride: ((attempt: Int) -> GameSettings?)? = null

    @Volatile
    internal var lastReadAttemptCount: Int = 0
        private set

    @Volatile
    internal var lastReadRetryCount: Int = 0
        private set

    private fun readSettingsWithOutcomeFromDisk(): SettingsLoadOutcome = synchronized(fileLock) {
        var lastOutcome: SettingsLoadOutcome? = null
        var lastError: Throwable? = null
        var attempt = 0

        while (attempt <= MAX_SETTINGS_READ_RETRIES) {
            val override = testDiskReadOverride
            val evaluated: EvaluatedSettings? = try {
                if (override != null) {
                    val result = override.invoke(attempt)
                    if (result != null) {
                        val clean = sanitize(result)
                        EvaluatedSettings(
                            validation = SettingsValidationResult.Valid(clean),
                            outcome = SettingsLoadOutcome(clean, SettingsLoadSource.PRIMARY)
                        )
                    } else {
                        null
                    }
                } else {
                    evaluateSettingsOnDiskLocked()
                }
            } catch (t: Throwable) {
                lastError = t
                null
            }

            lastReadAttemptCount = attempt + 1
            lastReadRetryCount = attempt

            if (evaluated != null) {
                lastOutcome = evaluated.outcome
                val src = evaluated.outcome.source
                if (src == SettingsLoadSource.PRIMARY ||
                    src == SettingsLoadSource.BACKUP ||
                    src == SettingsLoadSource.MISSING
                ) {
                    if (src == SettingsLoadSource.BACKUP) {
                        Log.w(
                            TAG,
                            "Settings loaded from BACKUP (${evaluated.outcome.reason ?: "fallback"}) on attempt ${attempt + 1}."
                        )
                    } else if (src == SettingsLoadSource.MISSING) {
                        Log.i(TAG, "No settings.json found on disk; booting with defaults.")
                    }
                    return@synchronized evaluated.outcome
                }
            }
            attempt++
        }

        val fallbackOutcome = lastOutcome ?: SettingsLoadOutcome(
            settings = GameSettings(),
            source = SettingsLoadSource.DEFAULTS,
            reason = lastError?.message ?: "Settings read failed after $MAX_SETTINGS_READ_RETRIES retries"
        )
        Log.e(
            TAG,
            "Settings read failed after $MAX_SETTINGS_READ_RETRIES retries (${lastReadAttemptCount} attempts); " +
                "using ${fallbackOutcome.source} (${fallbackOutcome.reason ?: "defaults"}) and continuing boot.",
            lastError
        )
        fallbackOutcome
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
                meshingWorkerThreads = readInt("meshingWorkerThreads", defaults.meshingWorkerThreads),
                lightingProcessingBudgetUs = readInt("lightingProcessingBudgetUs", defaults.lightingProcessingBudgetUs),
                simulationTimeBudgetMs = readInt("simulationTimeBudgetMs", defaults.simulationTimeBudgetMs),
                nearClipDistance = readFloat("nearClipDistance", defaults.nearClipDistance),
                farClipDistance = readFloat("farClipDistance", defaults.farClipDistance),
                spatialAttenuationModel = obj.optString("spatialAttenuationModel", defaults.spatialAttenuationModel),
                spatialReferenceDistance = readFloat("spatialReferenceDistance", defaults.spatialReferenceDistance),
                spatialDistanceRolloff = readFloat("spatialDistanceRolloff", defaults.spatialDistanceRolloff),
                toastDisplayDurationMs = readInt("toastDisplayDurationMs", defaults.toastDisplayDurationMs),
                meshingInFlightLimit = readInt("meshingInFlightLimit", defaults.meshingInFlightLimit),
                lightingFallbackThresholdUs = readInt("lightingFallbackThresholdUs", defaults.lightingFallbackThresholdUs),
                forceLightingPath = obj.optString("forceLightingPath", defaults.forceLightingPath),
                voiceTierThresholdScale = readFloat("voiceTierThresholdScale", defaults.voiceTierThresholdScale),
                nativeBufferSizeKb = readInt("nativeBufferSizeKb", defaults.nativeBufferSizeKb),
                nativePoolCapacity = readInt("nativePoolCapacity", defaults.nativePoolCapacity),
                simulationCatchUpLimit = readInt("simulationCatchUpLimit", defaults.simulationCatchUpLimit),
                voiceQualityAdaptationEnabled = readBoolean("voiceQualityAdaptationEnabled", defaults.voiceQualityAdaptationEnabled),
                uiFrequencyHz = readInt("uiFrequencyHz", defaults.uiFrequencyHz),
                guiFrequencyHz = readInt("guiFrequencyHz", defaults.guiFrequencyHz),
                smoothLightingEnabled = readBoolean("smoothLightingEnabled", defaults.smoothLightingEnabled),
                smoothLightingProfile = obj.optString("smoothLightingProfile", defaults.smoothLightingProfile),
                smoothLightingInterpolation = readBoolean("smoothLightingInterpolation", defaults.smoothLightingInterpolation),
                smoothLightingBlockShapeEval = obj.optString("smoothLightingBlockShapeEval", defaults.smoothLightingBlockShapeEval),
                smoothLightingBitwiseOpt = readBoolean("smoothLightingBitwiseOpt", defaults.smoothLightingBitwiseOpt),
                smoothLightingBitwiseSimd = readBoolean("smoothLightingBitwiseSimd", defaults.smoothLightingBitwiseSimd),
                ambientOcclusionEnabled = readBoolean("ambientOcclusionEnabled", defaults.ambientOcclusionEnabled),
                minificationFilter = obj.optString("minificationFilter", defaults.minificationFilter),
                magnificationFilter = obj.optString("magnificationFilter", defaults.magnificationFilter),
                anisotropicLevel = readInt("anisotropicLevel", defaults.anisotropicLevel),
                lodBias = readFloat("lodBias", defaults.lodBias),
                mipCap = readInt("mipCap", defaults.mipCap),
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
            meshingWorkerThreads = candidate.meshingWorkerThreads.coerceIn(GameSettings.MESHING_WORKER_RANGE),
            lightingProcessingBudgetUs = candidate.lightingProcessingBudgetUs.coerceIn(GameSettings.LIGHTING_BUDGET_US_RANGE),
            simulationTimeBudgetMs = candidate.simulationTimeBudgetMs.coerceIn(GameSettings.SIMULATION_BUDGET_MS_RANGE),
            nearClipDistance = NearFarRatioGuard.guard(
                candidate.nearClipDistance,
                candidate.farClipDistance,
                safeRenderDistance
            ).near,
            farClipDistance = NearFarRatioGuard.guard(
                candidate.nearClipDistance,
                candidate.farClipDistance,
                safeRenderDistance
            ).far,
            spatialAttenuationModel = if (candidate.spatialAttenuationModel in GameSettings.VALID_ATTENUATION_MODELS) {
                candidate.spatialAttenuationModel
            } else {
                defaults.spatialAttenuationModel
            },
            spatialReferenceDistance = if (candidate.spatialReferenceDistance.isFinite()) {
                candidate.spatialReferenceDistance.coerceIn(GameSettings.MIN_REF_DISTANCE, GameSettings.MAX_REF_DISTANCE)
            } else {
                defaults.spatialReferenceDistance
            },
            spatialDistanceRolloff = if (candidate.spatialDistanceRolloff.isFinite()) {
                candidate.spatialDistanceRolloff.coerceIn(GameSettings.MIN_ROLLOFF, GameSettings.MAX_ROLLOFF)
            } else {
                defaults.spatialDistanceRolloff
            },
            toastDisplayDurationMs = candidate.toastDisplayDurationMs.coerceIn(GameSettings.TOAST_DURATION_MS_RANGE),
            meshingInFlightLimit = candidate.meshingInFlightLimit.coerceIn(GameSettings.MESHING_IN_FLIGHT_RANGE),
            lightingFallbackThresholdUs = candidate.lightingFallbackThresholdUs.coerceIn(GameSettings.LIGHTING_FALLBACK_US_RANGE),
            forceLightingPath = if (candidate.forceLightingPath in GameSettings.VALID_FORCE_LIGHTING_PATHS) {
                candidate.forceLightingPath
            } else {
                defaults.forceLightingPath
            },
            voiceTierThresholdScale = if (candidate.voiceTierThresholdScale.isFinite()) {
                candidate.voiceTierThresholdScale.coerceIn(GameSettings.MIN_VOICE_TIER_SCALE, GameSettings.MAX_VOICE_TIER_SCALE)
            } else {
                defaults.voiceTierThresholdScale
            },
            nativeBufferSizeKb = if (candidate.nativeBufferSizeKb in GameSettings.VALID_NATIVE_BUFFER_KB) {
                candidate.nativeBufferSizeKb
            } else {
                defaults.nativeBufferSizeKb
            },
            nativePoolCapacity = candidate.nativePoolCapacity.coerceIn(GameSettings.NATIVE_POOL_CAPACITY_RANGE),
            simulationCatchUpLimit = candidate.simulationCatchUpLimit.coerceIn(GameSettings.SIMULATION_CATCHUP_RANGE),
            voiceQualityAdaptationEnabled = candidate.voiceQualityAdaptationEnabled,
            uiFrequencyHz = if (candidate.uiFrequencyHz in GameSettings.VALID_UI_GUI_FREQUENCY_HZ) {
                candidate.uiFrequencyHz
            } else {
                defaults.uiFrequencyHz
            },
            guiFrequencyHz = if (candidate.guiFrequencyHz in GameSettings.VALID_UI_GUI_FREQUENCY_HZ) {
                candidate.guiFrequencyHz
            } else {
                defaults.guiFrequencyHz
            },
            distanceFogEnabled = candidate.distanceFogEnabled,
            leavesQualityMode = if (candidate.leavesQualityMode in GameSettings.VALID_LEAVES_QUALITY) {
                candidate.leavesQualityMode
            } else {
                defaults.leavesQualityMode
            },
            distantViewEnabled = candidate.distantViewEnabled,
            distantViewDistanceChunks = com.nitrous.tessellate.world.DistantViewDistances.enforce(
                candidate.distantViewDistanceChunks,
                candidate.layer2DistanceChunks,
                candidate.layer3DistanceChunks
            ).distantViewDistanceChunks,
            layer2DistanceChunks = com.nitrous.tessellate.world.DistantViewDistances.enforce(
                candidate.distantViewDistanceChunks,
                candidate.layer2DistanceChunks,
                candidate.layer3DistanceChunks
            ).layer2DistanceChunks,
            layer3DistanceChunks = com.nitrous.tessellate.world.DistantViewDistances.enforce(
                candidate.distantViewDistanceChunks,
                candidate.layer2DistanceChunks,
                candidate.layer3DistanceChunks
            ).layer3DistanceChunks,
            lodQualityPreset = if (candidate.lodQualityPreset in GameSettings.VALID_LOD_QUALITY) candidate.lodQualityPreset else defaults.lodQualityPreset,
            lodUpdateRateHz = if (candidate.lodUpdateRateHz in GameSettings.VALID_LOD_UPDATE_RATE) candidate.lodUpdateRateHz else defaults.lodUpdateRateHz,
            farplaneMode = if (candidate.farplaneMode in GameSettings.VALID_FARPLANE_MODES) candidate.farplaneMode else defaults.farplaneMode,
            layer2EntitiesEnabled = candidate.layer2EntitiesEnabled,
            layer3Style = if (candidate.layer3Style in GameSettings.VALID_LAYER3_STYLES) candidate.layer3Style else defaults.layer3Style,
            lodCellSize = if (candidate.lodCellSize in GameSettings.VALID_LOD_CELL_SIZES) candidate.lodCellSize else defaults.lodCellSize,
            lodMaxCellSize = if (candidate.lodMaxCellSize in GameSettings.VALID_LOD_MAX_CELL_SIZES) {
                maxOf(candidate.lodMaxCellSize, if (candidate.lodCellSize in GameSettings.VALID_LOD_CELL_SIZES) candidate.lodCellSize else defaults.lodCellSize)
            } else {
                defaults.lodMaxCellSize
            },
            layer3EntityPolicy = if (candidate.layer3EntityPolicy in GameSettings.VALID_LAYER3_ENTITY_POLICIES) candidate.layer3EntityPolicy else defaults.layer3EntityPolicy,
            lodMergeAxis = if (candidate.lodMergeAxis in GameSettings.VALID_LOD_MERGE_AXES) candidate.lodMergeAxis else defaults.lodMergeAxis,
            lodClipDistanceBlocks = if (candidate.lodClipDistanceBlocks.isFinite()) {
                candidate.lodClipDistanceBlocks.coerceIn(GameSettings.MIN_LOD_CLIP_DISTANCE, GameSettings.MAX_LOD_CLIP_DISTANCE)
            } else {
                defaults.lodClipDistanceBlocks
            },
            lodFadeEnabled = candidate.lodFadeEnabled,
            lodBackfaceCulling = candidate.lodBackfaceCulling,
            lodCaveCulling = candidate.lodCaveCulling,
            lodPauseOnFastMovement = candidate.lodPauseOnFastMovement,
            lodMemoryProfile = if (candidate.lodMemoryProfile in GameSettings.VALID_LOD_MEMORY_PROFILES) candidate.lodMemoryProfile else defaults.lodMemoryProfile,
            layer2LightSource = if (candidate.layer2LightSource in GameSettings.VALID_LAYER2_LIGHT_SOURCES) candidate.layer2LightSource else defaults.layer2LightSource,
            layer3TextureSampling = candidate.layer3TextureSampling,
            smoothLightingEnabled = candidate.smoothLightingEnabled,
            smoothLightingProfile = candidate.smoothLightingProfile.trim().lowercase().let {
                if (it in GameSettings.VALID_SMOOTH_LIGHTING_PROFILES) it else defaults.smoothLightingProfile
            },
            smoothLightingInterpolation = candidate.smoothLightingInterpolation,
            smoothLightingBlockShapeEval = candidate.smoothLightingBlockShapeEval.trim().lowercase().let {
                if (it in GameSettings.VALID_BLOCK_SHAPE_EVAL_MODES) it else defaults.smoothLightingBlockShapeEval
            },
            smoothLightingBitwiseOpt = candidate.smoothLightingBitwiseOpt,
            smoothLightingBitwiseSimd = candidate.smoothLightingBitwiseSimd,
            ambientOcclusionEnabled = candidate.ambientOcclusionEnabled,
            particleQuality = if (candidate.particleQuality in GameSettings.VALID_PARTICLE_QUALITY) candidate.particleQuality else defaults.particleQuality,
            minificationFilter = candidate.minificationFilter.trim().lowercase().let {
                if (it in GameSettings.VALID_MIN_FILTERS) it else defaults.minificationFilter
            },
            magnificationFilter = candidate.magnificationFilter.trim().lowercase().let {
                if (it in GameSettings.VALID_MAG_FILTERS) it else defaults.magnificationFilter
            },
            // Intentionally NO bounds clamp on anisotropicLevel per TDD-035.7b §3
            anisotropicLevel = if (candidate.anisotropicLevel >= 1) candidate.anisotropicLevel else defaults.anisotropicLevel,
            lodBias = if (candidate.lodBias.isFinite()) {
                candidate.lodBias.coerceIn(GameSettings.MIN_LOD_BIAS, GameSettings.MAX_LOD_BIAS)
            } else {
                defaults.lodBias
            },
            mipCap = candidate.mipCap.coerceIn(GameSettings.MIP_CAP_RANGE),
            lodRotEnabled = candidate.lodRotEnabled,
            distanceTierReturnFormat = candidate.distanceTierReturnFormat.trim().lowercase().let {
                if (it in GameSettings.VALID_DISTANCE_TIER_FORMATS) it else defaults.distanceTierReturnFormat
            },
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
        const val MAX_SETTINGS_READ_RETRIES = 32

        fun resolveSettingsFile(context: Context): File {
            return File(WorldSaveManager.getBaseFilesDir(context), SETTINGS_FILE_NAME)
        }
    }
}
