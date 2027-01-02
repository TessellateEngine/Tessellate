package com.nitrous.tessellate.watchdog

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.karmi.dom.KarmiJsonObject as JSONObject
import com.nitrous.tessellate.registry.AndroidContentAssetSource
import com.nitrous.tessellate.registry.AndroidRegistryBootstrap
import com.nitrous.tessellate.registry.CborRegistryCache
import com.nitrous.tessellate.save.WorldSaveManager
import com.nitrous.tessellate.settings.GameSettings
import com.nitrous.tessellate.settings.SettingsManager
import com.nitrous.tessellate.telemetry.StartupLifecycleStage
import com.nitrous.tessellate.telemetry.StartupLifecycleTracker
import com.nitrous.tessellate.ui.BitmapFontRenderer
import com.nitrous.tessellate.ui.UiLayoutLoader
import java.io.File

enum class WatchdogIssueKind {
    MALFORMED_SETTINGS,
    MALFORMED_CBOR_CACHE,
    MALFORMED_UI_LAYOUT,
    MALFORMED_FONT_CONFIG,
    STARTUP_FREEZE,
    REGISTRY_FAILURE,
    CONTENT_SCAN_FAILURE,
    RENDERER_FAILURE,
    OUT_OF_MEMORY
}

data class WatchdogIssue(
    val kind: WatchdogIssueKind,
    val title: String = WatchdogState.NO_PROGRESS_DETECTED.title,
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
    val watchdogState: WatchdogState = WatchdogState.NO_PROGRESS_DETECTED,
    val supportedActions: List<RecoveryAction> = listOf(
        RecoveryAction.RETRY,
        RecoveryAction.REPLACE_WITH_REPAIRED,
        RecoveryAction.ENTER_SAFE_MODE,
        RecoveryAction.OPEN_DIAGNOSTICS,
        RecoveryAction.CLOSE_APP
    )
) {
    fun formatTerminalMessage(): String =
        if (displayFilePath.isBlank()) statusLine else "File: $displayFilePath\n$statusLine"

    fun formatPolicySummary(): String {
        val rec = if (likelyRecoverable) "Likely recoverable" else "May require SafeMode or close"
        val restart = if (restartRequired) "Restart recommended" else "In-session recovery"
        return "Stage: ${failedStage.displayName} | $rec\nData: $modifiesUserDataNote | $restart"
    }
}

sealed class RecoveryActionResult {
    data object Recovered : RecoveryActionResult()
    data class ShowIssue(val nextIssue: WatchdogIssue) : RecoveryActionResult()
    data object DismissedWaiting : RecoveryActionResult()
}

/**
 * Progress-aware startup watchdog with per-stage no-progress budgets.
 *
 * Measures time since the last reported progress heartbeat rather than raw elapsed time,
 * so a slow stage that keeps reporting progress never trips as a hang. Preserves the
 * off-UI-thread SafeMode restart path and single-flight guard.
 */
