package com.nitrous.tessellate.modding

import android.os.SystemClock
import java.util.concurrent.atomic.AtomicLong

data class ModToastAlert(
    val id: Long,
    val modId: String,
    val modName: String,
    val message: String,
    val createdAtMs: Long,
    val expiresAtMs: Long
)

data class AlertPostResult(
    val accepted: Boolean,
    val alert: ModToastAlert? = null,
    val error: String? = null
)

/**
 * Bounded, rate-limited, auto-dismissing in-game notification manager for `logging.alert()` (TDD-032.5 Section 6.5).
 */
class ModAlertManager(
    private val timeProvider: () -> Long = { SystemClock.elapsedRealtime() },
    val maxMessageLength: Int = DEFAULT_MAX_MESSAGE_LENGTH,
    val maxQueueSize: Int = DEFAULT_MAX_QUEUE_SIZE,
    val alertDurationMs: Long = DEFAULT_ALERT_DURATION_MS,
    val rateLimitWindowMs: Long = DEFAULT_RATE_LIMIT_WINDOW_MS,
    val maxAlertsPerWindow: Int = DEFAULT_MAX_ALERTS_PER_WINDOW
) {
    private val lock = Any()
    private val nextId = AtomicLong(1L)
    private val queue = ArrayDeque<ModToastAlert>()
    private val modCallTimestamps = HashMap<String, ArrayDeque<Long>>()

    fun postAlert(modId: String, modName: String, rawMessage: String): AlertPostResult {
        val cleaned = sanitizeAlertMessage(rawMessage)
        if (cleaned.isEmpty()) {
            return AlertPostResult(false, error = "Alert message cannot be blank.")
        }
        if (cleaned.length > maxMessageLength) {
            return AlertPostResult(
                false,
                error = "Alert message exceeds maximum length ($maxMessageLength characters)."
            )
        }

        val now = timeProvider()
        synchronized(lock) {
            pruneExpiredLocked(now)

            val history = modCallTimestamps.getOrPut(modId) { ArrayDeque() }
            while (history.isNotEmpty() && now - history.first() >= rateLimitWindowMs) {
                history.removeFirst()
            }
            if (history.size >= maxAlertsPerWindow) {
                return AlertPostResult(
                    false,
                    error = "Alert rate limit exceeded for mod '$modId' (max $maxAlertsPerWindow per ${rateLimitWindowMs / 1000}s)."
                )
            }

            if (queue.size >= maxQueueSize) {
                return AlertPostResult(
                    false,
                    error = "Alert notification queue is full (max $maxQueueSize active notifications)."
                )
            }

            history.addLast(now)
            val alert = ModToastAlert(
                id = nextId.getAndIncrement(),
                modId = modId,
                modName = modName.ifBlank { modId },
                message = cleaned,
                createdAtMs = now,
                expiresAtMs = now + alertDurationMs
            )
            queue.addLast(alert)
            return AlertPostResult(true, alert = alert)
        }
    }

    fun getActiveAlerts(): List<ModToastAlert> {
        val now = timeProvider()
        synchronized(lock) {
            pruneExpiredLocked(now)
            return queue.toList()
        }
    }

    fun clear() {
        synchronized(lock) {
            queue.clear()
            modCallTimestamps.clear()
        }
    }

    private fun pruneExpiredLocked(nowMs: Long) {
        while (queue.isNotEmpty() && queue.first().expiresAtMs <= nowMs) {
            queue.removeFirst()
        }
        if (queue.isNotEmpty()) {
            val iter = queue.iterator()
            while (iter.hasNext()) {
                if (iter.next().expiresAtMs <= nowMs) {
                    iter.remove()
                }
            }
        }
    }

    private fun sanitizeAlertMessage(raw: String): String {
        val sb = StringBuilder(raw.length.coerceAtMost(maxMessageLength + 32))
        var prevSpace = false
        for (ch in raw) {
            val normalized = when {
                ch == '\r' || ch == '\n' || ch == '\t' -> ' '
                ch < ' ' || ch == '\u007F' -> continue
                ch.isWhitespace() -> ' '
                else -> ch
            }
            if (normalized == ' ') {
                if (!prevSpace && sb.isNotEmpty()) {
                    sb.append(' ')
                }
                prevSpace = true
            } else {
                sb.append(normalized)
                prevSpace = false
            }
        }
        return sb.toString().trim()
    }

    companion object {
        const val DEFAULT_MAX_MESSAGE_LENGTH = 200
        const val DEFAULT_MAX_QUEUE_SIZE = 5
        const val DEFAULT_ALERT_DURATION_MS = 3_500L
        const val DEFAULT_RATE_LIMIT_WINDOW_MS = 5_000L
        const val DEFAULT_MAX_ALERTS_PER_WINDOW = 3
    }
}
