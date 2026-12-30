package com.nitrous.tessellate.watchdog

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
import com.nitrous.tessellate.karmi.dom.KarmiJsonObject as JSONObject
import java.io.File

enum class WatchdogIssueKind {
    MALFORMED_SETTINGS,
    MALFORMED_CBOR_CACHE,
    MALFORMED_UI_LAYOUT,
    MALFORMED_FONT_CONFIG,
    STARTUP_FREEZE,
    REGISTRY_FAILURE,
    RENDERER_FAILURE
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
    val repairedSettings: GameSettings? = null,
    val failedStage: StartupStage = StartupStage.WATCHDOG_ACTIVE,
    val failureCategory: StartupFailureCategory = StartupFailureCategory.SETTINGS_INTEGRITY,
    val likelyRecoverable: Boolean = true,
    val modifiesUserDataNote: String = "Only repairs config/cache files. User worlds are never deleted.",
    val restartRequired: Boolean = false,
    val hasValidBackup: Boolean = false,
    val attemptCount: Int = 1,
    val supportedActions: List<RecoveryAction> = listOf(
        RecoveryAction.REPLACE_WITH_REPAIRED,
        RecoveryAction.OPEN_DIAGNOSTICS,
        RecoveryAction.CLOSE_APP
    )
) {
    fun formatTerminalMessage(): String = "File: $displayFilePath\n$statusLine"

    fun formatPolicySummary(): String {
        val rec = if (likelyRecoverable) "Likely recoverable" else "May require Safe Mode or close"
        val restart = if (restartRequired) "Restart recommended" else "In-session recovery"
        return "Stage: ${failedStage.displayName} | $rec\nData: $modifiesUserDataNote | $restart"
    }
}

sealed class RecoveryActionResult {
    data object Recovered : RecoveryActionResult()
    data class ShowIssue(val nextIssue: WatchdogIssue) : RecoveryActionResult()
}

