package com.nitrous.tessellate.telemetry

import android.os.Debug
import com.nitrous.tessellate.optimization.GcCountProvider

/**
 * Android implementation of [GcCountProvider] reading ART runtime stats without referencing
 * unavailable `java.lang.management.*` classes. Safely falls back to `-1L` (`"unavailable"`)
 * when ART stats are absent or restricted.
 */
object AndroidGcCountProvider : GcCountProvider {
    override fun readGcCount(): Long = try {
        val raw = Debug.getRuntimeStat("art.gc.gc-count")
        raw?.trim()?.toLongOrNull()?.takeIf { it >= 0L } ?: -1L
    } catch (_: Throwable) {
        -1L
    }
}
