package com.nitrous.tessellate.watchdog

/**
 * Explicit startup lifecycle stages for attributing startup timings and failures.
 */
enum class StartupStage(val displayName: String) {
    SHELL_CREATED("Shell Created"),
    WATCHDOG_ACTIVE("Watchdog Active"),
    ENGINE_CONSTRUCTED("Engine Constructed"),
    SETTINGS_VALIDATION("Settings Validation"),
    CACHE_VALIDATION("Cache Validation"),
    UI_FONT_VALIDATION("UI & Font Validation"),
    REGISTRY_INITIALIZING("Registry Initialization"),
    MODS_INITIALIZING("Mods Initialization"),
    SETTINGS_LOADING("Settings Load"),
    RENDERER_INITIALIZING("Renderer Initialization"),
    FIRST_FRAME_PRODUCED("First Frame"),
    READY("Ready"),
    RECOVERING("Recovering"),
    FAILED("Recovery Required")
}

/**
 * Explicit failure categories driving conservative, stage-specific recovery actions.
 */
enum class StartupFailureCategory(
    val displayName: String,
    val likelyRecoverable: Boolean
) {
    SETTINGS_INTEGRITY("Settings Integrity", true),
    CACHE_INTEGRITY("Cache Integrity", true),
    UI_OR_FONT_CONFIG("UI or Font Configuration", true),
    REGISTRY_OR_CONTENT("Registry or Content Init", true),
    GL_RENDERER_INIT("GL / Renderer Initialization", true),
    FIRST_FRAME_TIMEOUT("First-Frame Timeout", true),
    WORLD_LOAD("World Load", true),
    SAVE_FAILURE("World Save", true),
    UNKNOWN("Unexpected Startup Error", false)
}

/**
 * Targeted actions supported by the watchdog recovery UI; only valid actions for the current
 * failure category and attempt count should be surfaced.
 */
enum class RecoveryAction(val label: String) {
    RETRY("Retry"),
    RESTORE_SETTINGS_BACKUP("Restore Backup"),
    REPLACE_WITH_REPAIRED("Replace"),
    REBUILD_CACHE("Rebuild Cache"),
    ENTER_SAFE_MODE("Safe Mode"),
    OPEN_DIAGNOSTICS("Diagnostics"),
    CLOSE_APP("Close")
}

data class StartupStageTiming(
    val stage: StartupStage,
    val startElapsedMs: Long,
    val endElapsedMs: Long? = null,
    val errorSummary: String? = null
) {
    val durationMs: Long?
        get() = endElapsedMs?.let { (it - startElapsedMs).coerceAtLeast(0L) }
}

/**
 * Ephemeral runtime overrides applied when booting in Safe Mode.
 * Never persisted over the user's normal `settings.json` unless explicitly requested.
 */
data class SafeModeConfig(
    val enabled: Boolean = false,
    val disableAstcTextures: Boolean = true,
    val disableMipmapping: Boolean = true,
    val disableAnisotropicFiltering: Boolean = true,
    val disableParallelMeshing: Boolean = true,
    val disableAsyncMeshPrebuild: Boolean = true,
    val disableNanoTimeProfiler: Boolean = true,
    val bypassUserUiOverrides: Boolean = true,
    val skipModsOnBoot: Boolean = true,
    val reason: String = ""
) {
    fun describeBypassedFeatures(): List<String> {
        if (!enabled) return emptyList()
        return buildList {
            if (disableAstcTextures) add("ASTC compressed textures")
            if (disableMipmapping) add("Texture mipmapping")
            if (disableAnisotropicFiltering) add("Anisotropic filtering")
            if (disableParallelMeshing) add("Parallel chunk meshing")
            if (disableAsyncMeshPrebuild) add("Async mesh prebuild")
            if (disableNanoTimeProfiler) add("NanoTime profiler")
            if (bypassUserUiOverrides) add("User UI/font layout overrides")
            if (skipModsOnBoot) add("Lua/external mod scripts")
        }
    }
}

data class RecoveryAttemptRecord(
    val timestampMs: Long,
    val stage: StartupStage,
    val category: StartupFailureCategory,
    val action: RecoveryAction,
    val succeeded: Boolean,
    val note: String = ""
)

data class StartupDiagnosticsReport(
    val generatedAtMs: Long,
    val currentStage: StartupStage,
    val failedStage: StartupStage?,
    val failureCategory: StartupFailureCategory?,
    val safeModeConfig: SafeModeConfig,
    val settingsLoadSource: String,
    val saveStatusSummary: String,
    val stageTimings: List<StartupStageTiming>,
    val recoveryAttempts: List<RecoveryAttemptRecord>,
    val memorySummary: String,
    val recentLogLines: List<String>
) {
    fun formatPlainText(): String = buildString {
        appendLine("=== TESSELLATE STARTUP & RECOVERY DIAGNOSTICS ===")
        appendLine("Current Stage: ${currentStage.displayName}")
        failedStage?.let { appendLine("Failed Stage: ${it.displayName}") }
        failureCategory?.let {
            appendLine("Category: ${it.displayName} (likelyRecoverable=${it.likelyRecoverable})")
        }
        appendLine("Safe Mode: ${if (safeModeConfig.enabled) "ACTIVE" else "OFF"}")
        if (safeModeConfig.enabled) {
            val bypassed = safeModeConfig.describeBypassedFeatures()
            appendLine("Bypassed Features (${bypassed.size}): ${bypassed.joinToString(", ")}")
            if (safeModeConfig.reason.isNotBlank()) {
                appendLine("Safe Mode Reason: ${safeModeConfig.reason}")
            }
        }
        appendLine("Settings Source: $settingsLoadSource")
        appendLine("Save Pipeline: $saveStatusSummary")
        appendLine("Memory: $memorySummary")
        appendLine()
        appendLine("-- Stage Timings --")
        if (stageTimings.isEmpty()) {
            appendLine("(none recorded)")
        } else {
            for (t in stageTimings) {
                val dur = t.durationMs?.let { "${it}ms" } ?: "active"
                val err = t.errorSummary?.let { " | err=$it" } ?: ""
                appendLine("* ${t.stage.displayName}: $dur$err")
            }
        }
        appendLine()
        appendLine("-- Recovery Attempts (${recoveryAttempts.size}) --")
        if (recoveryAttempts.isEmpty()) {
            appendLine("(none)")
        } else {
            for (r in recoveryAttempts) {
                appendLine("* [${r.stage.displayName}/${r.category.name}] ${r.action.label} -> ok=${r.succeeded} ${r.note}".trim())
            }
        }
        if (recentLogLines.isNotEmpty()) {
            appendLine()
            appendLine("-- Recent Logs (${recentLogLines.size}) --")
            for (line in recentLogLines.takeLast(12)) {
                appendLine(line)
            }
        }
    }
}
