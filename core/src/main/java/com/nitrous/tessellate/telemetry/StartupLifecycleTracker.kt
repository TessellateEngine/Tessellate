package com.nitrous.tessellate.telemetry

/**
 * Canonical ordered startup lifecycle stages required by TDD-034a.
 * Order matches exact instrumentation semantics: `settings-debug load` runs before `settings-normal load`.
 */
enum class StartupLifecycleStage(val displayName: String) {
    SHELL_CREATED("shell created"),
    WATCHDOG_INSTALLED("watchdog installed"),
    SETTINGS_DEBUG_LOAD("settings-debug load"),
    SETTINGS_NORMAL_LOAD("settings-normal load"),
    REGISTRY_BOOTSTRAP("registry bootstrap"),
    CBOR_CACHE("CBOR cache"),
    TEXTURE_ATLAS_BUILD("texture atlas build"),
    RENDERER_INIT("renderer init"),
    AUDIO_FRAMEWORK_INIT("audio framework init"),
    MOD_LOADER_SCAN("mod loader scan"),
    LUAKT_RUNTIME_INIT("LuaKT runtime init"),
    WORLD_CODE_INIT("world code init"),
    FIRST_FRAME_PRESENTED("first frame presented"),
    READY("ready")
}

enum class StageStatus {
    PENDING,
    RUNNING,
    OK,
    FAILED,
    SKIPPED
}

enum class CborCacheOutcome(val label: String) {
    NONE("none"),
    HIT("hit"),
    MISS("miss"),
    REBUILD("rebuild")
}

data class StageRecord(
    val stage: StartupLifecycleStage,
    val name: String,
    val startNanos: Long,
    val endNanos: Long,
    val elapsedNanos: Long,
    val status: StageStatus,
    val error: String?,
    val completedUnits: Int,
    val totalUnits: Int,
    val detail: String?
) {
    val elapsedMs: Double
        get() = elapsedNanos / 1_000_000.0
}

/**
 * Count-based progress formatting (TDD-034a):
 * - Countable stage -> `N/N` (percentage is secondary only, never sole indicator)
 * - Non-countable stage -> `working…` (never fabricates percentages)
 */
data class StartupProgressDisplay(
    val text: String,
    val completedUnits: Int,
    val totalUnits: Int,
    val secondaryPercent: Int?,
    val isCountable: Boolean
) {
    companion object {
        const val WORKING_TEXT = "working\u2026"

        fun fromCounts(completed: Int, total: Int): StartupProgressDisplay {
            return if (total > 0) {
                val safeCompleted = completed.coerceIn(0, total)
                val pct = ((safeCompleted.toLong() * 100L) / total.toLong()).toInt().coerceIn(0, 100)
                StartupProgressDisplay(
                    text = "$safeCompleted/$total",
                    completedUnits = safeCompleted,
                    totalUnits = total,
                    secondaryPercent = pct,
                    isCountable = true
                )
            } else {
                StartupProgressDisplay(
                    text = WORKING_TEXT,
                    completedUnits = 0,
                    totalUnits = 0,
                    secondaryPercent = null,
                    isCountable = false
                )
            }
        }
    }
}

/**
 * Zero-allocation-after-startup lifecycle tracker living in `:core`.
 *
 * Uses fixed pre-allocated parallel arrays indexed by [StartupLifecycleStage.ordinal] so
 * hot paths and post-startup reads avoid allocating per frame.
 */
