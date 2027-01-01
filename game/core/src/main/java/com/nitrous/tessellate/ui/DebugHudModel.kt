package com.nitrous.tessellate.ui

import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs

/**
 * Column assignment for the F3-style line-oriented Debug HUD (TDD-035.5b §5).
 */
enum class HudColumn {
    LEFT,
    RIGHT
}

/**
 * Refresh cadence class separating simulation-tick data (20 Hz) from frame data (UI Hz).
 */
enum class HudRefreshCadence {
    TICK_20HZ,
    FRAME_UI_HZ
}

enum class HudLinePlacement {
    BEFORE,
    AFTER,
    SLOT
}

/**
 * A single rendered line on the F3-style HUD. Bare values and compound lines (e.g. `T:0 M:0`)
 * are first-class — no rigid key:value requirement.
 */
data class HudLine(
    val id: String,
    val text: String,
    val column: HudColumn,
    val colorArgb: Int = DEFAULT_TEXT_COLOR,
    val cadence: HudRefreshCadence = HudRefreshCadence.TICK_20HZ,
    val isPixelLabel: Boolean = false,
    val isInteractive: Boolean = false,
    val onInteract: (() -> Unit)? = null
) {
    companion object {
        const val DEFAULT_TEXT_COLOR: Int = 0xFFFFFFFF.toInt()
        const val LABEL_COLOR: Int = 0xFFD8DEE9.toInt()
        const val FPS_GOOD_COLOR: Int = 0xFF55FF7F.toInt()   // >= 55 FPS
        const val FPS_WARN_COLOR: Int = 0xFFFFD84D.toInt()   // 30..54 FPS
        const val FPS_BAD_COLOR: Int = 0xFFFF5555.toInt()    // < 30 FPS

        fun colorForFps(fps: Int): Int = when {
            fps >= 55 -> FPS_GOOD_COLOR
            fps >= 30 -> FPS_WARN_COLOR
            else -> FPS_BAD_COLOR
        }
    }
}

/**
 * Registered mod or engine HUD line provider (BetterF3-style).
 */
data class DebugHudLineProvider(
    val providerId: String,
    val ownerModId: String,
    val column: HudColumn = HudColumn.LEFT,
    val placement: HudLinePlacement = HudLinePlacement.AFTER,
    val anchorLineId: String? = null,
    val slotIndex: Int = Int.MAX_VALUE,
    val cadence: HudRefreshCadence = HudRefreshCadence.TICK_20HZ,
    val linesSupplier: () -> List<String>
)

/**
 * Bounded registry enforcing provider count, per-provider line count, total line count,
 * and per-line output length so modded HUDs cannot create unbounded work (TDD-035.5b §5).
 */
