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

    @Volatile
    var lastSaveJob: Job? = null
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
     * [settings] and [settingsFlow] on [Dispatchers.Main], falling back per-field to defaults
     * when missing or invalid.
     */
    fun loadSettings(onLoaded: ((GameSettings) -> Unit)? = null): Job {
        val loadStartVersion = synchronized(stateLock) { saveVersion }
        return scope.launch(ioDispatcher) {
            val loaded = readSettingsFromDisk()
            withContext(mainDispatcher) {
                val applied = synchronized(stateLock) {
                    if (saveVersion == loadStartVersion) {
                        settings = loaded
                        _settingsFlow.value = loaded
                        true
                    } else {
                        false
                    }
                }
                if (applied) {
                    onLoaded?.invoke(loaded)
                }
            }
        }
    }

    /**
     * Reads [GameSettings] synchronously from disk (useful on initial startup or tests).
     */
    fun loadSettingsBlocking(): GameSettings {
        val loaded = readSettingsFromDisk()
        synchronized(stateLock) {
            settings = loaded
            _settingsFlow.value = loaded
        }
        return loaded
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
            val usedFullDefaults: Boolean
        ) : SettingsValidationResult()
    }

    /**
     * Strictly inspects `files/settings.json` for empty contents, invalid JSON syntax,
     * trailing corruption, or malformed field types/ranges, and builds a repaired fallback.
     */
    fun inspectSettingsFile(): SettingsValidationResult = synchronized(fileLock) {
        if (!settingsFile.exists()) {
            return@synchronized SettingsValidationResult.Missing
        }
        if (!settingsFile.isFile || settingsFile.length() == 0L) {
            val backupValid = readStrictValidBackupLocked()
            return@synchronized SettingsValidationResult.Malformed(
                reason = "File is empty or unreadable",
                repairedSettings = backupValid ?: GameSettings(),
                usedFullDefaults = backupValid == null
            )
        }
        val raw = try {
            settingsFile.readText()
        } catch (e: Exception) {
            val backupValid = readStrictValidBackupLocked()
            return@synchronized SettingsValidationResult.Malformed(
                reason = e.message ?: "Unreadable file",
                repairedSettings = backupValid ?: GameSettings(),
                usedFullDefaults = backupValid == null
            )
        }
        if (raw.isBlank()) {
            val backupValid = readStrictValidBackupLocked()
            return@synchronized SettingsValidationResult.Malformed(
                reason = "File contains only whitespace",
                repairedSettings = backupValid ?: GameSettings(),
                usedFullDefaults = backupValid == null
            )
        }

        val parsedObj = try {
            val tokener = org.json.JSONTokener(raw)
            val root = tokener.nextValue()
            if (root !is JSONObject) {
                val backupValid = readStrictValidBackupLocked()
                return@synchronized SettingsValidationResult.Malformed(
                    reason = "Root JSON value is not an object",
                    repairedSettings = backupValid ?: GameSettings(),
                    usedFullDefaults = backupValid == null
                )
            }
            if (tokener.nextClean() != '\u0000') {
                val backupValid = readStrictValidBackupLocked()
                return@synchronized SettingsValidationResult.Malformed(
                    reason = "Unexpected trailing characters after JSON object",
                    repairedSettings = backupValid ?: parseLenientPerField(raw),
                    usedFullDefaults = false
                )
            }
            root
        } catch (e: Exception) {
            val backupValid = readStrictValidBackupLocked()
            return@synchronized SettingsValidationResult.Malformed(
                reason = e.message ?: "Invalid JSON syntax",
                repairedSettings = backupValid ?: GameSettings(),
                usedFullDefaults = backupValid == null
            )
        }

        val schemaError = validateSchema(parsedObj)
        if (schemaError != null) {
            val repaired = parseLenientPerField(raw)
            return@synchronized SettingsValidationResult.Malformed(
                reason = schemaError,
                repairedSettings = repaired,
                usedFullDefaults = false
            )
        }

        return@synchronized SettingsValidationResult.Valid(parseLenientPerField(raw))
    }

    /**
     * Repairs and atomically persists [repairedSettings] to `files/settings.json` synchronously.
     */
    fun repairAndSaveBlocking(repairedSettings: GameSettings): Boolean {
        val sanitized = sanitize(repairedSettings)
        val ok = synchronized(fileLock) {
            val wrote = writeSettingsToDisk(sanitized)
            if (wrote) {
                val bakFile = File(settingsFile.parentFile, "${settingsFile.name}.bak")
                if (bakFile.exists()) bakFile.delete()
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
        }
        return ok
    }

    private fun readStrictValidBackupLocked(): GameSettings? {
        val backup = File(settingsFile.parentFile, "${settingsFile.name}.bak")
        if (!backup.exists() || !backup.isFile || backup.length() == 0L) return null
        return try {
            val text = backup.readText()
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

        checkIntRange("renderDistance", 1..16)?.let { return it }
        checkFloatRange("sensitivity", 0.05f, 2.0f)?.let { return it }
        checkFloatRange("fov", 30.0f, 110.0f)?.let { return it }
        checkFloatRange("soundVolume", 0.0f, 1.0f)?.let { return it }
        if (obj.has("maxFps")) {
            if (obj.isNull("maxFps")) return "'maxFps' is null"
            val v = obj.opt("maxFps")
            if (v !is Number) return "'maxFps' is not a number"
            val d = v.toDouble()
            if (!d.isFinite() || d % 1.0 != 0.0 || d.toInt() !in GameSettings.VALID_MAX_FPS) {
                return "'maxFps' is not an allowed frame cap"
            }
        }
        checkFloatRange("uiScale", 0.75f, 1.25f)?.let { return it }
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
            "enableVerboseLogging"
        )
        for (k in boolKeys) {
            checkBool(k)?.let { return it }
        }

        if (obj.has("modValues") && !obj.isNull("modValues") && obj.opt("modValues") !is JSONObject) {
            return "'modValues' is not a JSON object"
        }
        return null
    }

    private fun readSettingsFromDisk(): GameSettings = synchronized(fileLock) {
        val target = if (settingsFile.exists() && settingsFile.isFile && settingsFile.length() > 0L) {
            settingsFile
        } else {
            val backup = File(settingsFile.parentFile, "${settingsFile.name}.bak")
            if (backup.exists() && backup.isFile && backup.length() > 0L) backup else settingsFile
        }
        if (!target.exists() || !target.isFile || target.length() == 0L) {
            return GameSettings()
        }

        return try {
            val json = target.readText()
            if (json.isBlank()) {
                return GameSettings()
            }
            parseLenientPerField(json)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse settings.json; falling back to defaults.", e)
            GameSettings()
        }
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
                modValues = modMap
            )
        )
    }

    private fun writeSettingsToDisk(sanitized: GameSettings): Boolean = synchronized(fileLock) {
        return try {
            val parent = settingsFile.parentFile
            if (parent != null && !parent.exists()) {
                parent.mkdirs()
            }
            val json = adapter.toJson(sanitized)
            val tmpFile = File(parent ?: settingsFile.absoluteFile.parentFile, "${settingsFile.name}.tmp")
            val backupFile = File(parent ?: settingsFile.absoluteFile.parentFile, "${settingsFile.name}.bak")
            
            java.io.FileOutputStream(tmpFile).use { fos ->
                fos.write(json.toByteArray(Charsets.UTF_8))
                fos.flush()
                try {
                    fos.fd.sync()
                } catch (_: java.io.SyncFailedException) {}
            }
            
            val ok = if (tmpFile.renameTo(settingsFile)) {
                if (backupFile.exists()) backupFile.delete()
                true
            } else if (settingsFile.exists()) {
                if (backupFile.exists()) backupFile.delete()
                if (settingsFile.renameTo(backupFile)) {
                    if (tmpFile.renameTo(settingsFile)) {
                        backupFile.delete()
                        true
                    } else {
                        backupFile.renameTo(settingsFile)
                        tmpFile.delete()
                        false
                    }
                } else {
                    tmpFile.delete()
                    false
                }
            } else {
                tmpFile.delete()
                false
            }
            if (ok) {
                Log.i(TAG, "Settings saved successfully.")
            }
            ok
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save settings.json.", e)
            false
        }
    }

    fun sanitize(candidate: GameSettings): GameSettings {
        val defaults = GameSettings()
        val safeRenderDistance = if (candidate.renderDistance in 1..16) {
            candidate.renderDistance
        } else {
            defaults.renderDistance
        }
        val safeSensitivity = if (candidate.sensitivity.isFinite()) {
            candidate.sensitivity.coerceIn(0.05f, 2.0f)
        } else {
            defaults.sensitivity
        }
        val safeFov = if (candidate.fov.isFinite()) {
            candidate.fov.coerceIn(30.0f, 110.0f)
        } else {
            defaults.fov
        }
        val safeVolume = if (candidate.soundVolume.isFinite()) {
            candidate.soundVolume.coerceIn(0.0f, 1.0f)
        } else {
            defaults.soundVolume
        }
        val safeMaxFps = if (candidate.maxFps in GameSettings.VALID_MAX_FPS) {
            candidate.maxFps
        } else {
            defaults.maxFps
        }
        val safeUiScale = if (candidate.uiScale.isFinite()) {
            candidate.uiScale.coerceIn(0.75f, 1.25f)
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
            modValues = candidate.modValues.toMap()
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
