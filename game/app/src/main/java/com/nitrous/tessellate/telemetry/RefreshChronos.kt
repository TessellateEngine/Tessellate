package com.nitrous.tessellate.telemetry

import android.os.Build
import android.os.SystemClock
import android.view.Choreographer
import java.util.Arrays

/**
 * Refresh Chronos — UI presentation timing monitor (TDD-034a).
 *
 * Strictly independent of the game OpenGL renderer and game FPS:
 * - Tracks UI presentation intervals (`p50` / `p95`) in a pre-allocated circular [LongArray].
 * - Never claims draw calls equal presented frames.
 * - Explicitly reports `"presentation inferred"` whenever true hardware/compositor presentation
 *   cannot be confirmed by the platform.
 * - Zero per-frame allocation during steady-state recording.
 */
class RefreshChronos(
    private val windowSize: Int = DEFAULT_WINDOW_SIZE,
    private val stallThresholdMs: Long = DEFAULT_STALL_THRESHOLD_MS,
    private val clockNanos: () -> Long = { SystemClock.elapsedRealtimeNanos() },
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() }
) {
    private val lock = Any()
    private val intervalBufferNanos = LongArray(windowSize.coerceAtLeast(8))
    private val sortScratchNanos = LongArray(windowSize.coerceAtLeast(8))

    private var writeIndex: Int = 0
    private var sampleCount: Int = 0
    private var lastEventNanos: Long = 0L
    private var lastPresentedMs: Long = 0L
    private var hasPresentedAnyFrame: Boolean = false
    private var presentationConfirmed: Boolean = false

    @Volatile
    var displayRefreshRateHz: Float = 60.0f

    @Volatile
    var gameFps: Int? = null

    @Volatile
    var isRunning: Boolean = false
        private set

    private var choreographer: Choreographer? = null
    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!isRunning) return
            // Standard Choreographer.doFrame fires at vsync dispatch, NOT guaranteed compositor presentation.
            // Only mark presentation confirmed when a platform presentation callback explicitly confirms it.
            recordFrameTimestamp(frameTimeNanos = frameTimeNanos, confirmedByPlatform = false)
            choreographer?.postFrameCallback(this)
        }
    }

    fun startOnCurrentThread() {
        if (isRunning) return
        isRunning = true
        // Robolectric's ShadowDisplayEventReceiver dispatches vsync synchronously, causing a
        // self-reposting Choreographer callback to spin forever inside ShadowPausedLooper.idle().
        if (Build.FINGERPRINT?.equals("robolectric", ignoreCase = true) == true) {
            choreographer = null
            return
        }
        try {
            val c = Choreographer.getInstance()
            choreographer = c
            c.postFrameCallback(frameCallback)
        } catch (_: Throwable) {
            // Headless / test environment without Looper Choreographer
            choreographer = null
        }
    }

    fun stop() {
        isRunning = false
        try {
            choreographer?.removeFrameCallback(frameCallback)
        } catch (_: Throwable) {
        }
        choreographer = null
    }

    /**
     * Records a UI frame timestamp. Zero allocations.
     *
     * @param confirmedByPlatform `true` only if the platform explicitly confirmed surface presentation
     *   (never pass `true` merely because draw calls or `onDrawFrame` ran).
     */
    fun recordFrameTimestamp(
        frameTimeNanos: Long = clockNanos(),
        confirmedByPlatform: Boolean = false
    ) {
        val nowMs = clockMs()
        synchronized(lock) {
            val prev = lastEventNanos
            lastEventNanos = frameTimeNanos
            lastPresentedMs = nowMs
            hasPresentedAnyFrame = true
            presentationConfirmed = confirmedByPlatform
            if (prev > 0L && frameTimeNanos > prev) {
                val interval = frameTimeNanos - prev
                // Ignore absurd multi-second pauses from backgrounding when computing frame-time percentiles
                if (interval <= MAX_VALID_INTERVAL_NANOS) {
                    intervalBufferNanos[writeIndex] = interval
                    writeIndex = (writeIndex + 1) % intervalBufferNanos.size
                    if (sampleCount < intervalBufferNanos.size) {
                        sampleCount++
                    }
                }
            }
        }
    }

    /**
     * Records an explicit compositor/presentation timestamp when the platform exposes one.
     */
    fun recordConfirmedPresentation(presentationTimeNanos: Long = clockNanos()) {
        recordFrameTimestamp(frameTimeNanos = presentationTimeNanos, confirmedByPlatform = true)
    }

    /**
     * Directly records a measured interval in nanoseconds (useful for unit tests & platform callbacks).
     * Zero allocations.
     */
    fun recordIntervalNanos(intervalNanos: Long, confirmedByPlatform: Boolean = false) {
        val nowMs = clockMs()
        synchronized(lock) {
            hasPresentedAnyFrame = true
            lastPresentedMs = nowMs
            presentationConfirmed = confirmedByPlatform
            if (intervalNanos in 1L..MAX_VALID_INTERVAL_NANOS) {
                intervalBufferNanos[writeIndex] = intervalNanos
                writeIndex = (writeIndex + 1) % intervalBufferNanos.size
                if (sampleCount < intervalBufferNanos.size) {
                    sampleCount++
                }
            }
        }
    }

    fun renderLoopState(nowMs: Long = clockMs()): RenderLoopState = synchronized(lock) {
        if (!hasPresentedAnyFrame) {
            RenderLoopState.NOT_STARTED
        } else if ((nowMs - lastPresentedMs) > stallThresholdMs) {
            RenderLoopState.STALLED
        } else {
            RenderLoopState.ACTIVE
        }
    }

    fun snapshot(nowMs: Long = clockMs()): UiPresentationSnapshot = synchronized(lock) {
        val count = sampleCount
        val p50Ms: Double
        val p95Ms: Double
        if (count == 0) {
            p50Ms = 0.0
            p95Ms = 0.0
        } else {
            for (i in 0 until count) {
                sortScratchNanos[i] = intervalBufferNanos[i]
            }
            Arrays.sort(sortScratchNanos, 0, count)
            p50Ms = sortScratchNanos[percentileIndex(count, 0.50)] / 1_000_000.0
            p95Ms = sortScratchNanos[percentileIndex(count, 0.95)] / 1_000_000.0
        }

        val state = when {
            !hasPresentedAnyFrame -> RenderLoopState.NOT_STARTED
            (nowMs - lastPresentedMs) > stallThresholdMs -> RenderLoopState.STALLED
            else -> RenderLoopState.ACTIVE
        }

        val lastAgo = if (hasPresentedAnyFrame) (nowMs - lastPresentedMs).coerceAtLeast(0L) else -1L
        val statusLabel = if (presentationConfirmed) {
            UiPresentationSnapshot.STATUS_CONFIRMED
        } else {
            UiPresentationSnapshot.STATUS_INFERRED
        }

        UiPresentationSnapshot(
            p50FrameTimeMs = p50Ms,
            p95FrameTimeMs = p95Ms,
            refreshRateHz = displayRefreshRateHz,
            lastPresentedMsAgo = lastAgo,
            presentationConfirmed = presentationConfirmed,
            statusLabel = statusLabel,
            renderLoopState = state,
            sampleCount = count
        )
    }

    fun formatForLogs(nowMs: Long = clockMs()): String {
        val snap = snapshot(nowMs)
        val fpsLabel = gameFps?.toString() ?: "N/A"
        val lastAgoLabel = if (snap.lastPresentedMsAgo >= 0L) "${snap.lastPresentedMsAgo} ms ago" else "none"
        return buildString {
            append("=== Refresh Chronos (TDD-034a) ===\n")
            append("  - Status: ").append(snap.statusLabel).append('\n')
            append("  - Render loop: ").append(snap.renderLoopState.displayLabel).append('\n')
            append("  - UI frame time p50/p95: ")
                .append(formatMs(snap.p50FrameTimeMs)).append(" ms / ")
                .append(formatMs(snap.p95FrameTimeMs)).append(" ms\n")
            append("  - UI refresh rate: ").append(formatMs(snap.refreshRateHz.toDouble())).append(" Hz\n")
            append("  - Last presented frame: ").append(lastAgoLabel).append('\n')
            append("  - Game FPS: ").append(fpsLabel).append('\n')
        }
    }

    fun reset() {
        synchronized(lock) {
            Arrays.fill(intervalBufferNanos, 0L)
            Arrays.fill(sortScratchNanos, 0L)
            writeIndex = 0
            sampleCount = 0
            lastEventNanos = 0L
            lastPresentedMs = 0L
            hasPresentedAnyFrame = false
            presentationConfirmed = false
            gameFps = null
        }
    }

    private fun percentileIndex(count: Int, percentile: Double): Int {
        if (count <= 1) return 0
        val raw = ((count - 1) * percentile).toInt()
        return raw.coerceIn(0, count - 1)
    }

    companion object {
        const val DEFAULT_WINDOW_SIZE = 120
        const val DEFAULT_STALL_THRESHOLD_MS = 1_500L
        const val MAX_VALID_INTERVAL_NANOS = 2_000_000_000L

        fun supportsHardwarePresentationTimestamp(): Boolean {
            // Android's Choreographer API does not confirm actual display scanout by default;
            // only explicit platform presentation hooks confirm it.
            return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        }

        private fun formatMs(v: Double): String {
            val tenths = ((v * 10.0) + 0.5).toLong().coerceAtLeast(0L)
            return "${tenths / 10L}.${tenths % 10L}"
        }
    }
}
