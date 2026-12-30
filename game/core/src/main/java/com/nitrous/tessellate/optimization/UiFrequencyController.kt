package com.nitrous.tessellate.optimization

/**
 * TDD-034b Section 1.2 — Exordium-style UI element frequency classification.
 */
enum class UiElementClass {
    STATIC,        // Cached geometry; rebuilt on ANY state change (never keyed solely on unchanged text)
    SLOW_CHANGING, // Low-frequency rebuild driven by decoupled HUD frequency setting
    DYNAMIC        // Animated / world-dependent; ALWAYS rebuilt every frame
}

data class UiFrequencyStats(
    val uiTickCount: Long,
    val worldTickCount: Long,
    val totalRebuilds: Long,
    val totalCacheHits: Long
)

/**
 * Decouples UI tick rate and HUD rebuild frequency from world tick rate / world FPS.
 * Gated OFF by default until 034a/034b benchmark confirmation passes.
 */
class UiFrequencyController(
    var enabled: Boolean = false,
    hudFrequencyHz: Int = DEFAULT_HUD_FREQUENCY_HZ
) {
    private class SlotEntry(
        val elementClass: UiElementClass,
        var stateToken: Any?,
        var hasBuiltOnce: Boolean,
        var lastBuildTimeMs: Long
    )

    private val slots = HashMap<String, SlotEntry>()
    private var uiAccumulatorMs: Double = 0.0

    var hudFrequencyHz: Int = hudFrequencyHz.coerceIn(MIN_HUD_FREQUENCY_HZ, MAX_HUD_FREQUENCY_HZ)
        set(value) {
            field = value.coerceIn(MIN_HUD_FREQUENCY_HZ, MAX_HUD_FREQUENCY_HZ)
        }

    val hudRebuildIntervalMs: Long
        get() = (1000.0 / hudFrequencyHz.toDouble()).toLong().coerceAtLeast(1L)

    var uiTickCount: Long = 0L
        private set
    var worldTickCount: Long = 0L
        private set
    var totalRebuilds: Long = 0L
        private set
    var totalCacheHits: Long = 0L
        private set

    fun recordWorldTick() {
        worldTickCount++
    }

    /**
     * Advances the independent UI tick accumulator without coupling to world ticks.
     * Returns the number of UI ticks fired during this elapsed time slice.
     */
    fun advanceUiClock(deltaMs: Double): Int {
        if (deltaMs <= 0.0) return 0
        val stepMs = 1000.0 / hudFrequencyHz.toDouble()
        uiAccumulatorMs += deltaMs
        var fired = 0
        while (uiAccumulatorMs >= stepMs) {
            uiAccumulatorMs -= stepMs
            uiTickCount++
            fired++
        }
        return fired
    }

    /**
     * Determines whether a UI element must rebuild on this frame.
     * - [UiElementClass.DYNAMIC]: ALWAYS returns `true` (prevents stale dynamic UI).
     * - [UiElementClass.STATIC]: rebuilds on ANY [stateToken] change.
     * - [UiElementClass.SLOW_CHANGING]: rebuilds on [stateToken] change OR interval expiry.
     */
    fun shouldRebuild(
        slotKey: String,
        elementClass: UiElementClass,
        stateToken: Any?,
        nowMs: Long
    ): Boolean {
        if (!enabled || elementClass == UiElementClass.DYNAMIC) {
            totalRebuilds++
            return true
        }
        val existing = slots[slotKey]
        if (existing == null || !existing.hasBuiltOnce || existing.elementClass != elementClass) {
            slots[slotKey] = SlotEntry(
                elementClass = elementClass,
                stateToken = stateToken,
                hasBuiltOnce = true,
                lastBuildTimeMs = nowMs
            )
            totalRebuilds++
            return true
        }

        // Static and slow elements ALWAYS rebuild when underlying state changes
        if (existing.stateToken != stateToken) {
            existing.stateToken = stateToken
            existing.lastBuildTimeMs = nowMs
            totalRebuilds++
            return true
        }

        if (elementClass == UiElementClass.SLOW_CHANGING &&
            (nowMs - existing.lastBuildTimeMs) >= hudRebuildIntervalMs
        ) {
            existing.lastBuildTimeMs = nowMs
            totalRebuilds++
            return true
        }

        totalCacheHits++
        return false
    }

    fun invalidateAll() {
        for (entry in slots.values) {
            entry.hasBuiltOnce = false
        }
    }

    fun clear() {
        slots.clear()
        uiAccumulatorMs = 0.0
        uiTickCount = 0L
        worldTickCount = 0L
        totalRebuilds = 0L
        totalCacheHits = 0L
    }

    fun stats(): UiFrequencyStats = UiFrequencyStats(
        uiTickCount = uiTickCount,
        worldTickCount = worldTickCount,
        totalRebuilds = totalRebuilds,
        totalCacheHits = totalCacheHits
    )

    // --- TDD-035.5b §6: Dual UI (HUD) & GUI (inventory/menus) draw-only Hz throttling ---
    @Volatile
    var uiFrequencyHz: Int = DEFAULT_UI_GUI_HZ
        set(value) {
            field = if (value in VALID_UI_GUI_FREQUENCIES) value else DEFAULT_UI_GUI_HZ
        }

    @Volatile
    var guiFrequencyHz: Int = DEFAULT_UI_GUI_HZ
        set(value) {
            field = if (value in VALID_UI_GUI_FREQUENCIES) value else DEFAULT_UI_GUI_HZ
        }

    private var lastUiDrawMs: Long = Long.MIN_VALUE
    private var lastGuiDrawMs: Long = Long.MIN_VALUE

    @Volatile
    var guiRebuildPending: Boolean = false
        private set

    @Volatile
    var uiDrawCount: Long = 0L
        private set
    @Volatile
    var uiSkipCount: Long = 0L
        private set
    @Volatile
    var guiDrawCount: Long = 0L
        private set
    @Volatile
    var guiSkipCount: Long = 0L
        private set

    /**
     * Marks a menu open/close transition so the next GUI draw executes immediately
     * (never stuck on a stale frame under low GUI Hz).
     */
    fun markGuiTransition() {
        guiRebuildPending = true
        lastGuiDrawMs = Long.MIN_VALUE
        lastUiDrawMs = Long.MIN_VALUE
    }

    fun confirmGuiBuilt() {
        guiRebuildPending = false
    }

    /**
     * Draw-only throttle for HUD (UI). Logical tick/input always runs at max rate.
     * `0` (Unlimited) always returns `true` on the existing frame schedule (no busy loop).
     */
    fun shouldDrawUi(nowMs: Long): Boolean {
        val hz = uiFrequencyHz
        if (hz == 0) {
            uiDrawCount++
            lastUiDrawMs = nowMs
            return true
        }
        val minIntervalMs = (1000.0 / hz.toDouble()).toLong().coerceAtLeast(1L)
        if (lastUiDrawMs == Long.MIN_VALUE || (nowMs - lastUiDrawMs) >= minIntervalMs) {
            lastUiDrawMs = nowMs
            uiDrawCount++
            return true
        }
        uiSkipCount++
        return false
    }

    /**
     * Draw-only throttle for inventory/menus (GUI). Always draws immediately if
     * [guiRebuildPending] is set from a menu open/close transition.
     */
    fun shouldDrawGui(nowMs: Long): Boolean {
        val hz = guiFrequencyHz
        if (guiRebuildPending || hz == 0) {
            lastGuiDrawMs = nowMs
            guiDrawCount++
            return true
        }
        val minIntervalMs = (1000.0 / hz.toDouble()).toLong().coerceAtLeast(1L)
        if (lastGuiDrawMs == Long.MIN_VALUE || (nowMs - lastGuiDrawMs) >= minIntervalMs) {
            lastGuiDrawMs = nowMs
            guiDrawCount++
            return true
        }
        guiSkipCount++
        return false
    }

    fun diagnosticsSnapshot(): com.nitrous.tessellate.telemetry.UiFrequencyDiagnosticsSnapshot =
        com.nitrous.tessellate.telemetry.UiFrequencyDiagnosticsSnapshot(
            uiTargetHz = uiFrequencyHz,
            guiTargetHz = guiFrequencyHz,
            uiDraws = uiDrawCount,
            guiDraws = guiDrawCount,
            uiSkips = uiSkipCount,
            guiSkips = guiSkipCount,
            totalRebuilds = totalRebuilds,
            totalCacheHits = totalCacheHits,
            guiRebuildPending = guiRebuildPending
        )

    companion object {
        const val MIN_HUD_FREQUENCY_HZ = 5
        const val MAX_HUD_FREQUENCY_HZ = 60
        const val DEFAULT_HUD_FREQUENCY_HZ = 20
        const val DEFAULT_UI_GUI_HZ = 60
        val VALID_HUD_FREQUENCIES = listOf(10, 15, 20, 30, 60)
        val VALID_UI_GUI_FREQUENCIES = listOf(20, 30, 60, 0) // 0 = Unlimited
    }
}
