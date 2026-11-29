package com.nitrous.tessellate.watchdog

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.registry.AndroidContentAssetSource
import com.nitrous.tessellate.registry.AndroidRegistryBootstrap
import com.nitrous.tessellate.registry.CborRegistryCache
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.settings.GameSettings
import com.nitrous.tessellate.settings.SettingsManager
import com.nitrous.tessellate.ui.BitmapFontRenderer
import com.nitrous.tessellate.ui.UiLayoutLoader
import java.io.File

enum class WatchdogIssueKind {
    MALFORMED_SETTINGS,
    MALFORMED_CBOR_CACHE,
    MALFORMED_UI_LAYOUT,
    MALFORMED_FONT_CONFIG,
    STARTUP_FREEZE
}

data class WatchdogIssue(
    val kind: WatchdogIssueKind,
    val title: String = "TESSELLATE FROZE",
    val displayFilePath: String,
    val statusLine: String = "Was MALFORMED",
    val detailText: String,
    val replaceButtonLabel: String = "Replace",
    val replaceDescription: String = "Replace with repaired version or default settings",
    val closeButtonLabel: String = "Close",
    val closeDescription: String = "Closes app",
    val targetFile: File? = null,
    val repairedSettings: GameSettings? = null
) {
    fun formatTerminalMessage(): String = "File: $displayFilePath\n$statusLine"
}

/**
 * Loading-screen watchdog that performs immediate startup file integrity checks
 * (`files/settings.json`, registry CBOR cache, UI layout, font config) and monitors
 * the OpenGL render heartbeat until the first frame completes.
 */
