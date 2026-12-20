package com.nitrous.tessellate.logging

import android.content.Context
import android.util.Log
import com.nitrous.tessellate.save.WorldSaveManager
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Parsed metadata from an Android `logcat -v threadtime` line.
 */
data class ParsedLogcatEntry(
    val priority: Char,
    val tag: String,
    val rawLine: String
)

/**
 * Configurable self-app Logcat reader that executes
 * `Runtime.getRuntime().exec(arrayOf("logcat", "-v", "threadtime", "-T", "1"))`,
 * filters lines strictly to tags starting with `Tessellate` or `ModLoader`,
 * respects [verboseLoggingEnabled], and maintains a bounded thread-safe ring buffer.
 */
class TessellateLogcatReader(
    initialCapacity: Int = DEFAULT_BUFFER_SIZE,
    initialVerboseLogging: Boolean = false,
    private val processFactory: () -> Process = {
        Runtime.getRuntime().exec(LOGCAT_COMMAND)
    }
) {
    private val bufferLock = Any()
    private val lifecycleLock = Any()
    private val ringBuffer = ArrayDeque<String>()
    private val running = AtomicBoolean(false)

    @Volatile
    private var activeProcess: Process? = null

    @Volatile
    private var readerThread: Thread? = null

    var bufferCapacity: Int = initialCapacity.coerceIn(MIN_BUFFER_SIZE, MAX_BUFFER_SIZE)
        set(value) {
            val clamped = value.coerceIn(MIN_BUFFER_SIZE, MAX_BUFFER_SIZE)
            synchronized(bufferLock) {
                field = clamped
                while (ringBuffer.size > clamped) {
                    ringBuffer.removeFirst()
                }
            }
        }

    @Volatile
    var verboseLoggingEnabled: Boolean = initialVerboseLogging

    @Volatile
    var lastStartError: String? = null
        private set

    fun isRunning(): Boolean = running.get()

    /**
     * Starts reading self-logs on a background daemon thread if not already running.
     */
    fun start() {
        synchronized(lifecycleLock) {
            if (running.getAndSet(true)) return
            lastStartError = null
            val thread = Thread({
                readLoop()
            }, "Tessellate-LogcatReader").apply {
                isDaemon = true
            }
            readerThread = thread
            thread.start()
        }
    }

    /**
     * Stops the logcat subprocess and reader thread cleanly.
     */
    fun stop() {
        val processToStop: Process?
        val threadToStop: Thread?
        synchronized(lifecycleLock) {
            running.set(false)
            processToStop = activeProcess
            activeProcess = null
            threadToStop = readerThread
            readerThread = null
        }
        try {
            processToStop?.destroy()
        } catch (_: Throwable) {
        }
        try {
            threadToStop?.interrupt()
        } catch (_: Throwable) {
        }
    }

    private fun readLoop() {
        var proc: Process? = null
        try {
            proc = processFactory()
            if (!running.get()) {
                proc.destroy()
                return
            }
            activeProcess = proc
            BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).use { reader ->
                while (running.get() && !Thread.currentThread().isInterrupted) {
                    val line = reader.readLine() ?: break
                    ingestLogcatLine(line)
                }
            }
        } catch (t: Throwable) {
            if (running.get()) {
                lastStartError = t.message ?: t::class.java.simpleName
                Log.w(TAG, "Logcat reader stopped or unavailable: ${lastStartError}")
            }
        } finally {
            running.set(false)
            activeProcess = null
            try {
                proc?.destroy()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Parses, filters, and appends a raw `logcat -v threadtime` line to the ring buffer if eligible.
     *
     * @return `true` if the line passed tag/verbosity filtering and was stored.
     */
    fun ingestLogcatLine(line: String): Boolean {
        val parsed = parseThreadtimeLine(line) ?: return false
        if (!isAllowedTag(parsed.tag)) return false
        if (!verboseLoggingEnabled && parsed.priority == 'V') return false

        appendFilteredLine(parsed.rawLine)
        return true
    }

    fun appendFilteredLine(line: String) {
        synchronized(bufferLock) {
            val cap = bufferCapacity
            while (ringBuffer.size >= cap) {
                ringBuffer.removeFirst()
            }
            ringBuffer.addLast(line)
        }
    }

    fun snapshotLines(): List<String> = synchronized(bufferLock) {
        ringBuffer.toList()
    }

    fun size(): Int = synchronized(bufferLock) { ringBuffer.size }

    fun clear() {
        synchronized(bufferLock) {
            ringBuffer.clear()
        }
    }

    /**
     * Writes the current ring buffer contents to `files/logs/tessellate_logs.txt` atomically.
     */
    fun exportToFile(context: Context, extraSection: String? = null): File {
        val logFile = resolveExportLogFile(context)
        val lines = snapshotLines()
        val body = if (lines.isEmpty()) {
            "# Tessellate Logs (no matching Tessellate/ModLoader logcat lines captured yet)\n"
        } else {
            lines.joinToString(separator = "\n", postfix = "\n")
        }
        val content = if (!extraSection.isNullOrBlank()) {
            buildString {
                append(extraSection)
                if (!extraSection.endsWith('\n')) append('\n')
                append('\n')
                append(body)
            }
        } else {
            body
        }
        writeTextAtomically(logFile, content)
        return logFile
    }

    private fun writeTextAtomically(targetFile: File, text: String) {
        val parent = targetFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmpFile = File(parent, "${targetFile.name}.tmp")
        tmpFile.writeText(text, Charsets.UTF_8)
        if (targetFile.exists()) {
            targetFile.delete()
        }
        if (!tmpFile.renameTo(targetFile)) {
            targetFile.writeText(text, Charsets.UTF_8)
            tmpFile.delete()
        }
    }

    companion object {
        private const val TAG = "Tessellate.Logcat"

        const val MIN_BUFFER_SIZE = 100
        const val MAX_BUFFER_SIZE = 5000
        const val DEFAULT_BUFFER_SIZE = 500
        const val LOGS_DIR_NAME = "logs"
        const val EXPORT_FILE_NAME = "tessellate_logs.txt"

        val LOGCAT_COMMAND = arrayOf("logcat", "-v", "threadtime", "-T", "1")

        // Matches: "MM-DD HH:MM:SS.mmm  PID  TID P TAG : message"
        private val THREADTIME_REGEX = Regex(
            "^\\s*\\d{2}-\\d{2}\\s+\\d{2}:\\d{2}:\\d{2}\\.\\d+\\s+\\d+\\s+\\d+\\s+([VDIWEFA])\\s+([^:]+?)\\s*:\\s?.*$"
        )

        fun isAllowedTag(tag: String): Boolean {
            return tag.startsWith("Tessellate") || tag.startsWith("ModLoader")
        }

        fun parseThreadtimeLine(line: String): ParsedLogcatEntry? {
            if (line.isBlank()) return null
            val match = THREADTIME_REGEX.matchEntire(line) ?: return null
            val priority = match.groupValues[1].firstOrNull() ?: return null
            val tag = match.groupValues[2].trim()
            if (tag.isEmpty()) return null
            return ParsedLogcatEntry(
                priority = priority,
                tag = tag,
                rawLine = line
            )
        }

        fun resolveLogsDir(context: Context): File {
            return File(WorldSaveManager.getBaseFilesDir(context), LOGS_DIR_NAME)
        }

        fun resolveExportLogFile(context: Context): File {
            return File(resolveLogsDir(context), EXPORT_FILE_NAME)
        }
    }
}