class DebugHudLineRegistry(
    val maxProviders: Int = MAX_PROVIDERS,
    val maxLinesPerProvider: Int = MAX_LINES_PER_PROVIDER,
    val maxTotalLines: Int = MAX_TOTAL_LINES,
    val maxLineLength: Int = MAX_LINE_LENGTH
) {
    private val providers = CopyOnWriteArrayList<DebugHudLineProvider>()
    private val removedLineIds = CopyOnWriteArrayList<String>()

    val providerCount: Int get() = providers.size

    fun registerProvider(provider: DebugHudLineProvider): Boolean {
        val cleanId = provider.providerId.trim()
        if (cleanId.isEmpty()) return false
        providers.removeAll { it.providerId == cleanId && it.ownerModId == provider.ownerModId }
        if (providers.size >= maxProviders) return false
        providers.add(provider.copy(providerId = cleanId))
        return true
    }

    fun unregisterProvider(providerId: String, ownerModId: String): Boolean {
        return providers.removeAll { it.providerId == providerId && it.ownerModId == ownerModId }
    }

    fun unregisterMod(modId: String) {
        providers.removeAll { it.ownerModId == modId }
    }

    fun hideVanillaLine(lineId: String) {
        if (lineId.isNotBlank() && !removedLineIds.contains(lineId)) {
            removedLineIds.add(lineId)
        }
    }

    fun restoreVanillaLine(lineId: String) {
        removedLineIds.remove(lineId)
    }

    fun clear() {
        providers.clear()
        removedLineIds.clear()
    }

    /**
     * Composes base lines with registered mod providers in deterministic order, enforcing
     * [maxLinesPerProvider], [maxTotalLines], and [maxLineLength].
     */
    fun composeColumn(
        column: HudColumn,
        baseLines: List<HudLine>,
        out: MutableList<HudLine>
    ) {
        out.clear()
        for (line in baseLines) {
            if (line.column == column && !removedLineIds.contains(line.id)) {
                if (out.size >= maxTotalLines) return
                out.add(clampLineLength(line))
            }
        }

        for (i in 0 until providers.size) {
            val provider = providers[i]
            if (provider.column != column) continue
            val supplied = try {
                provider.linesSupplier()
            } catch (_: Throwable) {
                continue
            }
            val limit = minOf(supplied.size, maxLinesPerProvider)
            if (limit <= 0) continue

            val built = ArrayList<HudLine>(limit)
            for (li in 0 until limit) {
                val raw = supplied[li]
                val safeText = if (raw.length > maxLineLength) raw.substring(0, maxLineLength) else raw
                built.add(
                    HudLine(
                        id = "${provider.ownerModId}:${provider.providerId}:$li",
                        text = safeText,
                        column = column,
                        colorArgb = HudLine.DEFAULT_TEXT_COLOR,
                        cadence = provider.cadence
                    )
                )
            }

            when (provider.placement) {
                HudLinePlacement.BEFORE -> {
                    val idx = provider.anchorLineId?.let { id -> out.indexOfFirst { it.id == id } } ?: -1
                    val insertAt = if (idx >= 0) idx else 0
                    for (b in built.size - 1 downTo 0) {
                        if (out.size >= maxTotalLines) break
                        out.add(insertAt.coerceIn(0, out.size), built[b])
                    }
                }
                HudLinePlacement.AFTER -> {
                    val idx = provider.anchorLineId?.let { id -> out.indexOfFirst { it.id == id } } ?: -1
                    var insertAt = if (idx >= 0) idx + 1 else out.size
                    for (b in 0 until built.size) {
                        if (out.size >= maxTotalLines) break
                        out.add(insertAt.coerceIn(0, out.size), built[b])
                        insertAt++
                    }
                }
                HudLinePlacement.SLOT -> {
                    var insertAt = provider.slotIndex.coerceIn(0, out.size)
                    for (b in 0 until built.size) {
                        if (out.size >= maxTotalLines) break
                        out.add(insertAt.coerceIn(0, out.size), built[b])
                        insertAt++
                    }
                }
            }
        }
    }

    private fun clampLineLength(line: HudLine): HudLine {
        return if (line.text.length > maxLineLength) {
            line.copy(text = line.text.substring(0, maxLineLength))
        } else {
            line
        }
    }

    companion object {
        const val MAX_PROVIDERS: Int = 16
        const val MAX_LINES_PER_PROVIDER: Int = 8
        const val MAX_TOTAL_LINES: Int = 64
        const val MAX_LINE_LENGTH: Int = 128
    }
}

/**
 * Re-formats HUD numeric strings ONLY when the underlying value actually changes,
 * and truncates extreme world coordinates (e.g. 4-quadrillion scale) compactly (TDD-035.5b §5).
 */
class NumberFormatCache {
    private val sb = StringBuilder(64)

    private var lastFps: Int = Int.MIN_VALUE
    private var lastFrameMsTenths: Int = Int.MIN_VALUE
    var fpsText: String = "FPS: 60 (16.6 ms)"
        private set

    private var lastTps: Int = Int.MIN_VALUE
    var tpsText: String = "TPS: 20"
        private set

    private var lastPxBits: Long = Long.MIN_VALUE
    private var lastPyBits: Long = Long.MIN_VALUE
    private var lastPzBits: Long = Long.MIN_VALUE
    var positionText: String = "XYZ: 0.0 / 0.0 / 0.0"
        private set

    private var lastYawTenths: Int = Int.MIN_VALUE
    private var lastPitchTenths: Int = Int.MIN_VALUE
    var facingText: String = "Facing: 0.0 / 0.0"
        private set

    var formatRebuilds: Long = 0L
        private set
    var cacheHits: Long = 0L
        private set

