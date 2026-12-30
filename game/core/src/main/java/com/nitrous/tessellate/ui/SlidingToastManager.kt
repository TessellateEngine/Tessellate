package com.nitrous.tessellate.ui

import com.nitrous.tessellate.api.ApiResult
import com.nitrous.tessellate.api.ApiResultCode
import com.nitrous.tessellate.api.QueryResult
import com.nitrous.tessellate.settings.ui.SettingsToast
import com.nitrous.tessellate.karmi.Moshi

/**
 * Icon source type accepted by Toasty modular control (TDD-035.2 §3.1).
 * Note: `MODEL` is accepted in the schema today; its renderer arrives once models exist.
 */
enum class ToastIconType(val wireName: String) {
    TEXTURE("texture"),
    BLOCK("block"),
    MODEL("model");

    companion object {
        fun fromWireName(raw: String?): ToastIconType? {
            val clean = raw?.trim()?.lowercase() ?: return null
            return entries.firstOrNull { it.wireName == clean }
        }
    }
}

/**
 * Optional icon descriptor attached to a toast.
 */
data class ToastIconSpec(
    val type: ToastIconType,
    val ref: String,
    val isModelPending: Boolean = (type == ToastIconType.MODEL)
)

/**
 * Optional tap action attached to a toast. Absent means dismiss-only by default.
 */
data class ToastActionSpec(
    val label: String,
    val actionId: String? = null,
    val onInvoke: (() -> Unit)? = null
)

/**
 * Priority-ordered category styling for the Toasty framework (TDD-035e §7 + TDD-035.2 §3.3).
 * Strict overflow hierarchy: `achievement` > `warning` > `recipe` > `info`.
 */
enum class ToastKind(val label: String, val wireName: String, val priority: Int) {
    INFO("Info", "info", 0),
    SETTINGS("Settings", "settings", 1),
    RECIPE_UNLOCK("Recipe Unlocked", "recipe", 2),
    WARNING("Warning", "warning", 3),
    ACHIEVEMENT("Achievement", "achievement", 4);

    companion object {
        fun fromWireName(raw: String?): ToastKind? {
            val clean = raw?.trim()?.lowercase() ?: return null
            return when (clean) {
                "achievement" -> ACHIEVEMENT
                "warning" -> WARNING
                "recipe", "recipe_unlock" -> RECIPE_UNLOCK
                "settings" -> SETTINGS
                "info" -> INFO
                else -> null
            }
        }
    }
}

/**
 * Single toast payload inside [SlidingToastManager]'s bounded priority-aware queue.
 */
data class ToastMessage(
    val id: Long,
    val title: String,
    val body: String,
    val kind: ToastKind = ToastKind.INFO,
    val durationMs: Long = DEFAULT_DURATION_MS,
    val enqueuedAtMs: Long = 0L,
    val sticky: Boolean = false,
    val icon: ToastIconSpec? = null,
    val action: ToastActionSpec? = null,
    val ownerModId: String = "tessellate"
) {
    val handle: Long get() = id

    fun announcementText(): String = if (body.isBlank()) title else "$title. $body"

    fun toInfo(isActive: Boolean): ToastInfo = ToastInfo(
        handle = id,
        title = title,
        body = body,
        category = kind.wireName,
        priority = kind.priority,
        durationMs = durationMs,
        sticky = sticky,
        ownerModId = ownerModId,
        isActive = isActive,
        iconType = icon?.type?.wireName,
        iconRef = icon?.ref,
        modelPending = icon?.isModelPending ?: false,
        actionLabel = action?.label
    )

    companion object {
        const val DEFAULT_DURATION_MS = 3500L
    }
}

/**
 * Read-only introspection DTO returned by `ui.toast.getQueue()` (TDD-035.2 §3.4).
 */
data class ToastInfo(
    val handle: Long,
    val title: String,
    val body: String,
    val category: String,
    val priority: Int,
    val durationMs: Long,
    val sticky: Boolean,
    val ownerModId: String,
    val isActive: Boolean,
    val iconType: String? = null,
    val iconRef: String? = null,
    val modelPending: Boolean = false,
    val actionLabel: String? = null
)

