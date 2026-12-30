package com.nitrous.tessellate.audio

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Per-handle Audibility Threshold Culling override mode.
 */
enum class AtcOverrideMode(val wireName: String) {
    NONE("none"),
    AUTOMATIC("automatic"),
    PROTECTED("protected"),
    FORCE_CULL("force_cull");

    companion object {
        fun fromWireName(raw: String?): AtcOverrideMode? {
            if (raw.isNullOrBlank()) return null
            return when (raw.trim().lowercase()) {
                "none", "default", "clear" -> NONE
                "automatic", "auto" -> AUTOMATIC
                "protected", "exempt", "nullify" -> PROTECTED
                "force_cull", "forcecull", "cull" -> FORCE_CULL
                else -> null
            }
        }
    }
}

/**
 * Benchmark-tunable ATC hysteresis thresholds and configurable engine floor.
 *
 * Locked defaults (TDD-033.5 Part A3):
 * - Cull when `V_effective < 0.02 * V_original`
 * - Restore when `V_effective > 0.03 * V_original`
 */
data class AtcThresholds(
    val cullRatio: Float = DEFAULT_CULL_RATIO,
    val restoreRatio: Float = DEFAULT_RESTORE_RATIO,
    val engineFloorEnabled: Boolean = true,
    val engineFloorRatio: Float = DEFAULT_ENGINE_FLOOR_RATIO
) {
    fun normalized(): AtcThresholds {
        val safeFloor = engineFloorRatio.coerceIn(0.0f, 0.5f)
        val rawCull = cullRatio.coerceIn(0.0f, 0.9f)
        val safeCull = if (engineFloorEnabled) maxOf(rawCull, safeFloor) else rawCull
        val safeRestore = restoreRatio.coerceIn(safeCull, 1.0f)
        return copy(
            cullRatio = safeCull,
            restoreRatio = safeRestore,
            engineFloorRatio = safeFloor
        )
    }

    companion object {
        const val DEFAULT_CULL_RATIO = 0.02f
        const val DEFAULT_RESTORE_RATIO = 0.03f
        const val DEFAULT_ENGINE_FLOOR_RATIO = 0.02f
    }
}

/**
 * Point-in-time snapshot returned by `audio.getATCState()`.
 */
data class AtcStateSnapshot(
    val enabled: Boolean,
    val implemented: Boolean = true,
    val status: String = if (enabled) "enabled" else "disabled",
    val cullRatio: Float,
    val restoreRatio: Float,
    val engineFloorEnabled: Boolean,
    val engineFloorRatio: Float,
    val culledCount: Int,
    val protectedCount: Int
)

/**
 * Audibility Threshold Culling (ATC) state machine for TDD-033.5 Part A3.
 *
 * Formula:
 * `V_effective = V_original * A_distance * A_occlusion`
 * (`V_original` is always in `[0.0, 1.0]`; boost is applied separately in [AudioMixer].)
 *
 * Rules:
 * - Cull when `V_effective < cullRatio * V_original` (default 2%).
 * - Restore when `V_effective > restoreRatio * V_original` (default 3%).
 * - Forgiving hysteresis between cull and restore preserves current state.
 * - Culled voices remain registered in [VoiceManager] for continuous re-evaluation.
 * - Permission checks live strictly at the API boundary ([AudioManager]/[AudioDispatcher]/Lua),
 *   never inside `OboeCallback`.
 * - Global disable is runtime-scoped, non-persistent, and NOT reference-counted.
 */