class StartupWatchdog(
    private val context: Context,
    private val engine: TessellateEngine,
    private val freezeTimeoutMs: Long = DEFAULT_FREEZE_TIMEOUT_MS,
    private val onIssueDetected: (WatchdogIssue) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val useCustomTimeoutOverride = freezeTimeoutMs != DEFAULT_FREEZE_TIMEOUT_MS
    private val pollIntervalMs = (freezeTimeoutMs / 5L).coerceIn(25L, DEFAULT_POLL_INTERVAL_MS)

    private var isStarted = false
    private var isResumed = true
    private var isDisposed = false
    private var isShuttingDown = false
    private var hasReportedCurrentIssue = false
    private var monitorStartMs = 0L
    private var lastObservedProgressSeq: Long = -1L
    private var lastProgressUptimeMs: Long = 0L
    private var lastSlowWarningStage: StartupLifecycleStage? = null
    private var lastBackgroundWarningSeq: Long = -1L
    private var hasWaitedOnCurrentStage = false
    private var currentActiveStageObserved: StartupLifecycleStage? = null

    private val timingLock = Any()
    private val _stageTimings = mutableListOf<StartupStageTiming>()
    val stageTimings: List<StartupStageTiming>
        get() = synchronized(timingLock) { _stageTimings.toList() }

    private val _recoveryHistory = mutableListOf<RecoveryAttemptRecord>()
    val recoveryHistory: List<RecoveryAttemptRecord>
        get() = synchronized(timingLock) { _recoveryHistory.toList() }

    private val attemptCounts = HashMap<Pair<StartupStage, StartupFailureCategory>, Int>()

    @Volatile
    internal var trackerOverrideForTest: StartupLifecycleTracker? = null

    private val tracker: StartupLifecycleTracker
        get() = trackerOverrideForTest ?: engine.startupLifecycleTracker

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
     * Marks the watchdog as shutting down so any late watchdog trip maps to
     * [WatchdogState.SHUTDOWN_TRIP].
     */
    fun notifyShuttingDown() {
        isShuttingDown = true
        tracker.markShuttingDown()
        mainHandler.removeCallbacks(heartbeatPollRunnable)
    }

    /**
     * Executes engine startup inside a recoverable boundary after startup file inspection passes.
     */
    fun runProtectedEngineStartup(safeModeConfig: SafeModeConfig = engine.activeSafeModeConfig): Boolean {
        if (isDisposed) return false
        val result = engine.initializeStartup(safeModeConfig)
        return if (result.isSuccess) {
            if (!engine.hasRenderedFirstFrame && isResumed && !isDisposed && !hasReportedCurrentIssue) {
                scheduleHeartbeatPoll()
            }
            true
        } else {
            val err = result.exceptionOrNull()!!
            notifyStartupFailure(err)
            false
        }
    }

    private val heartbeatPollRunnable = Runnable {
        if (isDisposed || !isResumed || hasReportedCurrentIssue) return@Runnable
        if (engine.hasRenderedFirstFrame) return@Runnable
        evaluateHeartbeatNow()
        if (!isDisposed && isResumed && !hasReportedCurrentIssue && !engine.hasRenderedFirstFrame) {
            scheduleHeartbeatPoll()
        }
    }

    /**
     * Evaluates the current progress heartbeat against the active stage's no-progress budget.
     * Exposed internally for deterministic testing.
     */
    internal fun evaluateHeartbeatNow() {
        if (isDisposed || !isResumed || hasReportedCurrentIssue || engine.hasRenderedFirstFrame) return

        val tracker = this.tracker
        if (isShuttingDown || tracker.isShuttingDown) {
            emitIssueOnMainThread(
                buildStateIssue(
                    state = WatchdogState.SHUTDOWN_TRIP,
                    stage = currentStage,
                    lifecycleStage = tracker.activeStage,
                    kind = WatchdogIssueKind.STARTUP_FREEZE,
                    statusLine = "Shutdown active",
                    startupFailure = null
                )
            )
            return
        }

        val activeStage = tracker.activeStage
        if (activeStage != currentActiveStageObserved) {
            currentActiveStageObserved = activeStage
            hasWaitedOnCurrentStage = false
            lastSlowWarningStage = null
        }

        val budgetMs = effectiveBudgetMs(activeStage)
        val nowMs = SystemClock.uptimeMillis()
        val hasTrackerHeartbeat = tracker.lastProgressNanos > 0L
        val currentSeq = tracker.progressSequence
        if (currentSeq != lastObservedProgressSeq) {
            lastObservedProgressSeq = currentSeq
            lastProgressUptimeMs = nowMs
        }
        val noProgressMs = when {
            trackerOverrideForTest != null && hasTrackerHeartbeat -> tracker.msSinceLastProgress()
            hasTrackerHeartbeat -> maxOf(
                tracker.msSinceLastProgress(),
                (nowMs - lastProgressUptimeMs).coerceAtLeast(0L)
            )
            else -> (nowMs - monitorStartMs).coerceAtLeast(0L)
        }
        val stageElapsedMs = if (tracker.activeStageStartNanos > 0L) {
            tracker.activeStageElapsedMs()
        } else {
            (nowMs - monitorStartMs).coerceAtLeast(0L)
        }

        // Case 1: Progress heartbeat is healthy (within no-progress budget).
        // Never trip NO_PROGRESS_DETECTED or STAGE_TIMED_OUT while progress is being reported!
        if (noProgressMs < budgetMs) {
            if (tracker.isBackgroundWorkActive && stageElapsedMs >= budgetMs) {
                if (lastBackgroundWarningSeq != tracker.progressSequence && !hasWaitedOnCurrentStage) {
                    lastBackgroundWarningSeq = tracker.progressSequence
                    emitIssueOnMainThread(
                        buildStateIssue(
                            state = WatchdogState.BACKGROUND_WORK_RUNNING,
                            stage = mapLifecycleToStartupStage(activeStage) ?: currentStage,
                            lifecycleStage = activeStage,
                            kind = WatchdogIssueKind.STARTUP_FREEZE,
                            statusLine = "Waiting on background work",
                            startupFailure = null
                        )
                    )
                }
                return
            }
            if (activeStage != null && stageElapsedMs >= budgetMs &&
                lastSlowWarningStage != activeStage && !hasWaitedOnCurrentStage
            ) {
                val slowState = activeStage.slowWatchdogState
                if (slowState != null) {
                    lastSlowWarningStage = activeStage
                    emitIssueOnMainThread(
                        buildStateIssue(
                            state = slowState,
                            stage = mapLifecycleToStartupStage(activeStage) ?: currentStage,
                            lifecycleStage = activeStage,
                            kind = kindForLifecycleStage(activeStage),
                            statusLine = "Still reporting progress",
                            startupFailure = null
                        )
                    )
                }
            }
            return
        }

        // Case 2: No progress heartbeat for >= stage budget.
        val fileIssue = inspectStartupFiles(context, engine.settingsManager)
        val issue = fileIssue ?: if (engine.startupFailure != null) {
            buildRuntimeFailureIssue(
                startupFailure = engine.startupFailure,
                isTimeout = false,
                lifecycleStage = activeStage
            )
        } else {
            val state = if (hasWaitedOnCurrentStage) {
                WatchdogState.STAGE_TIMED_OUT
            } else {
                WatchdogState.NO_PROGRESS_DETECTED
            }
            val stage = mapLifecycleToStartupStage(activeStage) ?: currentStage
            buildStateIssue(
                state = state,
                stage = stage,
                lifecycleStage = activeStage,
                kind = kindForLifecycleStage(activeStage),
                statusLine = if (state == WatchdogState.STAGE_TIMED_OUT) "Time budget exceeded" else "No progress heartbeat",
                startupFailure = null
            )
        }
        emitIssueOnMainThread(issue)
    }

    fun effectiveBudgetMs(stage: StartupLifecycleStage?): Long {
        if (useCustomTimeoutOverride) return freezeTimeoutMs
        return stage?.noProgressBudgetMs ?: freezeTimeoutMs
    }

    fun start() {
        if (isDisposed || isStarted) return
        isStarted = true
        monitorStartMs = SystemClock.uptimeMillis()
        lastProgressUptimeMs = monitorStartMs
        lastObservedProgressSeq = tracker.progressSequence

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

        // 3. Start heartbeat polling until the first frame renders cleanly
        if (!engine.hasRenderedFirstFrame) {
            scheduleHeartbeatPoll()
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
                monitorStartMs = SystemClock.uptimeMillis()
                lastProgressUptimeMs = monitorStartMs
                lastObservedProgressSeq = tracker.progressSequence
                scheduleHeartbeatPoll()
            }
        }
    }

    fun onActivityPaused() {
        isResumed = false
        mainHandler.removeCallbacks(heartbeatPollRunnable)
    }

    fun notifyFirstFrameRendered() {
        mainHandler.removeCallbacks(heartbeatPollRunnable)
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
        if (isShuttingDown || tracker.isShuttingDown) {
            emitIssueOnMainThread(
                buildStateIssue(
                    state = WatchdogState.SHUTDOWN_TRIP,
                    stage = currentStage,
                    lifecycleStage = tracker.activeStage,
                    kind = WatchdogIssueKind.STARTUP_FREEZE,
                    statusLine = "Shutdown active",
                    startupFailure = error
                )
            )
            return
        }
        val fileIssue = inspectStartupFiles(context, engine.settingsManager)
        val issue = if (isOutOfMemoryError(error)) {
            buildRuntimeFailureIssue(
                startupFailure = error,
                isTimeout = false,
                lifecycleStage = tracker.activeStage
            )
        } else {
            fileIssue?.let { enrichWithAttemptBudget(it) }
                ?: buildRuntimeFailureIssue(
                    startupFailure = error,
                    isTimeout = false,
                    lifecycleStage = tracker.activeStage
                )
        }
        emitIssueOnMainThread(issue)
    }

    /**
     * Repairs or resets the problematic file/dependency for [issue], re-applies state to [engine],
     * and returns the next detected startup issue (if another file is also malformed) or `null`.
     */
    fun replaceAndRecover(issue: WatchdogIssue): WatchdogIssue? {
        recordStage(StartupStage.RECOVERING)
        val success = applyReplacementRepair(context, engine, issue)
        recordRecoveryAttempt(issue, RecoveryAction.REPLACE_WITH_REPAIRED, success)
        Log.i(TAG, "Watchdog repair for ${issue.kind} (${issue.displayFilePath}) success=$success")

        hasReportedCurrentIssue = false
        hasWaitedOnCurrentStage = false
        val nextIssue = inspectStartupFiles(context, engine.settingsManager)
        if (nextIssue != null) {
            val enriched = enrichWithAttemptBudget(nextIssue)
            hasReportedCurrentIssue = true
            return enriched
        }

        if (!engine.hasRenderedFirstFrame && isResumed && !isDisposed) {
            monitorStartMs = SystemClock.uptimeMillis()
            scheduleHeartbeatPoll()
        }
        return null
    }

    /**
     * Executes a targeted [RecoveryAction] from the recovery UI with strict loop-prevention
     * and non-destructive safeguards.
     */
    fun executeAction(issue: WatchdogIssue, action: RecoveryAction): RecoveryActionResult {
        return when (action) {
            RecoveryAction.WAIT -> {
                hasReportedCurrentIssue = false
                hasWaitedOnCurrentStage = true
                lastSlowWarningStage = tracker.activeStage
                recordRecoveryAttempt(issue, action, true, "Waiting for stage to finish")
                if (!engine.hasRenderedFirstFrame && isResumed && !isDisposed) {
                    monitorStartMs = SystemClock.uptimeMillis()
                    scheduleHeartbeatPoll()
                }
                RecoveryActionResult.DismissedWaiting
            }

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
                        monitorStartMs = SystemClock.uptimeMillis()
                        scheduleHeartbeatPoll()
                    }
                    RecoveryActionResult.Recovered
                }
            }

            RecoveryAction.RETRY -> {
                val nextAttemptCount = incrementAttemptCount(issue.failedStage, issue.failureCategory)
                recordStage(StartupStage.RECOVERING)
                hasReportedCurrentIssue = false
                hasWaitedOnCurrentStage = false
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
                        monitorStartMs = SystemClock.uptimeMillis()
                        scheduleHeartbeatPoll()
                    }
                    RecoveryActionResult.Recovered
                } else {
                    val failureIssue = buildRuntimeFailureIssue(
                        startupFailure = engine.startupFailure,
                        isTimeout = issue.watchdogState == WatchdogState.STAGE_TIMED_OUT,
                        explicitStage = engine.startupFailureStage ?: issue.failedStage,
                        explicitCategory = engine.startupFailureCategory ?: issue.failureCategory,
                        explicitAttempts = nextAttemptCount,
                        lifecycleStage = engine.startupLifecycleTracker.activeStage
                    )
                    hasReportedCurrentIssue = true
                    RecoveryActionResult.ShowIssue(failureIssue)
                }
            }

            RecoveryAction.ENTER_SAFE_MODE -> {
                recordStage(StartupStage.RECOVERING)
                hasReportedCurrentIssue = false
                hasWaitedOnCurrentStage = false
                val safeConfig = SafeModeConfig(
                    enabled = true,
                    reason = "${issue.failureCategory.displayName} at ${issue.failedStage.displayName}"
                )
                val ok = engine.initializeStartup(safeConfig).isSuccess
                recordRecoveryAttempt(issue, action, ok, "SafeMode=${safeConfig.enabled}")
                if (ok) {
                    if (!engine.hasRenderedFirstFrame && isResumed && !isDisposed) {
                        monitorStartMs = SystemClock.uptimeMillis()
                        scheduleHeartbeatPoll()
                    }
                    RecoveryActionResult.Recovered
                } else {
                    val stillFailed = buildRuntimeFailureIssue(
                        startupFailure = engine.startupFailure,
                        isTimeout = false,
                        explicitStage = engine.startupFailureStage ?: issue.failedStage,
                        explicitCategory = engine.startupFailureCategory ?: issue.failureCategory,
                        explicitAttempts = issue.attemptCount + 1,
                        lifecycleStage = engine.startupLifecycleTracker.activeStage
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
     * Exits SafeMode back into normal runtime configuration without altering `settings.json`.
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
        return synchronized(timingLock) {
            val key = stage to category
            val next = (attemptCounts[key] ?: 0) + 1
            attemptCounts[key] = next
            saveAttemptMarkerSafely(stage, category, next)
            next
        }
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
        val actions = supportedActionsForState(
            state = issue.watchdogState,
            stage = issue.failedStage,
            kind = issue.kind,
            hasValidBackup = issue.hasValidBackup
        )
        return issue.copy(attemptCount = attempts, supportedActions = actions)
    }

    private fun buildStateIssue(
        state: WatchdogState,
        stage: StartupStage,
        lifecycleStage: StartupLifecycleStage?,
        kind: WatchdogIssueKind,
        statusLine: String,
        startupFailure: Throwable?
    ): WatchdogIssue {
        val category = inferCategoryFromStage(stage)
        val attempts = incrementAttemptCount(stage, category)
        val stageLabel = stageDisplayName(lifecycleStage, stage)
        val description = state.descriptionFor(stageLabel)
        val resettable = isResettable(stage, lifecycleStage, kind)
        val actions = supportedActionsForState(
            state = state,
            stage = stage,
            lifecycleStage = lifecycleStage,
            kind = kind,
            hasValidBackup = false
        )
        val replaceCaption = replaceDescriptionFor(stage, lifecycleStage, kind)
        val replaceLabel = if (kind == WatchdogIssueKind.MALFORMED_CBOR_CACHE ||
            lifecycleStage == StartupLifecycleStage.REGISTRY_BOOTSTRAP ||
            lifecycleStage == StartupLifecycleStage.CBOR_CACHE
        ) {
            "Rebuild Cache"
        } else {
            "Replace"
        }
        return WatchdogIssue(
            kind = kind,
            title = state.title,
            displayFilePath = displayPathFor(category, lifecycleStage),
            statusLine = statusLine,
            detailText = description,
            replaceButtonLabel = replaceLabel,
            replaceDescription = replaceCaption,
            targetFile = engine.settingsManager.settingsFile,
            repairedSettings = if (resettable) GameSettings() else null,
            failedStage = stage,
            failureCategory = category,
            likelyRecoverable = state != WatchdogState.OUT_OF_APP_MEMORY,
            modifiesUserDataNote = "User worlds are never deleted.",
            restartRequired = category == StartupFailureCategory.GL_RENDERER_INIT,
            attemptCount = attempts,
            watchdogState = state,
            supportedActions = actions
        )
    }

    private fun buildRuntimeFailureIssue(
        startupFailure: Throwable?,
        isTimeout: Boolean,
        explicitStage: StartupStage? = null,
        explicitCategory: StartupFailureCategory? = null,
        explicitAttempts: Int? = null,
        lifecycleStage: StartupLifecycleStage? = null
    ): WatchdogIssue {
        val isOom = isOutOfMemoryError(startupFailure)
        val stage = explicitStage ?: engine.startupFailureStage ?: mapLifecycleToStartupStage(lifecycleStage) ?: currentStage
        val category = explicitCategory ?: when {
            isTimeout -> StartupFailureCategory.FIRST_FRAME_TIMEOUT
            engine.startupFailureCategory != null -> engine.startupFailureCategory!!
            else -> inferCategoryFromStage(stage)
        }
        val attempts = explicitAttempts ?: incrementAttemptCount(stage, category)
        val state = when {
            isShuttingDown || engine.startupLifecycleTracker.isShuttingDown -> WatchdogState.SHUTDOWN_TRIP
            isOom -> WatchdogState.OUT_OF_APP_MEMORY
            isTimeout -> WatchdogState.STAGE_TIMED_OUT
            else -> WatchdogState.NO_PROGRESS_DETECTED
        }
        val kind = when {
            isOom -> WatchdogIssueKind.OUT_OF_MEMORY
            lifecycleStage == StartupLifecycleStage.MOD_LOADER_SCAN -> WatchdogIssueKind.CONTENT_SCAN_FAILURE
            category == StartupFailureCategory.REGISTRY_OR_CONTENT -> WatchdogIssueKind.REGISTRY_FAILURE
            category == StartupFailureCategory.GL_RENDERER_INIT -> WatchdogIssueKind.RENDERER_FAILURE
            category == StartupFailureCategory.CACHE_INTEGRITY -> WatchdogIssueKind.MALFORMED_CBOR_CACHE
            category == StartupFailureCategory.SETTINGS_INTEGRITY -> WatchdogIssueKind.MALFORMED_SETTINGS
            else -> WatchdogIssueKind.STARTUP_FREEZE
        }

        val stageLabel = stageDisplayName(lifecycleStage, stage)
        val detail = if (isOom || state == WatchdogState.SHUTDOWN_TRIP) {
            state.descriptionFor(stageLabel)
        } else {
            val base = state.descriptionFor(stageLabel)
            val errSummary = startupFailure?.let {
                " (${it::class.java.simpleName}: ${it.message ?: "error"})"
            }.orEmpty()
            base + errSummary
        }

        val actions = supportedActionsForState(
            state = state,
            stage = stage,
            lifecycleStage = lifecycleStage,
            kind = kind,
            hasValidBackup = false
        )
        val replaceCaption = replaceDescriptionFor(stage, lifecycleStage, kind)
        val replaceLabel = if (kind == WatchdogIssueKind.MALFORMED_CBOR_CACHE || kind == WatchdogIssueKind.REGISTRY_FAILURE) {
            "Rebuild Cache"
        } else {
            "Replace"
        }

        return WatchdogIssue(
            kind = kind,
            title = state.title,
            displayFilePath = displayPathFor(category, lifecycleStage),
            statusLine = when {
                isOom -> "Out of memory"
                startupFailure != null -> "Startup failed"
                else -> "No progress heartbeat"
            },
            detailText = detail,
            replaceButtonLabel = replaceLabel,
            replaceDescription = replaceCaption,
            targetFile = engine.settingsManager.settingsFile,
            repairedSettings = if (isResettable(stage, lifecycleStage, kind)) GameSettings() else null,
            failedStage = stage,
            failureCategory = category,
            likelyRecoverable = !isOom,
            modifiesUserDataNote = "User worlds are never deleted.",
            restartRequired = category == StartupFailureCategory.GL_RENDERER_INIT,
            attemptCount = attempts,
            watchdogState = state,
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

    private fun scheduleHeartbeatPoll() {
        mainHandler.removeCallbacks(heartbeatPollRunnable)
        if (!isDisposed && isResumed && !engine.hasRenderedFirstFrame && !hasReportedCurrentIssue) {
            mainHandler.postDelayed(heartbeatPollRunnable, pollIntervalMs)
        }
    }

    private fun emitIssueOnMainThread(issue: WatchdogIssue) {
        if (isDisposed || hasReportedCurrentIssue) return
        hasReportedCurrentIssue = true
        mainHandler.removeCallbacks(heartbeatPollRunnable)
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
        const val DEFAULT_FREEZE_TIMEOUT_MS = 8_000L
        const val DEFAULT_POLL_INTERVAL_MS = 250L
        const val MAX_RETRY_ATTEMPTS = 2
        const val ATTEMPT_MARKER_FILENAME = "watchdog_attempt_marker.json"

        /**
         * Returns true if [error] or any nested cause (up to depth 16) is an [OutOfMemoryError].
         */
        fun isOutOfMemoryError(error: Throwable?): Boolean {
            var cur: Throwable? = error
            var depth = 0
            while (cur != null && depth < 16) {
                if (cur is OutOfMemoryError) return true
                cur = cur.cause
                depth++
            }
            return false
        }

        fun mapLifecycleToStartupStage(stage: StartupLifecycleStage?): StartupStage? = when (stage) {
            StartupLifecycleStage.SETTINGS_DEBUG_LOAD,
            StartupLifecycleStage.SETTINGS_NORMAL_LOAD -> StartupStage.SETTINGS_LOADING
            StartupLifecycleStage.REGISTRY_BOOTSTRAP -> StartupStage.REGISTRY_INITIALIZING
            StartupLifecycleStage.CBOR_CACHE -> StartupStage.CACHE_VALIDATION
            StartupLifecycleStage.TEXTURE_ATLAS_BUILD,
            StartupLifecycleStage.RENDERER_INIT -> StartupStage.RENDERER_INITIALIZING
            StartupLifecycleStage.AUDIO_FRAMEWORK_INIT,
            StartupLifecycleStage.MOD_LOADER_SCAN,
            StartupLifecycleStage.LUAKT_RUNTIME_INIT,
            StartupLifecycleStage.WORLD_CODE_INIT -> StartupStage.MODS_INITIALIZING
            StartupLifecycleStage.FIRST_FRAME_PRESENTED -> StartupStage.FIRST_FRAME_PRODUCED
            StartupLifecycleStage.READY -> StartupStage.READY
            else -> null
        }

        fun kindForLifecycleStage(stage: StartupLifecycleStage?): WatchdogIssueKind = when (stage) {
            StartupLifecycleStage.SETTINGS_DEBUG_LOAD,
            StartupLifecycleStage.SETTINGS_NORMAL_LOAD -> WatchdogIssueKind.MALFORMED_SETTINGS
            StartupLifecycleStage.REGISTRY_BOOTSTRAP,
            StartupLifecycleStage.CBOR_CACHE -> WatchdogIssueKind.REGISTRY_FAILURE
            StartupLifecycleStage.MOD_LOADER_SCAN -> WatchdogIssueKind.CONTENT_SCAN_FAILURE
            StartupLifecycleStage.TEXTURE_ATLAS_BUILD,
            StartupLifecycleStage.RENDERER_INIT -> WatchdogIssueKind.RENDERER_FAILURE
            else -> WatchdogIssueKind.STARTUP_FREEZE
        }

        private fun stageDisplayName(lifecycleStage: StartupLifecycleStage?, stage: StartupStage): String {
            return when (lifecycleStage) {
                StartupLifecycleStage.SETTINGS_DEBUG_LOAD,
                StartupLifecycleStage.SETTINGS_NORMAL_LOAD -> "Settings load"
                StartupLifecycleStage.REGISTRY_BOOTSTRAP,
                StartupLifecycleStage.CBOR_CACHE -> "Registry initialization"
                StartupLifecycleStage.TEXTURE_ATLAS_BUILD -> "Texture atlas build"
                StartupLifecycleStage.RENDERER_INIT -> "Renderer initialization"
                StartupLifecycleStage.WORLD_CODE_INIT -> "World initialization"
                StartupLifecycleStage.AUDIO_FRAMEWORK_INIT -> "Audio initialization"
                StartupLifecycleStage.MOD_LOADER_SCAN,
                StartupLifecycleStage.LUAKT_RUNTIME_INIT -> "Content scan"
                else -> stage.displayName
            }
        }

        private fun displayPathFor(category: StartupFailureCategory, lifecycleStage: StartupLifecycleStage?): String {
            return when (lifecycleStage) {
                StartupLifecycleStage.SETTINGS_DEBUG_LOAD,
                StartupLifecycleStage.SETTINGS_NORMAL_LOAD -> "settings.json"
                StartupLifecycleStage.REGISTRY_BOOTSTRAP,
                StartupLifecycleStage.CBOR_CACHE -> "content/data.cbor"
                StartupLifecycleStage.TEXTURE_ATLAS_BUILD,
                StartupLifecycleStage.RENDERER_INIT,
                StartupLifecycleStage.WORLD_CODE_INIT,
                StartupLifecycleStage.AUDIO_FRAMEWORK_INIT,
                StartupLifecycleStage.MOD_LOADER_SCAN,
                StartupLifecycleStage.LUAKT_RUNTIME_INIT,
                StartupLifecycleStage.FIRST_FRAME_PRESENTED,
                StartupLifecycleStage.READY -> ""
                null -> when (category) {
                    StartupFailureCategory.SETTINGS_INTEGRITY -> "settings.json"
                    StartupFailureCategory.CACHE_INTEGRITY -> "content/data.cbor"
                    else -> ""
                }
                else -> ""
            }
        }

        /**
         * Returns true ONLY for resettable stages (settings load, registry bootstrap, content scan,
         * and config override integrity checks). Renderer, texture atlas, audio, world, OOM, and
         * shutdown are NOT resettable.
         */
        fun isResettable(
            stage: StartupStage,
            lifecycleStage: StartupLifecycleStage? = null,
            kind: WatchdogIssueKind? = null
        ): Boolean {
            if (kind == WatchdogIssueKind.OUT_OF_MEMORY || kind == WatchdogIssueKind.RENDERER_FAILURE) {
                return false
            }
            if (lifecycleStage != null) {
                return lifecycleStage.isResettable
            }
            return when (kind) {
                WatchdogIssueKind.MALFORMED_SETTINGS,
                WatchdogIssueKind.MALFORMED_CBOR_CACHE,
                WatchdogIssueKind.MALFORMED_UI_LAYOUT,
                WatchdogIssueKind.MALFORMED_FONT_CONFIG,
                WatchdogIssueKind.REGISTRY_FAILURE,
                WatchdogIssueKind.CONTENT_SCAN_FAILURE -> true
                else -> when (stage) {
                    StartupStage.SETTINGS_VALIDATION,
                    StartupStage.SETTINGS_LOADING,
                    StartupStage.CACHE_VALIDATION,
                    StartupStage.UI_FONT_VALIDATION,
                    StartupStage.REGISTRY_INITIALIZING -> true
                    else -> false
                }
            }
        }

        private fun replaceDescriptionFor(
            stage: StartupStage,
            lifecycleStage: StartupLifecycleStage?,
            kind: WatchdogIssueKind
        ): String {
            return when {
                kind == WatchdogIssueKind.CONTENT_SCAN_FAILURE || lifecycleStage == StartupLifecycleStage.MOD_LOADER_SCAN ->
                    "Clear user content folder and retry"
                kind == WatchdogIssueKind.MALFORMED_CBOR_CACHE ||
                    kind == WatchdogIssueKind.REGISTRY_FAILURE ||
                    lifecycleStage == StartupLifecycleStage.REGISTRY_BOOTSTRAP ||
                    lifecycleStage == StartupLifecycleStage.CBOR_CACHE ->
                    "Clear registry cache and rebuild from assets"
                kind == WatchdogIssueKind.MALFORMED_UI_LAYOUT ->
                    "Replace with default UI layout configuration"
                kind == WatchdogIssueKind.MALFORMED_FONT_CONFIG ->
                    "Replace with default bitmap font configuration"
                kind == WatchdogIssueKind.MALFORMED_SETTINGS ||
                    lifecycleStage == StartupLifecycleStage.SETTINGS_DEBUG_LOAD ||
                    lifecycleStage == StartupLifecycleStage.SETTINGS_NORMAL_LOAD ||
                    stage == StartupStage.SETTINGS_VALIDATION ||
                    stage == StartupStage.SETTINGS_LOADING ->
                    "Replace with repaired version or default settings"
                else ->
                    "Reset this step's data and retry"
            }
        }

        /**
         * Authoritative button-visibility matrix for all 12 watchdog states:
         * - `Wait`: ONLY on slow states and `BACKGROUND_WORK_RUNNING`.
         * - `Retry`, `Close`, `SafeMode`: ALWAYS shown on all 12 states.
         * - `Replace`: ONLY on resettable stages (settings load, registry bootstrap, content scan).
         */
        fun supportedActionsForState(
            state: WatchdogState,
            stage: StartupStage,
            lifecycleStage: StartupLifecycleStage? = null,
            kind: WatchdogIssueKind? = null,
            hasValidBackup: Boolean = false
        ): List<RecoveryAction> {
            val actions = mutableListOf<RecoveryAction>()
            if (state.isSlowOrBackground) {
                actions.add(RecoveryAction.WAIT)
            }
            actions.add(RecoveryAction.RETRY)
            if (hasValidBackup) {
                actions.add(RecoveryAction.RESTORE_SETTINGS_BACKUP)
            }
            if (state != WatchdogState.OUT_OF_APP_MEMORY &&
                state != WatchdogState.SHUTDOWN_TRIP &&
                isResettable(stage, lifecycleStage, kind)
            ) {
                val replaceAction = if (kind == WatchdogIssueKind.MALFORMED_CBOR_CACHE ||
                    kind == WatchdogIssueKind.REGISTRY_FAILURE ||
                    lifecycleStage == StartupLifecycleStage.REGISTRY_BOOTSTRAP ||
                    lifecycleStage == StartupLifecycleStage.CBOR_CACHE
                ) {
                    RecoveryAction.REBUILD_CACHE
                } else {
                    RecoveryAction.REPLACE_WITH_REPAIRED
                }
                actions.add(replaceAction)
            }
            actions.add(RecoveryAction.ENTER_SAFE_MODE)
            actions.add(RecoveryAction.OPEN_DIAGNOSTICS)
            actions.add(RecoveryAction.CLOSE_APP)
            return actions.distinct()
        }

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
            val stage = when (category) {
                StartupFailureCategory.SETTINGS_INTEGRITY -> StartupStage.SETTINGS_VALIDATION
                StartupFailureCategory.CACHE_INTEGRITY -> StartupStage.CACHE_VALIDATION
                StartupFailureCategory.UI_OR_FONT_CONFIG -> StartupStage.UI_FONT_VALIDATION
                StartupFailureCategory.REGISTRY_OR_CONTENT -> StartupStage.REGISTRY_INITIALIZING
                StartupFailureCategory.GL_RENDERER_INIT -> StartupStage.RENDERER_INITIALIZING
                StartupFailureCategory.FIRST_FRAME_TIMEOUT -> StartupStage.FIRST_FRAME_PRODUCED
                else -> StartupStage.WATCHDOG_ACTIVE
            }
            val kind = when (category) {
                StartupFailureCategory.SETTINGS_INTEGRITY -> WatchdogIssueKind.MALFORMED_SETTINGS
                StartupFailureCategory.CACHE_INTEGRITY -> WatchdogIssueKind.MALFORMED_CBOR_CACHE
                StartupFailureCategory.UI_OR_FONT_CONFIG -> WatchdogIssueKind.MALFORMED_UI_LAYOUT
                StartupFailureCategory.REGISTRY_OR_CONTENT -> WatchdogIssueKind.REGISTRY_FAILURE
                StartupFailureCategory.GL_RENDERER_INIT -> WatchdogIssueKind.RENDERER_FAILURE
                else -> WatchdogIssueKind.STARTUP_FREEZE
            }
            return supportedActionsForState(
                state = WatchdogState.NO_PROGRESS_DETECTED,
                stage = stage,
                kind = kind,
                hasValidBackup = hasValidBackup
            )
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
                    val actions = supportedActionsForState(
                        state = WatchdogState.NO_PROGRESS_DETECTED,
                        stage = StartupStage.SETTINGS_VALIDATION,
                        kind = WatchdogIssueKind.MALFORMED_SETTINGS,
                        hasValidBackup = settingsCheck.hasValidBackup
                    )
                    return WatchdogIssue(
                        kind = WatchdogIssueKind.MALFORMED_SETTINGS,
                        title = WatchdogState.NO_PROGRESS_DETECTED.title,
                        displayFilePath = formatRelativeFilesPath(context, settingsManager.settingsFile),
                        statusLine = "Was MALFORMED",
                        detailText = detail,
                        replaceButtonLabel = "Replace",
                        replaceDescription = "Replace with repaired version or default settings",
                        targetFile = settingsManager.settingsFile,
                        repairedSettings = settingsCheck.repairedSettings,
                        failedStage = StartupStage.SETTINGS_VALIDATION,
                        failureCategory = StartupFailureCategory.SETTINGS_INTEGRITY,
                        likelyRecoverable = true,
                        modifiesUserDataNote = "Modifies only settings.json (preserves .corrupt backup). Worlds untouched.",
                        restartRequired = false,
                        hasValidBackup = settingsCheck.hasValidBackup,
                        watchdogState = WatchdogState.NO_PROGRESS_DETECTED,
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
                        title = WatchdogState.NO_PROGRESS_DETECTED.title,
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
                        watchdogState = WatchdogState.NO_PROGRESS_DETECTED,
                        supportedActions = supportedActionsForState(
                            state = WatchdogState.NO_PROGRESS_DETECTED,
                            stage = StartupStage.CACHE_VALIDATION,
                            kind = WatchdogIssueKind.MALFORMED_CBOR_CACHE,
                            hasValidBackup = false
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
                        title = WatchdogState.NO_PROGRESS_DETECTED.title,
                        displayFilePath = formatRelativeFilesPath(context, layoutFile),
                        statusLine = "Was MALFORMED",
                        detailText = "UI layout override JSON is malformed. Replace to restore default layout config or continue in SafeMode.",
                        replaceButtonLabel = "Replace",
                        replaceDescription = "Replace with default UI layout configuration",
                        targetFile = layoutFile,
                        failedStage = StartupStage.UI_FONT_VALIDATION,
                        failureCategory = StartupFailureCategory.UI_OR_FONT_CONFIG,
                        likelyRecoverable = true,
                        modifiesUserDataNote = "Restores only UI layout override. Worlds untouched.",
                        restartRequired = false,
                        watchdogState = WatchdogState.NO_PROGRESS_DETECTED,
                        supportedActions = supportedActionsForState(
                            state = WatchdogState.NO_PROGRESS_DETECTED,
                            stage = StartupStage.UI_FONT_VALIDATION,
                            kind = WatchdogIssueKind.MALFORMED_UI_LAYOUT,
                            hasValidBackup = false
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
                        title = WatchdogState.NO_PROGRESS_DETECTED.title,
                        displayFilePath = formatRelativeFilesPath(context, fontConfigFile),
                        statusLine = "Was MALFORMED",
                        detailText = "Font config override JSON is malformed. Replace to restore default font config or continue in SafeMode.",
                        replaceButtonLabel = "Replace",
                        replaceDescription = "Replace with default bitmap font configuration",
                        targetFile = fontConfigFile,
                        failedStage = StartupStage.UI_FONT_VALIDATION,
                        failureCategory = StartupFailureCategory.UI_OR_FONT_CONFIG,
                        likelyRecoverable = true,
                        modifiesUserDataNote = "Restores only bitmap font override. Worlds untouched.",
                        restartRequired = false,
                        watchdogState = WatchdogState.NO_PROGRESS_DETECTED,
                        supportedActions = supportedActionsForState(
                            state = WatchdogState.NO_PROGRESS_DETECTED,
                            stage = StartupStage.UI_FONT_VALIDATION,
                            kind = WatchdogIssueKind.MALFORMED_FONT_CONFIG,
                            hasValidBackup = false
                        )
                    )
                }
            }

            return null
        }

        /**
         * Resets only the dependency owned by [issue]'s stage:
         * - Settings load -> reset settings.json (worlds untouched)
         * - Registry bootstrap -> clear CBOR cache and rebuild
         * - Content scan -> clear user content directory (worlds & settings untouched)
         * - Renderer / atlas / audio / OOM -> never resets settings or cache
         */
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
                WatchdogIssueKind.CONTENT_SCAN_FAILURE -> {
                    val contentDir = AndroidContentAssetSource(context).getUserModContentDir()
                    clearDirectoryContentsSafely(contentDir)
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
                WatchdogIssueKind.RENDERER_FAILURE,
                WatchdogIssueKind.OUT_OF_MEMORY -> {
                    // Non-resettable stages never wipe user settings or caches.
                    false
                }
            }
        }

        fun formatRelativeFilesPath(context: Context, file: File): String {
            val baseFiles = WorldSaveManager.getBaseFilesDir(context)
            val internalFiles = context.filesDir
            return when {
                file.parentFile?.absolutePath == baseFiles.absolutePath -> file.name
                file.absolutePath.startsWith(baseFiles.absolutePath + File.separator) -> {
                    file.relativeTo(baseFiles).invariantSeparatorsPath
                }
                file.absolutePath.startsWith(internalFiles.absolutePath + File.separator) -> {
                    file.relativeTo(internalFiles).invariantSeparatorsPath
                }
                else -> file.name
            }
        }

        private fun clearDirectoryContentsSafely(dir: File): Boolean {
            return try {
                if (!dir.exists()) return true
                val children = dir.listFiles() ?: return true
                var allOk = true
                for (child in children) {
                    if (!child.deleteRecursively()) {
                        allOk = false
                    }
                }
                allOk
            } catch (t: Throwable) {
                Log.e(TAG, "Failed clearing user content dir during watchdog repair", t)
                false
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