class StartupLifecycleTracker(
    private val clockNanos: () -> Long = { System.nanoTime() }
) {
    private val lock = Any()
    private val stageCount = StartupLifecycleStage.entries.size

    private val startNanos = LongArray(stageCount)
    private val endNanos = LongArray(stageCount)
    private val elapsedNanos = LongArray(stageCount)
    private val completedUnits = IntArray(stageCount)
    private val totalUnits = IntArray(stageCount)
    private val statuses = Array(stageCount) { StageStatus.PENDING }
    private val errors = arrayOfNulls<String>(stageCount)
    private val details = arrayOfNulls<String>(stageCount)

    @Volatile
    var cborCacheOutcome: CborCacheOutcome = CborCacheOutcome.NONE
        private set

    @Volatile
    var activeStage: StartupLifecycleStage? = null
        private set

    @Volatile
    var failedStage: StartupLifecycleStage? = null
        private set

    @Volatile
    var isStartupComplete: Boolean = false
        private set

    @Volatile
    var totalElapsedNanos: Long = 0L
        private set

    fun beginStage(
        stage: StartupLifecycleStage,
        totalWorkUnits: Int = 0,
        detail: String? = null
    ) {
        val now = clockNanos()
        val idx = stage.ordinal
        synchronized(lock) {
            startNanos[idx] = now
            endNanos[idx] = 0L
            elapsedNanos[idx] = 0L
            completedUnits[idx] = 0
            totalUnits[idx] = totalWorkUnits.coerceAtLeast(0)
            statuses[idx] = StageStatus.RUNNING
            errors[idx] = null
            if (detail != null) {
                details[idx] = detail
            }
            activeStage = stage
        }
    }

    fun updateStageProgress(stage: StartupLifecycleStage, completed: Int, total: Int) {
        val idx = stage.ordinal
        synchronized(lock) {
            val safeTotal = total.coerceAtLeast(0)
            totalUnits[idx] = safeTotal
            completedUnits[idx] = if (safeTotal > 0) completed.coerceIn(0, safeTotal) else 0
        }
    }

    fun endStage(
        stage: StartupLifecycleStage,
        status: StageStatus = StageStatus.OK,
        error: String? = null,
        detail: String? = null
    ) {
        val now = clockNanos()
        val idx = stage.ordinal
        synchronized(lock) {
            val start = if (startNanos[idx] > 0L) startNanos[idx] else now
            startNanos[idx] = start
            endNanos[idx] = now
            elapsedNanos[idx] = (now - start).coerceAtLeast(0L)
            statuses[idx] = status
            if (error != null) {
                errors[idx] = error
            }
            if (detail != null) {
                details[idx] = detail
            }
            if (status == StageStatus.OK && totalUnits[idx] > 0) {
                completedUnits[idx] = totalUnits[idx]
            }
            if (status == StageStatus.FAILED) {
                failedStage = stage
            }
            if (activeStage == stage) {
                activeStage = null
            }
            if (stage == StartupLifecycleStage.READY && status == StageStatus.OK) {
                val firstStart = findEarliestStartLocked()
                totalElapsedNanos = if (firstStart > 0L) (now - firstStart).coerceAtLeast(0L) else elapsedNanos[idx]
                isStartupComplete = true
            }
        }
    }

    fun failStage(stage: StartupLifecycleStage, error: Throwable) {
        val msg = error.message?.takeIf { it.isNotBlank() } ?: error::class.java.simpleName
        endStage(stage, StageStatus.FAILED, error = msg)
    }

    fun failStage(stage: StartupLifecycleStage, errorMessage: String) {
        endStage(stage, StageStatus.FAILED, error = errorMessage.ifBlank { "unknown error" })
    }

    fun skipStage(stage: StartupLifecycleStage, reason: String? = null) {
        val now = clockNanos()
        val idx = stage.ordinal
        synchronized(lock) {
            if (startNanos[idx] == 0L) {
                startNanos[idx] = now
            }
            endNanos[idx] = now
            elapsedNanos[idx] = 0L
            statuses[idx] = StageStatus.SKIPPED
            errors[idx] = null
            if (reason != null) {
                details[idx] = reason
            }
            if (activeStage == stage) {
                activeStage = null
            }
        }
    }

    fun recordCborCacheOutcome(outcome: CborCacheOutcome, detail: String? = null) {
        cborCacheOutcome = outcome
        synchronized(lock) {
            val idx = StartupLifecycleStage.CBOR_CACHE.ordinal
            details[idx] = detail ?: outcome.label
        }
    }

    /**
     * Convenience wrapper running [block] within [stage] start/end/failure attribution.
     */
    inline fun <T> traceStage(
        stage: StartupLifecycleStage,
        totalWorkUnits: Int = 0,
        detail: String? = null,
        block: () -> T
    ): T {
        beginStage(stage, totalWorkUnits, detail)
        return try {
            val result = block()
            endStage(stage, StageStatus.OK)
            result
        } catch (t: Throwable) {
            failStage(stage, t)
            throw t
        }
    }

    // Zero-allocation primitive accessors for hot paths
    fun statusOf(stage: StartupLifecycleStage): StageStatus = synchronized(lock) {
        statuses[stage.ordinal]
    }

    fun elapsedNanosOf(stage: StartupLifecycleStage): Long = synchronized(lock) {
        elapsedNanos[stage.ordinal]
    }

    fun completedUnitsOf(stage: StartupLifecycleStage): Int = synchronized(lock) {
        completedUnits[stage.ordinal]
    }

    fun totalUnitsOf(stage: StartupLifecycleStage): Int = synchronized(lock) {
        totalUnits[stage.ordinal]
    }

    fun detailOf(stage: StartupLifecycleStage): String? = synchronized(lock) {
        details[stage.ordinal]
    }

    fun errorOf(stage: StartupLifecycleStage): String? = synchronized(lock) {
        errors[stage.ordinal]
    }

    fun progressOf(stage: StartupLifecycleStage): StartupProgressDisplay = synchronized(lock) {
        val idx = stage.ordinal
        StartupProgressDisplay.fromCounts(completedUnits[idx], totalUnits[idx])
    }

    fun completedStageCount(): Int = synchronized(lock) {
        var count = 0
        for (i in 0 until stageCount) {
            val s = statuses[i]
            if (s == StageStatus.OK || s == StageStatus.SKIPPED) {
                count++
            }
        }
        count
    }

    fun totalStageCount(): Int = stageCount

    fun overallProgress(): StartupProgressDisplay = synchronized(lock) {
        var count = 0
        for (i in 0 until stageCount) {
            val s = statuses[i]
            if (s == StageStatus.OK || s == StageStatus.SKIPPED) {
                count++
            }
        }
        StartupProgressDisplay.fromCounts(count, stageCount)
    }

    fun snapshotRecords(): List<StageRecord> = synchronized(lock) {
        val stages = StartupLifecycleStage.entries
        val out = ArrayList<StageRecord>(stageCount)
        for (i in 0 until stageCount) {
            val st = stages[i]
            out.add(
                StageRecord(
                    stage = st,
                    name = st.displayName,
                    startNanos = startNanos[i],
                    endNanos = endNanos[i],
                    elapsedNanos = elapsedNanos[i],
                    status = statuses[i],
                    error = errors[i],
                    completedUnits = completedUnits[i],
                    totalUnits = totalUnits[i],
                    detail = details[i]
                )
            )
        }
        out
    }

    /**
     * Resets all recorded stage timings for a fresh startup attempt (e.g., retry after failure).
     */
    fun reset() {
        synchronized(lock) {
            for (i in 0 until stageCount) {
                startNanos[i] = 0L
                endNanos[i] = 0L
                elapsedNanos[i] = 0L
                completedUnits[i] = 0
                totalUnits[i] = 0
                statuses[i] = StageStatus.PENDING
                errors[i] = null
                details[i] = null
            }
            cborCacheOutcome = CborCacheOutcome.NONE
            activeStage = null
            failedStage = null
            isStartupComplete = false
            totalElapsedNanos = 0L
        }
    }

    /**
     * Formats startup timings for inclusion in the existing Share Logs output (TDD-028C).
     */
    fun formatForLogs(): String {
        val records = snapshotRecords()
        val sb = StringBuilder(1024)
        sb.append("=== Startup Lifecycle Timings (TDD-034a) ===\n")
        sb.append("CBOR cache: ").append(cborCacheOutcome.label).append('\n')
        for (r in records) {
            sb.append("  - ").append(r.name).append(": ").append(r.status.name)
            if (r.endNanos > 0L || r.elapsedNanos > 0L) {
                sb.append(" (").append(formatMs(r.elapsedMs)).append(" ms)")
            }
            if (r.totalUnits > 0) {
                sb.append(" [").append(r.completedUnits).append('/').append(r.totalUnits).append(']')
            }
            if (!r.detail.isNullOrBlank()) {
                sb.append(" {").append(r.detail).append('}')
            }
            if (!r.error.isNullOrBlank()) {
                sb.append(" ERROR=").append(r.error)
            }
            sb.append('\n')
        }
        if (totalElapsedNanos > 0L) {
            sb.append("Total startup: ").append(formatMs(totalElapsedNanos / 1_000_000.0)).append(" ms\n")
        }
        return sb.toString()
    }

    private fun findEarliestStartLocked(): Long {
        var earliest = Long.MAX_VALUE
        for (i in 0 until stageCount) {
            val s = startNanos[i]
            if (s > 0L && s < earliest) {
                earliest = s
            }
        }
        return if (earliest == Long.MAX_VALUE) 0L else earliest
    }

    companion object {
        private fun formatMs(ms: Double): String {
            val tenths = ((ms * 10.0) + 0.5).toLong()
            val whole = tenths / 10L
            val frac = tenths % 10L
            return "$whole.$frac"
        }
    }
}