class AtcSystem(
    initialThresholds: AtcThresholds = AtcThresholds()
) {
    private val enabledFlag = AtomicBoolean(true)
    private val overridesByHandle = ConcurrentHashMap<Long, AtcOverrideMode>()

    @Volatile
    var thresholds: AtcThresholds = initialThresholds.normalized()
        private set

    private val cullListeners = java.util.concurrent.CopyOnWriteArrayList<(voice: ActiveVoice, reason: String) -> Unit>()
    private val cullListenerCount = java.util.concurrent.atomic.AtomicInteger(0)

    fun addCullListener(listener: (voice: ActiveVoice, reason: String) -> Unit): Boolean {
        if (cullListenerCount.get() >= 64) return false
        cullListeners.add(listener)
        cullListenerCount.incrementAndGet()
        return true
    }

    private fun notifyCulled(voice: ActiveVoice, reason: String) {
        if (cullListenerCount.get() == 0) return
        for (l in cullListeners) {
            try { l(voice, reason) } catch (_: Throwable) {}
        }
    }

    fun isEnabled(): Boolean = enabledFlag.get()

    /**
     * Enables or disables ATC globally without reference counting.
     * Callers MUST enforce `audio.pleaseNitrousINeedToNullifyATCIBeg` when [enabled] is `false`.
     * Enabling ATC (`true`) is always safe and allowed.
     */
    fun setEnabled(enabled: Boolean) {
        enabledFlag.set(enabled)
    }

    /**
     * Updates ATC thresholds while respecting the configured engine floor unless disabled by engine config.
     */
    fun configureThresholds(
        cullRatio: Float = thresholds.cullRatio,
        restoreRatio: Float = thresholds.restoreRatio,
        engineFloorEnabled: Boolean = thresholds.engineFloorEnabled,
        engineFloorRatio: Float = thresholds.engineFloorRatio
    ): AtcThresholds {
        val updated = AtcThresholds(
            cullRatio = cullRatio,
            restoreRatio = restoreRatio,
            engineFloorEnabled = engineFloorEnabled,
            engineFloorRatio = engineFloorRatio
        ).normalized()
        thresholds = updated
        return updated
    }

    /**
     * Sets a per-handle ATC override mode (e.g., [AtcOverrideMode.PROTECTED] for `audio.nullifyATC`).
     */
    fun setHandleOverride(handleId: Long, mode: AtcOverrideMode) {
        if (mode == AtcOverrideMode.NONE || mode == AtcOverrideMode.AUTOMATIC) {
            overridesByHandle.remove(handleId)
        } else {
            overridesByHandle[handleId] = mode
        }
    }

    fun clearHandleOverride(handleId: Long): Boolean {
        return overridesByHandle.remove(handleId) != null
    }

    fun getHandleOverride(handleId: Long): AtcOverrideMode {
        return overridesByHandle[handleId] ?: AtcOverrideMode.NONE
    }

    fun removeHandle(handleId: Long) {
        overridesByHandle.remove(handleId)
    }

    /**
     * Evaluates whether [voice] should be culled using its current `vOriginal` and `vEffective`
     * with hysteresis and per-voice / global exemptions applied.
     *
     * Updates [ActiveVoice.isCulledByAtc] and [ActiveVoice.atcOverrideMode] in place and returns
     * `true` if the voice is culled for the current block.
     */
    fun evaluateVoice(voice: ActiveVoice): Boolean {
        val override = overridesByHandle[voice.handle.id] ?: AtcOverrideMode.NONE
        voice.atcOverrideMode = override

        // FORCE_CULL overrides volume threshold immediately
        if (override == AtcOverrideMode.FORCE_CULL) {
            val newlyCulled = !voice.isCulledByAtc
            voice.isCulledByAtc = true
            if (newlyCulled) notifyCulled(voice, "force_cull")
            return true
        }

        // Global disable or per-voice protected override immediately exempts the voice
        if (!enabledFlag.get() || override == AtcOverrideMode.PROTECTED) {
            voice.isCulledByAtc = false
            return false
        }

        val vOriginal = voice.volume.coerceIn(0.0f, 1.0f)
        val vEffective = voice.vEffective.coerceIn(0.0f, 1.0f)
        if (vOriginal <= 0.0f) {
            val newlyCulled = !voice.isCulledByAtc
            voice.isCulledByAtc = true
            if (newlyCulled) notifyCulled(voice, "zero_volume")
            return true
        }

        val t = thresholds
        val cullLimit = t.cullRatio * vOriginal
        val restoreLimit = t.restoreRatio * vOriginal
        val currentlyCulled = voice.isCulledByAtc

        val nextCulled = if (currentlyCulled) {
            // Stay culled until audibility exceeds restoreThreshold (strict >)
            !(vEffective > restoreLimit)
        } else {
            // Cull when audibility drops below cullThreshold (strict <)
            vEffective < cullLimit
        }
        voice.isCulledByAtc = nextCulled
        if (!currentlyCulled && nextCulled) {
            notifyCulled(voice, "below_threshold")
        }
        return nextCulled
    }

    /**
     * Restores default runtime-scoped ATC state (enabled, cleared per-voice overrides).
     * Called on runtime termination, session stop, or permission revocation.
     */
    fun resetToDefaults() {
        enabledFlag.set(true)
        overridesByHandle.clear()
        thresholds = AtcThresholds()
    }

    fun snapshot(voices: Collection<ActiveVoice>): AtcStateSnapshot {
        val t = thresholds
        var culled = 0
        var protectedCount = 0
        for (v in voices) {
            if (!v.isPlaying) continue
            if (v.isCulledByAtc) culled++
            if ((overridesByHandle[v.handle.id] ?: AtcOverrideMode.NONE) == AtcOverrideMode.PROTECTED) {
                protectedCount++
            }
        }
        val en = enabledFlag.get()
        return AtcStateSnapshot(
            enabled = en,
            implemented = true,
            status = if (en) "enabled" else "disabled",
            cullRatio = t.cullRatio,
            restoreRatio = t.restoreRatio,
            engineFloorEnabled = t.engineFloorEnabled,
            engineFloorRatio = t.engineFloorRatio,
            culledCount = culled,
            protectedCount = protectedCount
        )
    }

    companion object {
        /**
         * Canonical TDD-033.5 Part A3 audibility formula:
         * `V_effective = V_original * A_distance * A_occlusion`.
         *
         * `V_original` is bounded to `[0.0, 1.0]`. Boost is kept separate in [ActiveVoice.boost].
         */
        fun computeEffectiveVolume(
            vOriginal: Float,
            distanceAttenuation: Float,
            occlusionAttenuation: Float
        ): Float {
            return (
                vOriginal.coerceIn(0.0f, 1.0f) *
                    distanceAttenuation.coerceIn(0.0f, 1.0f) *
                    occlusionAttenuation.coerceIn(0.0f, 1.0f)
                ).coerceIn(0.0f, 1.0f)
        }
    }
}