    fun updateFps(fps: Int, frameMs: Float): String {
        val msTenths = kotlin.math.round(frameMs * 10f).toInt()
        if (fps == lastFps && msTenths == lastFrameMsTenths) {
            cacheHits++
            return fpsText
        }
        lastFps = fps
        lastFrameMsTenths = msTenths
        formatRebuilds++
        sb.setLength(0)
        sb.append("FPS: ").append(fps).append(" (")
        appendTenths(sb, msTenths.toLong())
        sb.append(" ms)")
        fpsText = sb.toString()
        return fpsText
    }

    fun updateTps(tps: Int): String {
        if (tps == lastTps) {
            cacheHits++
            return tpsText
        }
        lastTps = tps
        formatRebuilds++
        sb.setLength(0)
        sb.append("TPS: ").append(tps)
        tpsText = sb.toString()
        return tpsText
    }

    fun updatePosition(x: Double, y: Double, z: Double): String {
        val xb = x.toRawBits()
        val yb = y.toRawBits()
        val zb = z.toRawBits()
        if (xb == lastPxBits && yb == lastPyBits && zb == lastPzBits) {
            cacheHits++
            return positionText
        }
        lastPxBits = xb
        lastPyBits = yb
        lastPzBits = zb
        formatRebuilds++
        sb.setLength(0)
        sb.append("XYZ: ")
        appendCompactCoord(sb, x)
        sb.append(" / ")
        appendCompactCoord(sb, y)
        sb.append(" / ")
        appendCompactCoord(sb, z)
        positionText = sb.toString()
        return positionText
    }

    fun updateFacing(yaw: Float, pitch: Float): String {
        val yt = kotlin.math.round(yaw * 10f).toInt()
        val pt = kotlin.math.round(pitch * 10f).toInt()
        if (yt == lastYawTenths && pt == lastPitchTenths) {
            cacheHits++
            return facingText
        }
        lastYawTenths = yt
        lastPitchTenths = pt
        formatRebuilds++
        sb.setLength(0)
        sb.append("Facing: ")
        appendTenths(sb, yt.toLong())
        sb.append(" / ")
        appendTenths(sb, pt.toLong())
        facingText = sb.toString()
        return facingText
    }

    companion object {
        private const val THOUSAND = 1e3
        private const val MILLION = 1e6
        private const val BILLION = 1e9
        private const val TRILLION = 1e12
        private const val QUADRILLION = 1e15

        /**
         * Formats normal coordinates with 1 decimal place and truncates huge coordinates
         * (including 4-quadrillion scale) into compact suffixed strings.
         */
        fun appendCompactCoord(sb: StringBuilder, value: Double) {
            if (!value.isFinite()) {
                sb.append("0.0")
                return
            }
            val absVal = abs(value)
            if (value < 0.0 && absVal >= 0.05) sb.append('-')
            when {
                absVal >= QUADRILLION -> {
                    appendScaled2(sb, absVal / QUADRILLION)
                    sb.append('Q')
                }
                absVal >= TRILLION -> {
                    appendScaled2(sb, absVal / TRILLION)
                    sb.append('T')
                }
                absVal >= BILLION -> {
                    appendScaled2(sb, absVal / BILLION)
                    sb.append('B')
                }
                absVal >= MILLION -> {
                    appendScaled2(sb, absVal / MILLION)
                    sb.append('M')
                }
                absVal >= THOUSAND * 100.0 -> {
                    appendScaled1(sb, absVal / THOUSAND)
                    sb.append('K')
                }
                else -> appendTenths(sb, kotlin.math.round(absVal * 10.0).toLong())
            }
        }

        fun formatCompactCoord(value: Double): String {
            val s = StringBuilder(24)
            appendCompactCoord(s, value)
            return s.toString()
        }

        private fun appendTenths(sb: StringBuilder, scaled: Long) {
            val v = if (scaled < 0L) {
                sb.append('-')
                -scaled
            } else {
                scaled
            }
            sb.append(v / 10L).append('.').append((v % 10L).toInt())
        }

        private fun appendScaled1(sb: StringBuilder, v: Double) {
            val scaled = kotlin.math.round(v * 10.0).toLong()
            sb.append(scaled / 10L).append('.').append((scaled % 10L).toInt())
        }

        private fun appendScaled2(sb: StringBuilder, v: Double) {
            val scaled = kotlin.math.round(v * 100.0).toLong()
            sb.append(scaled / 100L).append('.')
            val frac = (scaled % 100L).toInt()
            if (frac < 10) sb.append('0')
            sb.append(frac)
        }
    }
}
