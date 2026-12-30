package com.nitrous.tessellate.modding

import android.os.SystemClock
import com.nitrous.tessellate.logging.TessellateLogcatReader
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

enum class ModLogLevel(val label: String, val priority: Int) {
    DEBUG("DEBUG", 0),
    INFO("INFO", 1),
    WARN("WARN", 2),
    ERROR("ERROR", 3),
    OFF("OFF", 4);

    companion object {
        fun fromWireName(raw: String?): ModLogLevel? {
            if (raw.isNullOrBlank()) return null
            return entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
        }
    }
}

data class ModLogWriteResult(
    val success: Boolean,
    val error: String? = null
)

data class ModLogcatSnapshotResult(
    val available: Boolean,
    val lines: List<String>,
    val error: String? = null
)

/**
 * Manages isolated mod-owned file/live logging (`logs/mods/<modId>/mod.log`) and redacted live Android Logcat access
 * for TDD-032.5 Sections 6.4 and 6.6.
 */
class ModLoggingManager(
    private val baseFilesDir: File,
    private val timeProvider: () -> Long = { SystemClock.elapsedRealtime() },
    private val wallClockProvider: () -> Long = { System.currentTimeMillis() },
    val maxLogFileBytes: Long = DEFAULT_MAX_LOG_FILE_BYTES,
    val maxLiveBufferEntries: Int = DEFAULT_MAX_LIVE_ENTRIES,
    val maxMessageLength: Int = DEFAULT_MAX_MESSAGE_LENGTH,
    val rateLimitWindowMs: Long = DEFAULT_RATE_LIMIT_WINDOW_MS,
    val maxEntriesPerWindow: Int = DEFAULT_MAX_ENTRIES_PER_WINDOW
) {
    private val modLocks = ConcurrentHashMap<String, Any>()
    private val liveBuffers = ConcurrentHashMap<String, ArrayDeque<String>>()
    private val rateWindows = ConcurrentHashMap<String, ArrayDeque<Long>>()
    private val modMinLevels = ConcurrentHashMap<String, ModLogLevel>()
    @Volatile
    private var globalMinLevel: ModLogLevel = ModLogLevel.DEBUG

    fun getLevel(modId: String): ModLogLevel = modMinLevels[modId] ?: ModLogLevel.INFO

    fun getGlobalLevel(): ModLogLevel = globalMinLevel

    fun getEffectiveLevel(modId: String): ModLogLevel {
        val modLvl = getLevel(modId)
        val globLvl = globalMinLevel
        return if (modLvl.priority >= globLvl.priority) modLvl else globLvl
    }

    fun setLevel(modId: String, level: ModLogLevel) {
        modMinLevels[modId] = level
    }

    fun setGlobalLevel(level: ModLogLevel) {
        globalMinLevel = level
    }

    fun getModLogDirectory(modId: String): File {
        val safeModId = sanitizeModFolderName(modId)
        val logsRoot = File(File(baseFilesDir, "logs"), "mods")
        return File(logsRoot, safeModId)
    }

    fun getModLogFile(modId: String): File {
        return File(getModLogDirectory(modId), MOD_LOG_FILE_NAME)
    }

    fun writeLog(modId: String, level: ModLogLevel, rawMessage: String): ModLogWriteResult {
        val configuredModLevel = modMinLevels[modId]
        val minPriority = maxOf(
            globalMinLevel.priority,
            configuredModLevel?.priority ?: ModLogLevel.DEBUG.priority
        )
        if (level.priority < minPriority) {
            return ModLogWriteResult(success = true)
        }
        val sanitized = sanitizeSingleLine(rawMessage, maxMessageLength)
        val lock = lockFor(modId)
        val now = timeProvider()
        val timestamp = formatTimestamp(wallClockProvider())
        val formattedLine = "[$timestamp] [${level.label}] $sanitized"

        synchronized(lock) {
            val history = rateWindows.getOrPut(modId) { ArrayDeque() }
            while (history.isNotEmpty() && now - history.first() >= rateLimitWindowMs) {
                history.removeFirst()
            }
            if (history.size >= maxEntriesPerWindow) {
                return ModLogWriteResult(
                    success = false,
                    error = "Logging rate limit exceeded for mod '$modId'."
                )
            }
            history.addLast(now)

            // Live stream ring buffer
            val ring = liveBuffers.getOrPut(modId) { ArrayDeque() }
            while (ring.size >= maxLiveBufferEntries) {
                ring.removeFirst()
            }
            ring.addLast(formattedLine)

            // Persistent mod-owned file storage inside designated logs/mods/<modId>/ directory
            val logFile = getModLogFile(modId)
            val parent = logFile.parentFile
            if (parent != null && !parent.exists()) {
                parent.mkdirs()
            }
            val lineBytes = (formattedLine + "\n").toByteArray(Charsets.UTF_8)
            if (logFile.exists() && logFile.length() + lineBytes.size > maxLogFileBytes) {
                rotateLogFileLocked(logFile)
            }
            logFile.appendText(formattedLine + "\n", Charsets.UTF_8)
        }
        return ModLogWriteResult(success = true)
    }

    fun recordAlertBestEffort(modId: String, message: String) {
        try {
            val sanitized = sanitizeSingleLine(message, maxMessageLength)
            val lock = lockFor(modId)
            val formattedLine = "[${formatTimestamp(wallClockProvider())}] [ALERT] $sanitized"
            synchronized(lock) {
                val ring = liveBuffers.getOrPut(modId) { ArrayDeque() }
                while (ring.size >= maxLiveBufferEntries) {
                    ring.removeFirst()
                }
                ring.addLast(formattedLine)
                val logFile = getModLogFile(modId)
                logFile.parentFile?.mkdirs()
                if (logFile.exists() && logFile.length() > maxLogFileBytes) {
                    rotateLogFileLocked(logFile)
                }
                logFile.appendText(formattedLine + "\n", Charsets.UTF_8)
            }
        } catch (_: Throwable) {
            // Never allow auxiliary alert logging to interfere with UI alert display
        }
    }

    fun readStoredLogs(modId: String, maxLines: Int = DEFAULT_READ_LINES): List<String> {
        val boundedMax = maxLines.coerceIn(1, MAX_READ_LINES)
        val lock = lockFor(modId)
        synchronized(lock) {
            val logFile = getModLogFile(modId)
            if (!logFile.isFile) return emptyList()
            return try {
                val allLines = logFile.readLines(Charsets.UTF_8)
                if (allLines.size <= boundedMax) allLines else allLines.takeLast(boundedMax)
            } catch (_: Throwable) {
                emptyList()
            }
        }
    }

    fun readLiveLogs(modId: String, maxLines: Int = DEFAULT_READ_LINES): List<String> {
        val boundedMax = maxLines.coerceIn(1, MAX_READ_LINES)
        val lock = lockFor(modId)
        synchronized(lock) {
            val ring = liveBuffers[modId] ?: return emptyList()
            val list = ring.toList()
            return if (list.size <= boundedMax) list else list.takeLast(boundedMax)
        }
    }

    fun readLiveLogcat(
        logcatReader: TessellateLogcatReader?,
        maxLines: Int = DEFAULT_READ_LINES
    ): ModLogcatSnapshotResult {
        if (logcatReader == null) {
            return ModLogcatSnapshotResult(
                available = false,
                lines = emptyList(),
                error = "Android Logcat reader is unavailable."
            )
        }
        val boundedMax = maxLines.coerceIn(1, MAX_READ_LINES)
        return try {
            val rawLines = logcatReader.snapshotLines()
            val startErr = logcatReader.lastStartError
            if (rawLines.isEmpty() && startErr != null) {
                ModLogcatSnapshotResult(
                    available = false,
                    lines = emptyList(),
                    error = startErr
                )
            } else {
                val tail = if (rawLines.size <= boundedMax) rawLines else rawLines.takeLast(boundedMax)
                val redacted = tail.map { redactSensitiveLogcatLine(it) }
                ModLogcatSnapshotResult(
                    available = startErr == null || rawLines.isNotEmpty(),
                    lines = redacted,
                    error = startErr
                )
            }
        } catch (t: Throwable) {
            ModLogcatSnapshotResult(
                available = false,
                lines = emptyList(),
                error = t.message ?: "Logcat unavailable."
            )
        }
    }

    private fun rotateLogFileLocked(logFile: File) {
        val backup = File(logFile.parentFile, "$MOD_LOG_FILE_NAME.1")
        if (backup.exists()) {
            backup.delete()
        }
        if (!logFile.renameTo(backup)) {
            logFile.writeText("", Charsets.UTF_8)
        }
    }

    private fun lockFor(modId: String): Any = modLocks.computeIfAbsent(modId) { Any() }

    private fun formatTimestamp(epochMs: Long): String {
        val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
        return fmt.format(Date(epochMs))
    }

    private fun sanitizeModFolderName(modId: String): String {
        val cleaned = modId.trim().replace('/', '_').replace('\\', '_').replace("..", "_")
        return cleaned.ifBlank { "_unknown" }
    }

    private fun sanitizeSingleLine(raw: String, maxLen: Int): String {
        val sb = StringBuilder(raw.length.coerceAtMost(maxLen + 8))
        for (ch in raw) {
            when {
                ch == '\r' || ch == '\n' || ch == '\t' -> sb.append(' ')
                ch < ' ' || ch == '\u007F' -> continue
                else -> sb.append(ch)
            }
            if (sb.length >= maxLen) break
        }
        return sb.toString().trimEnd()
    }

    companion object {
        const val MOD_LOG_FILE_NAME = "mod.log"
        const val DEFAULT_MAX_LOG_FILE_BYTES = 512L * 1024L
        const val DEFAULT_MAX_LIVE_ENTRIES = 200
        const val DEFAULT_MAX_MESSAGE_LENGTH = 512
        const val DEFAULT_RATE_LIMIT_WINDOW_MS = 1_000L
        const val DEFAULT_MAX_ENTRIES_PER_WINDOW = 20
        const val DEFAULT_READ_LINES = 100
        const val MAX_READ_LINES = 500

        private val BEARER_REGEX = Regex("(?i)(bearer\\s+)[A-Za-z0-9._\\-+/=]{6,}")
        private val KEY_VALUE_SECRET_REGEX = Regex(
            "(?i)\\b(authorization|auth_token|access_token|refresh_token|id_token|token|password|passwd|pwd|secret|api_key|apikey|session_id|cookie|private_key)\\b(\\s*[:=]\\s*)(\"[^\"]*\"|'[^']*'|[^\\s,;]+)"
        )
        private val EMAIL_REGEX = Regex("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}")

        fun redactSensitiveLogcatLine(line: String): String {
            var out = BEARER_REGEX.replace(line) { mr -> "${mr.groupValues[1]}[REDACTED]" }
            out = KEY_VALUE_SECRET_REGEX.replace(out) { mr ->
                "${mr.groupValues[1]}${mr.groupValues[2]}[REDACTED]"
            }
            out = EMAIL_REGEX.replace(out, "[REDACTED_EMAIL]")
            return out
        }
    }
}