class StartupWatchdog(
    private val context: Context,
    private val engine: TessellateEngine,
    private val freezeTimeoutMs: Long = DEFAULT_FREEZE_TIMEOUT_MS,
    private val onIssueDetected: (WatchdogIssue) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var isStarted = false
    private var isResumed = true
    private var isDisposed = false
    private var hasReportedCurrentIssue = false

    private val freezeTimeoutRunnable = Runnable {
        if (isDisposed || !isResumed || hasReportedCurrentIssue) return@Runnable
        if (engine.hasRenderedFirstFrame) return@Runnable

        val fileIssue = inspectStartupFiles(context, engine.settingsManager)
        val issue = fileIssue ?: buildFreezeFallbackIssue(engine.startupFailure)
        emitIssueOnMainThread(issue)
    }

    fun start() {
        if (isDisposed || isStarted) return
        isStarted = true

        // 1. Immediate pre-frame integrity check on startup files (catches malformed files instantly)
        val immediateIssue = inspectStartupFiles(context, engine.settingsManager)
        if (immediateIssue != null) {
            emitIssueOnMainThread(immediateIssue)
            return
        }

        // 2. Check if the GL thread already reported a startup exception
        engine.startupFailure?.let { failure ->
            emitIssueOnMainThread(buildFreezeFallbackIssue(failure))
            return
        }

        // 3. Arm the real loading-screen frame freeze timer until the first frame draws cleanly
        if (!engine.hasRenderedFirstFrame) {
            scheduleFreezeTimer()
        }
    }

    fun onActivityResumed() {
        if (isDisposed) return
        isResumed = true
        if (isStarted && !engine.hasRenderedFirstFrame && !hasReportedCurrentIssue) {
            val fileIssue = inspectStartupFiles(context, engine.settingsManager)
            if (fileIssue != null) {
                emitIssueOnMainThread(fileIssue)
            } else {
                scheduleFreezeTimer()
            }
        }
    }

    fun onActivityPaused() {
        isResumed = false
        mainHandler.removeCallbacks(freezeTimeoutRunnable)
    }

    fun notifyFirstFrameRendered() {
        mainHandler.removeCallbacks(freezeTimeoutRunnable)
    }

    fun notifyStartupFailure(error: Throwable) {
        if (isDisposed || hasReportedCurrentIssue) return
        val fileIssue = inspectStartupFiles(context, engine.settingsManager)
        emitIssueOnMainThread(fileIssue ?: buildFreezeFallbackIssue(error))
    }

    /**
     * Repairs or resets the problematic file for [issue], re-applies state to [engine],
     * and returns the next detected startup issue (if another file is also malformed) or `null`.
     */
    fun replaceAndRecover(issue: WatchdogIssue): WatchdogIssue? {
        val success = applyReplacementRepair(context, engine, issue)
        Log.i(TAG, "Watchdog repair for ${issue.kind} (${issue.displayFilePath}) success=$success")

        hasReportedCurrentIssue = false
        val nextIssue = inspectStartupFiles(context, engine.settingsManager)
        if (nextIssue != null) {
            hasReportedCurrentIssue = true
            return nextIssue
        }

        if (!engine.hasRenderedFirstFrame && isResumed && !isDisposed) {
            scheduleFreezeTimer()
        }
        return null
    }

    fun dispose() {
        isDisposed = true
        mainHandler.removeCallbacksAndMessages(null)
    }

    private fun scheduleFreezeTimer() {
        mainHandler.removeCallbacks(freezeTimeoutRunnable)
        if (!isDisposed && isResumed && !engine.hasRenderedFirstFrame && !hasReportedCurrentIssue) {
            mainHandler.postDelayed(freezeTimeoutRunnable, freezeTimeoutMs)
        }
    }

    private fun emitIssueOnMainThread(issue: WatchdogIssue) {
        if (isDisposed || hasReportedCurrentIssue) return
        hasReportedCurrentIssue = true
        mainHandler.removeCallbacks(freezeTimeoutRunnable)
        if (Looper.myLooper() == Looper.getMainLooper()) {
            onIssueDetected(issue)
        } else {
            mainHandler.post {
                if (!isDisposed) {
                    onIssueDetected(issue)
                }
            }
        }
    }

    private fun buildFreezeFallbackIssue(startupFailure: Throwable?): WatchdogIssue {
        val errorNote = startupFailure?.let {
            "Startup threw ${it::class.java.simpleName}: ${it.message ?: "unknown error"}."
        } ?: "The loading screen did not produce a rendered frame within ${freezeTimeoutMs / 1000L}s."

        return WatchdogIssue(
            kind = WatchdogIssueKind.STARTUP_FREEZE,
            title = "TESSELLATE FROZE",
            displayFilePath = "../../files/settings.json",
            statusLine = if (startupFailure != null) "Startup FAILED" else "Loading STALLED",
            detailText = "$errorNote You can replace config/cache files with repaired defaults or close the app.",
            replaceDescription = "Replace with repaired version or default settings",
            targetFile = engine.settingsManager.settingsFile,
            repairedSettings = GameSettings()
        )
    }

    companion object {
        private const val TAG = "Tessellate.Watchdog"
        const val DEFAULT_FREEZE_TIMEOUT_MS = 6000L

        /**
         * Inspects critical startup files on disk and returns the first malformed file issue,
         * or `null` if all present files are well-formed.
         */
        fun inspectStartupFiles(context: Context, settingsManager: SettingsManager): WatchdogIssue? {
            when (val settingsCheck = settingsManager.inspectSettingsFile()) {
                is SettingsManager.SettingsValidationResult.Malformed -> {
                    val detail = if (settingsCheck.usedFullDefaults) {
                        "Could not recover valid fields (${settingsCheck.reason}). Default settings are ready to restore."
                    } else {
                        "Detected invalid data (${settingsCheck.reason}). Valid preferences were salvaged into a repaired version."
                    }
                    return WatchdogIssue(
                        kind = WatchdogIssueKind.MALFORMED_SETTINGS,
                        title = "TESSELLATE FROZE",
                        displayFilePath = formatRelativeFilesPath(context, settingsManager.settingsFile),
                        statusLine = "Was MALFORMED",
                        detailText = detail,
                        replaceDescription = "Replace with repaired version or default settings",
                        targetFile = settingsManager.settingsFile,
                        repairedSettings = settingsCheck.repairedSettings
                    )
                }
                else -> Unit
            }

            val cborFile = AndroidContentAssetSource(context).getCborCacheFile()
            if (cborFile != null && cborFile.exists() && cborFile.isFile) {
                val parsedCbor = CborRegistryCache.readCache(cborFile)
                if (parsedCbor == null) {
                    return WatchdogIssue(
                        kind = WatchdogIssueKind.MALFORMED_CBOR_CACHE,
                        title = "TESSELLATE FROZE",
                        displayFilePath = formatRelativeFilesPath(context, cborFile),
                        statusLine = "Was MALFORMED",
                        detailText = "Binary registry cache is corrupted or truncated. Replace to rebuild clean cache from assets.",
                        replaceDescription = "Replace corrupted cache with freshly rebuilt registry data",
                        targetFile = cborFile
                    )
                }
            }

            val layoutFile = File(context.filesDir, UiLayoutLoader.LAYOUT_FILE_NAME)
            if (layoutFile.exists() && layoutFile.isFile) {
                val validLayout = try {
                    val text = layoutFile.readText()
                    text.isNotBlank() && UiLayoutLoader.parseJson(text, "watchdog") != null
                } catch (_: Exception) {
                    false
                }
                if (!validLayout) {
                    return WatchdogIssue(
                        kind = WatchdogIssueKind.MALFORMED_UI_LAYOUT,
                        title = "TESSELLATE FROZE",
                        displayFilePath = formatRelativeFilesPath(context, layoutFile),
                        statusLine = "Was MALFORMED",
                        detailText = "UI layout override JSON is malformed. Replace to restore default layout config.",
                        replaceDescription = "Replace with default UI layout configuration",
                        targetFile = layoutFile
                    )
                }
            }

            val fontConfigFile = File(context.filesDir, BitmapFontRenderer.FONT_CONFIG_RELATIVE_PATH)
            if (fontConfigFile.exists() && fontConfigFile.isFile) {
                val validFont = try {
                    BitmapFontRenderer.isValidFontConfigJson(fontConfigFile.readText())
                } catch (_: Exception) {
                    false
                }
                if (!validFont) {
                    return WatchdogIssue(
                        kind = WatchdogIssueKind.MALFORMED_FONT_CONFIG,
                        title = "TESSELLATE FROZE",
                        displayFilePath = formatRelativeFilesPath(context, fontConfigFile),
                        statusLine = "Was MALFORMED",
                        detailText = "Font config override JSON is malformed. Replace to restore default font config.",
                        replaceDescription = "Replace with default bitmap font configuration",
                        targetFile = fontConfigFile
                    )
                }
            }

            return null
        }

        fun applyReplacementRepair(
            context: Context,
            engine: TessellateEngine,
            issue: WatchdogIssue
        ): Boolean {
            return when (issue.kind) {
                WatchdogIssueKind.MALFORMED_SETTINGS -> {
                    val repaired = issue.repairedSettings ?: GameSettings()
                    val ok = engine.settingsManager.repairAndSaveBlocking(repaired)
                    engine.applySettings(repaired)
                    engine.uiRenderer.settingsScreen.rebuildLayout()
                    ok
                }
                WatchdogIssueKind.MALFORMED_CBOR_CACHE -> {
                    val file = issue.targetFile ?: AndroidContentAssetSource(context).getCborCacheFile()
                    if (file != null) {
                        deleteWithArtifacts(file)
                    }
                    try {
                        AndroidRegistryBootstrap.initialize(context, forceReinitialize = true)
                        true
                    } catch (t: Throwable) {
                        Log.e(TAG, "Failed rebuilding registry cache during watchdog repair", t)
                        false
                    }
                }
                WatchdogIssueKind.MALFORMED_UI_LAYOUT -> {
                    val file = issue.targetFile ?: File(context.filesDir, UiLayoutLoader.LAYOUT_FILE_NAME)
                    replaceOverrideWithAssetOrDelete(context, file, UiLayoutLoader.LAYOUT_FILE_NAME)
                }
                WatchdogIssueKind.MALFORMED_FONT_CONFIG -> {
                    val file = issue.targetFile ?: File(context.filesDir, BitmapFontRenderer.FONT_CONFIG_RELATIVE_PATH)
                    replaceOverrideWithAssetOrDelete(context, file, BitmapFontRenderer.FONT_CONFIG_RELATIVE_PATH)
                }
                WatchdogIssueKind.STARTUP_FREEZE -> {
                    val cborFile = AndroidContentAssetSource(context).getCborCacheFile()
                    if (cborFile != null && cborFile.exists()) {
                        deleteWithArtifacts(cborFile)
                    }
                    val cleanSettings = when (val check = engine.settingsManager.inspectSettingsFile()) {
                        is SettingsManager.SettingsValidationResult.Valid -> check.settings
                        is SettingsManager.SettingsValidationResult.Malformed -> check.repairedSettings
                        SettingsManager.SettingsValidationResult.Missing -> GameSettings()
                    }
                    val ok = engine.settingsManager.repairAndSaveBlocking(cleanSettings)
                    engine.applySettings(cleanSettings)
                    engine.uiRenderer.settingsScreen.rebuildLayout()
                    ok
                }
            }
        }

        fun formatRelativeFilesPath(context: Context, file: File): String {
            val baseFiles = WorldSaveManager.getBaseFilesDir(context)
            val internalFiles = context.filesDir
            return when {
                file.parentFile?.absolutePath == baseFiles.absolutePath -> "../../files/${file.name}"
                file.absolutePath.startsWith(baseFiles.absolutePath + File.separator) -> {
                    "../../files/${file.relativeTo(baseFiles).invariantSeparatorsPath}"
                }
                file.absolutePath.startsWith(internalFiles.absolutePath + File.separator) -> {
                    "../../files/${file.relativeTo(internalFiles).invariantSeparatorsPath}"
                }
                else -> "../../files/${file.name}"
            }
        }

        private fun deleteWithArtifacts(target: File) {
            if (target.exists()) target.delete()
            target.parentFile?.let { parent ->
                File(parent, "${target.name}.tmp").takeIf { it.exists() }?.delete()
                File(parent, "${target.name}.bak").takeIf { it.exists() }?.delete()
            }
        }

        private fun replaceOverrideWithAssetOrDelete(
            context: Context,
            overrideFile: File,
            assetPath: String
        ): Boolean {
            return try {
                val assetBytes = context.assets.open(assetPath).use { it.readBytes() }
                overrideFile.parentFile?.mkdirs()
                val tmp = File(overrideFile.parentFile, "${overrideFile.name}.tmp")
                tmp.writeBytes(assetBytes)
                if (!tmp.renameTo(overrideFile)) {
                    overrideFile.writeBytes(assetBytes)
                    tmp.delete()
                }
                true
            } catch (_: Exception) {
                deleteWithArtifacts(overrideFile)
                true
            }
        }
    }
}