/**
 * Loading-screen watchdog that performs immediate startup file integrity checks
 * (`files/settings.json`, registry CBOR cache, UI layout, font config), monitors
 * stage timings and the OpenGL render heartbeat until the first frame completes,
 * and coordinates bounded, category-specific recovery including Safe Mode.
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

    private val timingLock = Any()
    private val _stageTimings = mutableListOf<StartupStageTiming>()
    val stageTimings: List<StartupStageTiming>
        get() = synchronized(timingLock) { _stageTimings.toList() }

    private val _recoveryHistory = mutableListOf<RecoveryAttemptRecord>()
    val recoveryHistory: List<RecoveryAttemptRecord>
        get() = synchronized(timingLock) { _recoveryHistory.toList() }

    private val attemptCounts = HashMap<Pair<StartupStage, StartupFailureCategory>, Int>()

    @Volatile
    var currentStage: StartupStage = StartupStage.WATCHDOG_ACTIVE
        private set

    init {
        loadAttemptMarkerSafely()
    }

    fun recordStage(stage: StartupStage, error: Throwable? = null) {
        val now = SystemClock.uptimeMillis()
        synchronized(timingLock) {
            if (_stageTimings.isNotEmpty()) {
                val lastIdx = _stageTimings.lastIndex
                val prev = _stageTimings[lastIdx]
                if (prev.endElapsedMs == null) {
                    _stageTimings[lastIdx] = prev.copy(
                        endElapsedMs = now,
                        errorSummary = error?.let { "${it::class.java.simpleName}: ${it.message ?: "error"}" }
                    )
                }
            }
            _stageTimings.add(
                StartupStageTiming(
                    stage = stage,
                    startElapsedMs = now,
                    errorSummary = error?.let { "${it::class.java.simpleName}: ${it.message ?: "error"}" }
                )
            )
            currentStage = stage
            if (stage == StartupStage.FIRST_FRAME_PRODUCED || stage == StartupStage.READY) {
                attemptCounts.clear()
                clearAttemptMarkerSafely()
            }
        }
    }

    /**
     * Executes engine startup inside a recoverable boundary after startup file inspection passes.
     */
    fun runProtectedEngineStartup(safeModeConfig: SafeModeConfig = engine.activeSafeModeConfig): Boolean {
        if (isDisposed) return false
        val result = engine.initializeStartup(safeModeConfig)
        return if (result.isSuccess) {
            if (!engine.hasRenderedFirstFrame && isResumed && !isDisposed && !hasReportedCurrentIssue) {
                scheduleFreezeTimer()
            }
            true
        } else {
            val err = result.exceptionOrNull()!!
            notifyStartupFailure(err)
            false
        }
    }

    private val freezeTimeoutRunnable = Runnable {
        if (isDisposed || !isResumed || hasReportedCurrentIssue) return@Runnable
        if (engine.hasRenderedFirstFrame) return@Runnable

        val fileIssue = inspectStartupFiles(context, engine.settingsManager)
        val issue = fileIssue ?: buildRuntimeFailureIssue(
            startupFailure = engine.startupFailure,
            isTimeout = engine.startupFailure == null
        )
        emitIssueOnMainThread(issue)
    }

    fun start() {
        if (isDisposed || isStarted) return
        isStarted = true

        // 1. Immediate pre-frame integrity check on startup files (catches malformed files instantly)
        val immediateIssue = inspectStartupFiles(context, engine.settingsManager)
        if (immediateIssue != null) {
            emitIssueOnMainThread(enrichWithAttemptBudget(immediateIssue))
            return
        }

        // 2. Check if the engine already reported a startup exception
        engine.startupFailure?.let { failure ->
            emitIssueOnMainThread(buildRuntimeFailureIssue(failure, isTimeout = false))
            return
        }

        // 3. Arm the main-thread frame freeze timer until the first frame draws cleanly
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
                emitIssueOnMainThread(enrichWithAttemptBudget(fileIssue))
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
        synchronized(timingLock) {
            attemptCounts.clear()
            clearAttemptMarkerSafely()
        }
        if (currentStage != StartupStage.READY) {
            recordStage(StartupStage.FIRST_FRAME_PRODUCED)
            recordStage(StartupStage.READY)
        }
    }

    fun notifyStartupFailure(error: Throwable) {
        if (isDisposed || hasReportedCurrentIssue) return
        val fileIssue = inspectStartupFiles(context, engine.settingsManager)
        val issue = fileIssue?.let { enrichWithAttemptBudget(it) }
            ?: buildRuntimeFailureIssue(error, isTimeout = false)
        emitIssueOnMainThread(issue)
    }

    /**
     * Repairs or resets the problematic file for [issue], re-applies state to [engine],
     * and returns the next detected startup issue (if another file is also malformed) or `null`.
     */
    fun replaceAndRecover(issue: WatchdogIssue): WatchdogIssue? {
        recordStage(StartupStage.RECOVERING)
        val success = applyReplacementRepair(context, engine, issue)
        recordRecoveryAttempt(issue, RecoveryAction.REPLACE_WITH_REPAIRED, success)
        Log.i(TAG, "Watchdog repair for ${issue.kind} (${issue.displayFilePath}) success=$success")

        hasReportedCurrentIssue = false
        val nextIssue = inspectStartupFiles(context, engine.settingsManager)
        if (nextIssue != null) {
            val enriched = enrichWithAttemptBudget(nextIssue)
            hasReportedCurrentIssue = true
            return enriched
        }

        if (!engine.hasRenderedFirstFrame && isResumed && !isDisposed) {
            scheduleFreezeTimer()
        }
        return null
    }

    /**
     * Executes a targeted [RecoveryAction] from the recovery UI with strict loop-prevention
     * and non-destructive safeguards.
     */
    fun executeAction(issue: WatchdogIssue, action: RecoveryAction): RecoveryActionResult {
        return when (action) {
            RecoveryAction.REPLACE_WITH_REPAIRED,
            RecoveryAction.REBUILD_CACHE -> {
                val next = replaceAndRecover(issue)
                if (next != null) {
                    RecoveryActionResult.ShowIssue(next)
                } else {
                    RecoveryActionResult.Recovered
                }
            }

            RecoveryAction.RESTORE_SETTINGS_BACKUP -> {
                recordStage(StartupStage.RECOVERING)
                val restored = engine.settingsManager.restoreBackupBlocking()
                if (restored) {
                    val reloaded = engine.settingsManager.loadSettingsBlocking()
                    engine.applySettings(reloaded)
                    engine.uiRenderer.settingsScreen.rebuildLayout()
                }
                recordRecoveryAttempt(issue, action, restored)
                hasReportedCurrentIssue = false
                val next = inspectStartupFiles(context, engine.settingsManager)
                if (next != null) {
                    val enriched = enrichWithAttemptBudget(next)
                    hasReportedCurrentIssue = true
                    RecoveryActionResult.ShowIssue(enriched)
                } else {
                    if (!engine.hasRenderedFirstFrame && isResumed && !isDisposed) {
                        scheduleFreezeTimer()
                    }
                    RecoveryActionResult.Recovered
                }
            }

            RecoveryAction.RETRY -> {
                val nextAttemptCount = incrementAttemptCount(issue.failedStage, issue.failureCategory)
                if (nextAttemptCount > MAX_RETRY_ATTEMPTS) {
                    val loopBlocked = buildRuntimeFailureIssue(
                        startupFailure = engine.startupFailure ?: IllegalStateException(
                            "Repeated deterministic failure at ${issue.failedStage.displayName}"
                        ),
                        isTimeout = issue.failureCategory == StartupFailureCategory.FIRST_FRAME_TIMEOUT,
                        explicitStage = issue.failedStage,
                        explicitCategory = issue.failureCategory,
                        explicitAttempts = nextAttemptCount
                    )
                    recordRecoveryAttempt(issue, action, false, "Retry limit reached ($nextAttemptCount)")
                    hasReportedCurrentIssue = true
                    return RecoveryActionResult.ShowIssue(loopBlocked)
                }
                recordStage(StartupStage.RECOVERING)
                hasReportedCurrentIssue = false
                val fileIssue = inspectStartupFiles(context, engine.settingsManager)
                if (fileIssue != null) {
                    val enriched = enrichWithAttemptBudget(fileIssue)
                    recordRecoveryAttempt(issue, action, false, "File integrity check failed")
                    hasReportedCurrentIssue = true
                    return RecoveryActionResult.ShowIssue(enriched)
                }
                val ok = engine.initializeStartup(engine.activeSafeModeConfig).isSuccess
                recordRecoveryAttempt(issue, action, ok)
                if (ok) {
                    if (!engine.hasRenderedFirstFrame && isResumed && !isDisposed) {
                        scheduleFreezeTimer()
                    }
                    RecoveryActionResult.Recovered
                } else {
                    val failureIssue = buildRuntimeFailureIssue(
                        startupFailure = engine.startupFailure,
                        isTimeout = false,
                        explicitStage = engine.startupFailureStage ?: issue.failedStage,
                        explicitCategory = engine.startupFailureCategory ?: issue.failureCategory,
                        explicitAttempts = nextAttemptCount
                    )
                    hasReportedCurrentIssue = true
                    RecoveryActionResult.ShowIssue(failureIssue)
                }
            }

            RecoveryAction.ENTER_SAFE_MODE -> {
                recordStage(StartupStage.RECOVERING)
                hasReportedCurrentIssue = false
                val safeConfig = SafeModeConfig(
                    enabled = true,
                    reason = "${issue.failureCategory.displayName} at ${issue.failedStage.displayName}"
                )
                val ok = engine.initializeStartup(safeConfig).isSuccess
                recordRecoveryAttempt(issue, action, ok, "Safe Mode=${safeConfig.enabled}")
                if (ok) {
                    if (!engine.hasRenderedFirstFrame && isResumed && !isDisposed) {
                        scheduleFreezeTimer()
                    }
                    RecoveryActionResult.Recovered
                } else {
                    val stillFailed = buildRuntimeFailureIssue(
                        startupFailure = engine.startupFailure,
                        isTimeout = false,
                        explicitStage = engine.startupFailureStage ?: issue.failedStage,
                        explicitCategory = engine.startupFailureCategory ?: issue.failureCategory,
                        explicitAttempts = issue.attemptCount + 1
                    )
                    hasReportedCurrentIssue = true
                    RecoveryActionResult.ShowIssue(stillFailed)
                }
            }

            RecoveryAction.OPEN_DIAGNOSTICS,
            RecoveryAction.CLOSE_APP -> RecoveryActionResult.ShowIssue(issue)
        }
    }

    /**
     * Exits Safe Mode back into normal runtime configuration without altering `settings.json`.
     */
    fun restartNormally(): Boolean {
        val result = engine.restartNormallyFromSafeMode()
        if (result.isFailure) {
            notifyStartupFailure(result.exceptionOrNull()!!)
            return false
        }
        return true
    }

    /**
     * Generates a plain-text and structured diagnostics report usable even before OpenGL initializes.
     */
    fun generateDiagnosticsReport(): StartupDiagnosticsReport {
        val outcome = engine.settingsManager.lastLoadOutcome
        val saveStatus = engine.worldScene.saveManager?.saveOperationStatus
        val saveSummary = if (saveStatus != null) {
            "${saveStatus.state.name}${saveStatus.errorMessage?.let { " ($it)" } ?: ""}"
        } else {
            "No active world save manager"
        }
        val memorySummary =
            "Java ${engine.memoryProfiler.latestHeapUsedMb()}/${engine.memoryProfiler.latestHeapMaxMb()} MB | Native ${engine.memoryProfiler.latestNativeHeapMb()} MB"
        val logs = try {
            engine.logcatReader.snapshotLines().takeLast(20)
        } catch (_: Throwable) {
            emptyList()
        }
        return StartupDiagnosticsReport(
            generatedAtMs = System.currentTimeMillis(),
            currentStage = currentStage,
            failedStage = engine.startupFailureStage,
            failureCategory = engine.startupFailureCategory,
            safeModeConfig = engine.activeSafeModeConfig,
            settingsLoadSource = "${outcome.source.name}${outcome.reason?.let { " ($it)" } ?: ""}",
            saveStatusSummary = saveSummary,
            stageTimings = stageTimings,
            recoveryAttempts = recoveryHistory,
            memorySummary = memorySummary,
            recentLogLines = logs
        )
    }

    fun getAttemptCount(stage: StartupStage, category: StartupFailureCategory): Int {
        return synchronized(timingLock) {
            attemptCounts[stage to category] ?: 0
        }
    }

    private fun incrementAttemptCount(stage: StartupStage, category: StartupFailureCategory): Int {
        val updated = synchronized(timingLock) {
            val key = stage to category
            val next = (attemptCounts[key] ?: 0) + 1
            attemptCounts[key] = next
            saveAttemptMarkerSafely(stage, category, next)
            next
        }
        return updated
    }

    private fun recordRecoveryAttempt(
        issue: WatchdogIssue,
        action: RecoveryAction,
        succeeded: Boolean,
        note: String = ""
    ) {
        synchronized(timingLock) {
            _recoveryHistory.add(
                RecoveryAttemptRecord(
                    timestampMs = System.currentTimeMillis(),
                    stage = issue.failedStage,
                    category = issue.failureCategory,
                    action = action,
                    succeeded = succeeded,
                    note = note
                )
            )
        }
    }

    private fun enrichWithAttemptBudget(issue: WatchdogIssue): WatchdogIssue {
        val attempts = incrementAttemptCount(issue.failedStage, issue.failureCategory)
        val actions = supportedActionsFor(
            category = issue.failureCategory,
            attemptCount = attempts,
            hasValidBackup = issue.hasValidBackup,
            isSafeModeActive = engine.activeSafeModeConfig.enabled
        )
        return issue.copy(attemptCount = attempts, supportedActions = actions)
    }

    private fun buildRuntimeFailureIssue(
        startupFailure: Throwable?,
        isTimeout: Boolean,
        explicitStage: StartupStage? = null,
        explicitCategory: StartupFailureCategory? = null,
        explicitAttempts: Int? = null
    ): WatchdogIssue {
        val stage = explicitStage ?: engine.startupFailureStage ?: currentStage
        val category = explicitCategory ?: when {
            isTimeout -> StartupFailureCategory.FIRST_FRAME_TIMEOUT
            engine.startupFailureCategory != null -> engine.startupFailureCategory!!
            else -> inferCategoryFromStage(stage)
        }
        val attempts = explicitAttempts ?: incrementAttemptCount(stage, category)
        val loopBlocked = attempts >= MAX_RETRY_ATTEMPTS

        val kind = when (category) {
            StartupFailureCategory.REGISTRY_OR_CONTENT -> WatchdogIssueKind.REGISTRY_FAILURE
            StartupFailureCategory.GL_RENDERER_INIT -> WatchdogIssueKind.RENDERER_FAILURE
            StartupFailureCategory.CACHE_INTEGRITY -> WatchdogIssueKind.MALFORMED_CBOR_CACHE
            StartupFailureCategory.SETTINGS_INTEGRITY -> WatchdogIssueKind.MALFORMED_SETTINGS
            else -> WatchdogIssueKind.STARTUP_FREEZE
        }

        val errorNote = startupFailure?.let {
            "Failure at ${stage.displayName}: ${it::class.java.simpleName}: ${it.message ?: "unknown error"}."
        } ?: "Rendering did not produce a first frame within ${freezeTimeoutMs / 1000L}s (stage: ${stage.displayName})."

        val loopNote = if (loopBlocked && !engine.activeSafeModeConfig.enabled) {
            " Repeated deterministic failures detected (attempt $attempts); Safe Mode is recommended."
        } else {
            ""
        }

        val actions = supportedActionsFor(
            category = category,
            attemptCount = attempts,
            hasValidBackup = false,
            isSafeModeActive = engine.activeSafeModeConfig.enabled
        )

        val primaryLabel = when {
            RecoveryAction.RETRY in actions -> "Retry"
            RecoveryAction.REBUILD_CACHE in actions -> "Rebuild Cache"
            else -> "Replace"
        }

        return WatchdogIssue(
            kind = kind,
            title = "TESSELLATE FROZE",
            displayFilePath = when (category) {
                StartupFailureCategory.REGISTRY_OR_CONTENT -> "registry / content initialization"
                StartupFailureCategory.GL_RENDERER_INIT -> "renderer / OpenGL setup"
                else -> "../../files/settings.json"
            },
            statusLine = if (startupFailure != null) "Startup FAILED" else "Loading STALLED",
            detailText = "$errorNote$loopNote",
            replaceButtonLabel = primaryLabel,
            replaceDescription = if (primaryLabel == "Retry") {
                "Retry initialization step"
            } else {
                "Replace with repaired version or default settings"
            },
            targetFile = engine.settingsManager.settingsFile,
            repairedSettings = GameSettings(),
            failedStage = stage,
            failureCategory = category,
            likelyRecoverable = category.likelyRecoverable || !engine.activeSafeModeConfig.enabled,
            modifiesUserDataNote = "User worlds are never deleted.",
            restartRequired = category == StartupFailureCategory.GL_RENDERER_INIT,
            attemptCount = attempts,
            supportedActions = actions
        )
    }

    private fun attemptMarkerFile(): File = File(context.filesDir, ATTEMPT_MARKER_FILENAME)

    private fun loadAttemptMarkerSafely() {
        val file = attemptMarkerFile()
        if (!file.exists() || !file.isFile) return
        try {
            val raw = file.readText()
            if (raw.isBlank()) {
                file.delete()
                return
            }
            val obj = JSONObject(raw)
            val stageName = obj.optString("stage", "")
            val catName = obj.optString("category", "")
            val count = obj.optInt("attempts", 0).coerceIn(0, 10)
            val stage = StartupStage.entries.firstOrNull { it.name == stageName }
            val cat = StartupFailureCategory.entries.firstOrNull { it.name == catName }
            if (stage != null && cat != null && count > 0) {
                synchronized(timingLock) {
                    attemptCounts[stage to cat] = count
                }
            }
        } catch (t: Throwable) {
            // Self-heal corrupted marker so a damaged marker file can NEVER block launch
            Log.w(TAG, "Ignoring malformed watchdog attempt marker; resetting safely", t)
            try {
                file.delete()
            } catch (_: Throwable) {
            }
        }
    }

    private fun saveAttemptMarkerSafely(stage: StartupStage, category: StartupFailureCategory, count: Int) {
        try {
            val file = attemptMarkerFile()
            file.parentFile?.mkdirs()
            val payload = JSONObject()
                .put("stage", stage.name)
                .put("category", category.name)
                .put("attempts", count)
                .toString()
            file.writeText(payload)
        } catch (_: Throwable) {
        }
    }

    private fun clearAttemptMarkerSafely() {
        try {
            val file = attemptMarkerFile()
            if (file.exists()) {
                file.delete()
            }
        } catch (_: Throwable) {
        }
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

    companion object {
        private const val TAG = "Tessellate.Watchdog"
        const val DEFAULT_FREEZE_TIMEOUT_MS = 6000L
        const val MAX_RETRY_ATTEMPTS = 2
        const val ATTEMPT_MARKER_FILENAME = "watchdog_attempt_marker.json"

        fun inferCategoryFromStage(stage: StartupStage): StartupFailureCategory = when (stage) {
            StartupStage.SETTINGS_VALIDATION, StartupStage.SETTINGS_LOADING -> StartupFailureCategory.SETTINGS_INTEGRITY
            StartupStage.CACHE_VALIDATION -> StartupFailureCategory.CACHE_INTEGRITY
            StartupStage.UI_FONT_VALIDATION -> StartupFailureCategory.UI_OR_FONT_CONFIG
            StartupStage.REGISTRY_INITIALIZING, StartupStage.MODS_INITIALIZING -> StartupFailureCategory.REGISTRY_OR_CONTENT
            StartupStage.RENDERER_INITIALIZING -> StartupFailureCategory.GL_RENDERER_INIT
            StartupStage.FIRST_FRAME_PRODUCED -> StartupFailureCategory.FIRST_FRAME_TIMEOUT
            else -> StartupFailureCategory.UNKNOWN
        }

        fun supportedActionsFor(
            category: StartupFailureCategory,
            attemptCount: Int,
            hasValidBackup: Boolean,
            isSafeModeActive: Boolean
        ): List<RecoveryAction> {
            val actions = mutableListOf<RecoveryAction>()
            val allowRetry = attemptCount < MAX_RETRY_ATTEMPTS
            when (category) {
                StartupFailureCategory.SETTINGS_INTEGRITY -> {
                    if (hasValidBackup) {
                        actions.add(RecoveryAction.RESTORE_SETTINGS_BACKUP)
                    }
                    actions.add(RecoveryAction.REPLACE_WITH_REPAIRED)
                    if (attemptCount >= MAX_RETRY_ATTEMPTS && !isSafeModeActive) {
                        actions.add(RecoveryAction.ENTER_SAFE_MODE)
                    }
                }
                StartupFailureCategory.CACHE_INTEGRITY -> {
                    actions.add(RecoveryAction.REBUILD_CACHE)
                    if (attemptCount >= MAX_RETRY_ATTEMPTS && !isSafeModeActive) {
                        actions.add(RecoveryAction.ENTER_SAFE_MODE)
                    }
                }
                StartupFailureCategory.UI_OR_FONT_CONFIG -> {
                    actions.add(RecoveryAction.REPLACE_WITH_REPAIRED)
                    if (!isSafeModeActive) {
                        actions.add(RecoveryAction.ENTER_SAFE_MODE)
                    }
                }
                StartupFailureCategory.REGISTRY_OR_CONTENT -> {
                    if (allowRetry) {
                        actions.add(RecoveryAction.RETRY)
                    }
                    actions.add(RecoveryAction.REBUILD_CACHE)
                    if (!isSafeModeActive) {
                        actions.add(RecoveryAction.ENTER_SAFE_MODE)
                    }
                }
                StartupFailureCategory.GL_RENDERER_INIT,
                StartupFailureCategory.FIRST_FRAME_TIMEOUT -> {
                    if (allowRetry) {
                        actions.add(RecoveryAction.RETRY)
                    }
                    if (!isSafeModeActive) {
                        actions.add(RecoveryAction.ENTER_SAFE_MODE)
                    }
                }
                StartupFailureCategory.WORLD_LOAD,
                StartupFailureCategory.SAVE_FAILURE -> {
                    actions.add(RecoveryAction.RETRY)
                }
                StartupFailureCategory.UNKNOWN -> {
                    if (allowRetry) {
                        actions.add(RecoveryAction.RETRY)
                    }
                    if (!isSafeModeActive) {
                        actions.add(RecoveryAction.ENTER_SAFE_MODE)
                    }
                }
            }
            actions.add(RecoveryAction.OPEN_DIAGNOSTICS)
            actions.add(RecoveryAction.CLOSE_APP)
            return actions.distinct()
        }

        /**
         * Inspects critical startup files on disk and returns the first malformed file issue,
         * or `null` if all present files are well-formed.
         */
        fun inspectStartupFiles(context: Context, settingsManager: SettingsManager): WatchdogIssue? {
            when (val settingsCheck = settingsManager.inspectSettingsFile()) {
                is SettingsManager.SettingsValidationResult.Malformed -> {
                    val detail = when {
                        settingsCheck.hasValidBackup ->
                            "Primary settings failed (${settingsCheck.reason}), and a validated backup is available to restore."
                        settingsCheck.usedFullDefaults ->
                            "Could not recover valid fields (${settingsCheck.reason}). Default settings are ready to restore."
                        else ->
                            "Detected invalid data (${settingsCheck.reason}). Valid preferences were salvaged into a repaired version."
                    }
                    val actions = supportedActionsFor(
                        category = StartupFailureCategory.SETTINGS_INTEGRITY,
                        attemptCount = 1,
                        hasValidBackup = settingsCheck.hasValidBackup,
                        isSafeModeActive = false
                    )
                    return WatchdogIssue(
                        kind = WatchdogIssueKind.MALFORMED_SETTINGS,
                        title = "TESSELLATE FROZE",
                        displayFilePath = formatRelativeFilesPath(context, settingsManager.settingsFile),
                        statusLine = "Was MALFORMED",
                        detailText = detail,
                        replaceDescription = "Replace with repaired version or default settings",
                        targetFile = settingsManager.settingsFile,
                        repairedSettings = settingsCheck.repairedSettings,
                        failedStage = StartupStage.SETTINGS_VALIDATION,
                        failureCategory = StartupFailureCategory.SETTINGS_INTEGRITY,
                        likelyRecoverable = true,
                        modifiesUserDataNote = "Modifies only settings.json (preserves .corrupt backup). Worlds untouched.",
                        restartRequired = false,
                        hasValidBackup = settingsCheck.hasValidBackup,
                        supportedActions = actions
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
                        detailText = "Binary registry cache is corrupted or truncated. Rebuild cache cleanly from bundled assets.",
                        replaceButtonLabel = "Rebuild Cache",
                        replaceDescription = "Replace corrupted cache with freshly rebuilt registry data",
                        targetFile = cborFile,
                        failedStage = StartupStage.CACHE_VALIDATION,
                        failureCategory = StartupFailureCategory.CACHE_INTEGRITY,
                        likelyRecoverable = true,
                        modifiesUserDataNote = "Rebuilds only disposable cache (data.cbor). Worlds & settings untouched.",
                        restartRequired = false,
                        supportedActions = supportedActionsFor(
                            category = StartupFailureCategory.CACHE_INTEGRITY,
                            attemptCount = 1,
                            hasValidBackup = false,
                            isSafeModeActive = false
                        )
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
                        detailText = "UI layout override JSON is malformed. Replace to restore default layout config or continue in Safe Mode.",
                        replaceDescription = "Replace with default UI layout configuration",
                        targetFile = layoutFile,
                        failedStage = StartupStage.UI_FONT_VALIDATION,
                        failureCategory = StartupFailureCategory.UI_OR_FONT_CONFIG,
                        likelyRecoverable = true,
                        modifiesUserDataNote = "Restores only UI layout override. Worlds untouched.",
                        restartRequired = false,
                        supportedActions = supportedActionsFor(
                            category = StartupFailureCategory.UI_OR_FONT_CONFIG,
                            attemptCount = 1,
                            hasValidBackup = false,
                            isSafeModeActive = false
                        )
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
                        detailText = "Font config override JSON is malformed. Replace to restore default font config or continue in Safe Mode.",
                        replaceDescription = "Replace with default bitmap font configuration",
                        targetFile = fontConfigFile,
                        failedStage = StartupStage.UI_FONT_VALIDATION,
                        failureCategory = StartupFailureCategory.UI_OR_FONT_CONFIG,
                        likelyRecoverable = true,
                        modifiesUserDataNote = "Restores only bitmap font override. Worlds untouched.",
                        restartRequired = false,
                        supportedActions = supportedActionsFor(
                            category = StartupFailureCategory.UI_OR_FONT_CONFIG,
                            attemptCount = 1,
                            hasValidBackup = false,
                            isSafeModeActive = false
                        )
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
                WatchdogIssueKind.MALFORMED_CBOR_CACHE,
                WatchdogIssueKind.REGISTRY_FAILURE -> {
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
                WatchdogIssueKind.STARTUP_FREEZE,
                WatchdogIssueKind.RENDERER_FAILURE -> {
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