/**
 * Thread-safe, bounded MC-style sliding toast queue (TDD-035e §7 + TDD-035.2 §3).
 *
 * Guarantees:
 * - Bounded queue (NHPHP) with **category-aware overflow**: drop lowest-category oldest first;
 *   within the same category, drop oldest (`achievement` > `warning` > `recipe` > `info`).
 * - Background workers enqueue safely; main thread drains via [drainAndTick].
 * - Supports modular icons (`texture`, `block`, `model`-pending), `sticky: true` manual-dismiss,
 *   optional tap actions, and bounded queue introspection via [getQueue].
 * - **Swipe right** dismisses the active toast **AND clears all pending toasts**.
 * - Tap-dismiss advances to the next queued toast without clearing backlog.
 * - Active/queued toasts survive settings-screen close; [onAppPauseOrRecreate] clears queued toasts.
 * - Ephemeral (no persistence across app restart).
 */
class SlidingToastManager(
    val maxQueueSize: Int = DEFAULT_MAX_QUEUE_SIZE,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onAnnounce: ((String) -> Unit)? = null,
    private val onActiveChanged: ((ToastMessage?) -> Unit)? = null
) {
    private val lock = Any()
    private val capacity: Int = maxQueueSize.coerceAtLeast(1)
    private val pending = ArrayList<ToastMessage>(capacity)
    private var nextId: Long = 1L

    private val mapAdapter = Moshi.Builder().build().adapter(Map::class.java)

    @Volatile
    var activeToast: ToastMessage? = null
        private set

    private var activeStartedAtMs: Long = 0L

    val pendingCount: Int
        get() = synchronized(lock) { pending.size }

    val droppedCount: Long
        get() = synchronized(lock) { droppedTotal }

    @Volatile
    var defaultDurationMs: Long = ToastMessage.DEFAULT_DURATION_MS
        set(value) {
            field = value.coerceIn(1_500L, 10_000L)
        }

    private var droppedTotal: Long = 0L

    /**
     * Thread-safe enqueue callable from any worker thread.
     * Enforces category-aware overflow when bounded capacity is reached:
     * drops the oldest entry from the lowest-priority category first.
     */
    fun enqueue(
        title: String,
        body: String,
        kind: ToastKind = ToastKind.INFO,
        durationMs: Long = defaultDurationMs,
        sticky: Boolean = false,
        icon: ToastIconSpec? = null,
        action: ToastActionSpec? = null,
        ownerModId: String = "tessellate"
    ): ToastMessage {
        val now = clockMs()
        val msg = synchronized(lock) {
            val created = ToastMessage(
                id = nextId++,
                title = title,
                body = body,
                kind = kind,
                durationMs = durationMs.coerceAtLeast(250L),
                enqueuedAtMs = now,
                sticky = sticky,
                icon = icon,
                action = action,
                ownerModId = ownerModId
            )
            if (pending.size >= capacity) {
                // Find lowest-priority oldest entry in pending queue
                var victimIdx = 0
                var victim = pending[0]
                for (i in 1 until pending.size) {
                    val candidate = pending[i]
                    if (candidate.kind.priority < victim.kind.priority ||
                        (candidate.kind.priority == victim.kind.priority && candidate.id < victim.id)
                    ) {
                        victim = candidate
                        victimIdx = i
                    }
                }
                if (created.kind.priority < victim.kind.priority) {
                    // Incoming toast is strictly lower priority than everything queued -> drop incoming
                    droppedTotal++
                    return@synchronized created
                }
                pending.removeAt(victimIdx)
                droppedTotal++
            }
            pending.add(created)
            created
        }
        return msg
    }

    /**
     * Mod-facing `ui.toast.show(toastJson)` backend (TDD-035.2 §3.2).
     * Returns `(ApiResult, handle)` where `handle` is `null` if rejected.
     */
    fun enqueueFromJson(
        toastJson: String,
        ownerModId: String,
        hasToastCapability: () -> Boolean,
        onActionInvoked: ((String) -> Unit)? = null
    ): Pair<ApiResult, Long?> {
        if (!hasToastCapability()) {
            return ApiResult.of(ApiResultCode.NO_PERMISSION, "Capability 'ui.toast' required.") to null
        }
        val parsed = try {
            @Suppress("UNCHECKED_CAST")
            mapAdapter.fromJson(toastJson) as? Map<String, Any?>
        } catch (t: Throwable) {
            return ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "Malformed toast JSON: ${t.message}") to null
        } ?: return ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "Toast JSON must be an object.") to null

        val title = (parsed["title"] as? String)?.trim().orEmpty()
        val body = (parsed["body"] as? String)?.trim().orEmpty()
        if (title.isEmpty() && body.isEmpty()) {
            return ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "Toast requires a non-blank 'title' or 'body'.") to null
        }

        val rawCategory = (parsed["category"] as? String) ?: (parsed["priority"] as? String)
        val kind = if (rawCategory.isNullOrBlank()) {
            ToastKind.INFO // Mod toasts default to info (TDD-035.2 §3.3)
        } else {
            ToastKind.fromWireName(rawCategory)
                ?: return ApiResult.of(
                    ApiResultCode.INVALID_ARGUMENT,
                    "Unknown toast category '$rawCategory'. Expected achievement, warning, recipe, or info."
                ) to null
        }

        val sticky = (parsed["sticky"] as? Boolean) ?: false
        val durationMs = when (val rawDur = parsed["duration"]) {
            null -> defaultDurationMs
            is Number -> {
                val d = rawDur.toLong()
                if (d < 250L && !sticky) {
                    return ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "Toast duration must be >= 250ms.") to null
                }
                d.coerceAtLeast(250L)
            }
            else -> return ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "Toast 'duration' must be a number in ms.") to null
        }

        val icon = when (val rawIcon = parsed["icon"]) {
            null -> null
            is Map<*, *> -> {
                val rawType = rawIcon["type"] as? String
                val iconType = ToastIconType.fromWireName(rawType)
                    ?: return ApiResult.of(
                        ApiResultCode.INVALID_ARGUMENT,
                        "Unknown icon type '$rawType'. Expected texture, block, or model."
                    ) to null
                val ref = ((rawIcon["ref"] ?: rawIcon["id"] ?: rawIcon["path"]) as? String)?.trim().orEmpty()
                if (ref.isEmpty()) {
                    return ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "Toast icon requires a non-blank 'ref'/'id'/'path'.") to null
                }
                ToastIconSpec(type = iconType, ref = ref, isModelPending = iconType == ToastIconType.MODEL)
            }
            else -> return ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "Toast 'icon' must be an object.") to null
        }

        val action = when (val rawAction = parsed["action"]) {
            null -> null
            is Map<*, *> -> {
                val label = (rawAction["label"] as? String)?.trim().orEmpty()
                if (label.isEmpty()) {
                    return ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "Toast action requires a non-blank 'label'.") to null
                }
                val actionId = (rawAction["id"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
                ToastActionSpec(
                    label = label,
                    actionId = actionId,
                    onInvoke = if (actionId != null && onActionInvoked != null) {
                        { onActionInvoked(actionId) }
                    } else null
                )
            }
            else -> return ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "Toast 'action' must be an object.") to null
        }

        val msg = enqueue(
            title = title,
            body = body,
            kind = kind,
            durationMs = durationMs,
            sticky = sticky,
            icon = icon,
            action = action,
            ownerModId = ownerModId
        )
        return ApiResult.OK to msg.handle
    }

    /**
     * Dismisses a single toast by handle (active or pending) (TDD-035.2 §3.2).
     */
    fun dismiss(handle: Long): ApiResult {
        if (handle <= 0L) {
            return ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "Invalid toast handle '$handle'.")
        }
        var found = false
        var activeCleared = false
        synchronized(lock) {
            if (activeToast?.id == handle) {
                activeToast = null
                activeStartedAtMs = 0L
                found = true
                activeCleared = true
            } else {
                val idx = pending.indexOfFirst { it.id == handle }
                if (idx >= 0) {
                    pending.removeAt(idx)
                    found = true
                }
            }
        }
        if (activeCleared) {
            drainAndTick()
        }
        return if (found) ApiResult.OK else ApiResult.of(ApiResultCode.INVALID_ARGUMENT, "Toast handle '$handle' not found.")
    }

    /**
     * Dismisses active and all pending toasts (`ui.toast.dismissAll()`).
     */
    fun dismissAll(): ApiResult {
        swipeRightDismissAndClearBacklog()
        return ApiResult.OK
    }

    /**
     * Returns bounded active + pending toast snapshot (`ui.toast.getQueue()`, TDD-035.2 §3.4).
     */
    fun getQueue(): QueryResult<List<ToastInfo>> = synchronized(lock) {
        val out = ArrayList<ToastInfo>(pending.size + 1)
        activeToast?.let { out.add(it.toInfo(isActive = true)) }
        for (item in pending) {
            out.add(item.toInfo(isActive = false))
        }
        QueryResult.ok(out)
    }

    /**
     * Convenience bridge wrapping existing [SettingsToast] values without altering their exact text.
     */
    fun enqueueSettingsToast(toast: SettingsToast): ToastMessage = enqueue(
        title = toast.title,
        body = toast.body,
        kind = ToastKind.SETTINGS,
        durationMs = toast.durationMs
    )

    /**
     * Main-thread drain & auto-timeout tick.
     * Promotes the next queued toast when idle or after a non-sticky active toast expires.
     */
    fun drainAndTick(nowMs: Long = clockMs()): ToastMessage? {
        var toAnnounce: ToastMessage? = null
        var changed = false
        val currentActive = synchronized(lock) {
            val cur = activeToast
            if (cur != null && !cur.sticky && (nowMs - activeStartedAtMs) >= cur.durationMs) {
                activeToast = null
                changed = true
            }
            if (activeToast == null && pending.isNotEmpty()) {
                val next = pending.removeAt(0)
                activeToast = next
                activeStartedAtMs = nowMs
                toAnnounce = next
                changed = true
            }
            activeToast
        }
        if (changed) {
            onActiveChanged?.invoke(currentActive)
        }
        if (toAnnounce != null) {
            onAnnounce?.invoke(toAnnounce!!.announcementText())
        }
        return currentActive
    }

    /**
     * Swipe-right gesture: dismisses active toast AND clears all pending queued toasts (TDD-035e §7).
     */
    fun swipeRightDismissAndClearBacklog(): Int {
        val cleared = synchronized(lock) {
            val count = pending.size
            pending.clear()
            activeToast = null
            activeStartedAtMs = 0L
            count
        }
        onActiveChanged?.invoke(null)
        return cleared
    }

    /**
     * Accessible non-swipe alternative: dismisses only the active toast and lets the next toast drain.
     */
    fun tapDismiss(nowMs: Long = clockMs()): ToastMessage? {
        val cur = activeToast
        cur?.action?.onInvoke?.invoke()
        synchronized(lock) {
            activeToast = null
            activeStartedAtMs = 0L
        }
        return drainAndTick(nowMs)
    }

    /**
     * Ephemeral lifecycle rule (TDD-035e §7 / TDD-035.2 §3.5): clears queued toasts on app pause / recreate.
     * Does NOT fire when simply closing the settings screen.
     */
    fun onAppPauseOrRecreate() {
        synchronized(lock) {
            pending.clear()
            activeToast = null
            activeStartedAtMs = 0L
        }
        onActiveChanged?.invoke(null)
    }

    /**
     * Snapshot of pending queued items (cold-path diagnostic/testing helper).
     */
    fun peekPending(): List<ToastMessage> = synchronized(lock) {
        pending.toList()
    }

    companion object {
        const val DEFAULT_MAX_QUEUE_SIZE = 16
    }
}
