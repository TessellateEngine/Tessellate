package com.nitrous.tessellate.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.nitrous.tessellate.R
import com.nitrous.tessellate.telemetry.MemoryTelemetrySnapshot
import com.nitrous.tessellate.telemetry.RenderLoopState
import com.nitrous.tessellate.telemetry.StageStatus
import com.nitrous.tessellate.telemetry.StartupLifecycleStage
import com.nitrous.tessellate.telemetry.StartupProgressDisplay
import com.nitrous.tessellate.telemetry.UiPresentationSnapshot

data class LoadingModEntry(
    val id: String,
    val name: String,
    val statusLabel: String
)

data class LoadingScreenSnapshot(
    val activeStageName: String,
    val stageProgress: StartupProgressDisplay,
    val overallProgress: StartupProgressDisplay,
    val luaKtStatus: String,
    val audioFrameworkStatus: String,
    val mods: List<LoadingModEntry>,
    val blockRegistryStatus: String,
    val itemRegistryStatus: String,
    val entitySystemStatus: String,
    val worldGeneratorStatus: String,
    val textureAtlasStatus: String,
    val rendererStatus: String,
    val memory: MemoryTelemetrySnapshot,
    val uiPresentation: UiPresentationSnapshot,
    val gameFps: Int?,
    val failureMessage: String? = null
)

/**
 * Renderer-independent native Android View loading overlay (TDD-034a).
 *
 * Zero OpenGL dependencies: renders cleanly even when OpenGL ES / renderer initialization fails.
 * Styled to match the dark pixel-terminal aesthetic of [com.nitrous.tessellate.watchdog.WatchdogOverlayController].
 */
class StartupLoadingOverlayController(
    context: Context,
    rootContainer: FrameLayout,
    pixelTypeface: Typeface,
    pixelBoldTypeface: Typeface,
    private val snapshotProvider: () -> LoadingScreenSnapshot,
    private val refreshIntervalMs: Long = DEFAULT_REFRESH_INTERVAL_MS
) {
    val overlayRoot: FrameLayout
    val titleText: TextView
    val subtitleText: TextView
    val stageText: TextView
    val progressText: TextView
    val progressBar: ProgressBar
    val modsText: TextView
    val vanillaSystemsText: TextView
    val memoryText: TextView
    val refreshChronosText: TextView
    val renderLoopText: TextView
    val gameFpsText: TextView
    val failureBannerText: TextView

    private val mainHandler = Handler(Looper.getMainLooper())
    private var isDisposed: Boolean = false
    private var isTickerRunning: Boolean = false

    private val refreshRunnable = object : Runnable {
        override fun run() {
            if (isDisposed || !isVisible) {
                isTickerRunning = false
                return
            }
            refreshNow()
            mainHandler.postDelayed(this, refreshIntervalMs)
        }
    }

    val isVisible: Boolean
        get() = overlayRoot.visibility == View.VISIBLE

    init {
        val density = context.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density + 0.5f).toInt()

        overlayRoot = FrameLayout(context).apply {
            tag = "startup_loading_overlay"
            visibility = View.VISIBLE
            isClickable = true
            isFocusable = true
            setBackgroundColor(Color.rgb(9, 12, 18))
            setPadding(dp(18), dp(14), dp(18), dp(14))
        }

        ViewCompat.setOnApplyWindowInsetsListener(overlayRoot) { view, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(
                dp(18) + sys.left,
                dp(14) + sys.top,
                dp(18) + sys.right,
                dp(14) + sys.bottom
            )
            insets
        }

        val scroll = ScrollView(context).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            tag = "startup_loading_card"
            setPadding(dp(20), dp(16), dp(20), dp(16))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.rgb(20, 26, 38), Color.rgb(12, 16, 24))
            ).apply {
                cornerRadius = 0f // Zero rounded corners (TDD-036 §7)
                setStroke(dp(2), Color.rgb(72, 164, 212))
            }
        }

        // Exact locked title + subtitle
        titleText = TextView(context).apply {
            tag = "loading_title"
            text = context.getString(R.string.loading_screen_title)
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            setTextColor(Color.rgb(235, 248, 255))
            letterSpacing = 0.08f
            gravity = Gravity.CENTER_HORIZONTAL
        }
        card.addView(
            titleText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        subtitleText = TextView(context).apply {
            tag = "loading_subtitle"
            text = context.getString(R.string.loading_screen_subtitle)
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.rgb(108, 206, 255))
            letterSpacing = 0.16f
            gravity = Gravity.CENTER_HORIZONTAL
        }
        card.addView(
            subtitleText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2); bottomMargin = dp(10) }
        )

        failureBannerText = TextView(context).apply {
            tag = "loading_failure_banner"
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.rgb(255, 205, 205))
            visibility = View.GONE
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.argb(220, 125, 32, 42))
                cornerRadius = 0f // Zero rounded corners (TDD-036 §7)
                setStroke(dp(1), Color.rgb(235, 105, 105))
            }
        }
        card.addView(
            failureBannerText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        )

        fun makeSectionBox(label: String, bodyView: TextView): LinearLayout {
            return LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = GradientDrawable().apply {
                    setColor(Color.rgb(10, 14, 21))
                    cornerRadius = 0f // Zero rounded corners (TDD-036 §7)
                    setStroke(dp(1), Color.rgb(46, 60, 84))
                }
                addView(
                    TextView(context).apply {
                        text = label
                        typeface = pixelBoldTypeface
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                        setTextColor(Color.rgb(112, 188, 232))
                        letterSpacing = 0.08f
                    }
                )
                addView(
                    bodyView,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(3) }
                )
            }
        }

        fun makeBodyText(tagName: String, color: Int = Color.rgb(225, 235, 248)): TextView {
            return TextView(context).apply {
                tag = tagName
                typeface = pixelTypeface
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(color)
                setLineSpacing(dp(2).toFloat(), 1.0f)
            }
        }

        // Progress box (count-based N/N or working…, never fabricated %)
        val progressBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.rgb(10, 14, 21))
                cornerRadius = 0f // Zero rounded corners (TDD-036 §7)
                setStroke(dp(1), Color.rgb(46, 60, 84))
            }
        }
        progressBox.addView(
            TextView(context).apply {
                text = context.getString(R.string.loading_section_progress)
                typeface = pixelBoldTypeface
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                setTextColor(Color.rgb(112, 188, 232))
                letterSpacing = 0.08f
            }
        )
        val progressHeaderRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        stageText = makeBodyText("loading_stage_text", Color.rgb(245, 248, 255))
        progressText = makeBodyText("loading_progress_text", Color.rgb(142, 232, 184)).apply {
            gravity = Gravity.END
        }
        progressHeaderRow.addView(stageText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        progressHeaderRow.addView(progressText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        progressBox.addView(
            progressHeaderRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(3) }
        )
        progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            tag = "loading_progress_bar"
            max = 100
            progress = 0
            isIndeterminate = false
        }
        progressBox.addView(
            progressBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(8)
            ).apply { topMargin = dp(6) }
        )
        card.addView(
            progressBox,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        )

        // Two-column landscape grid for Mods & Vanilla systems
        val columnsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        modsText = makeBodyText("loading_mods_text")
        vanillaSystemsText = makeBodyText("loading_vanilla_systems_text")
        columnsRow.addView(
            makeSectionBox(context.getString(R.string.loading_section_mods), modsText),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        )
        columnsRow.addView(
            makeSectionBox(context.getString(R.string.loading_section_vanilla), vanillaSystemsText),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(6)
            }
        )
        card.addView(
            columnsRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        )

        // Memory telemetry (3 separate values, PSS + RSS on Android, NEVER summed)
        memoryText = makeBodyText("loading_memory_text", Color.rgb(245, 224, 152))
        card.addView(
            makeSectionBox(context.getString(R.string.loading_section_memory), memoryText),
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        )

        // Refresh Chronos + Render loop + Game FPS
        val telemetryBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.rgb(10, 14, 21))
                cornerRadius = 0f // Zero rounded corners (TDD-036 §7)
                setStroke(dp(1), Color.rgb(46, 60, 84))
            }
        }
        telemetryBox.addView(
            TextView(context).apply {
                text = context.getString(R.string.loading_section_refresh_chronos)
                typeface = pixelBoldTypeface
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                setTextColor(Color.rgb(112, 188, 232))
                letterSpacing = 0.08f
            }
        )
        refreshChronosText = makeBodyText("loading_refresh_chronos_text", Color.rgb(174, 228, 255))
        telemetryBox.addView(
            refreshChronosText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(3) }
        )
        val statusRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        renderLoopText = makeBodyText("loading_render_loop_text", Color.rgb(235, 204, 128))
        gameFpsText = makeBodyText("loading_game_fps_text", Color.rgb(200, 212, 230)).apply {
            gravity = Gravity.END
        }
        statusRow.addView(renderLoopText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        statusRow.addView(gameFpsText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        telemetryBox.addView(
            statusRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        )
        card.addView(
            telemetryBox,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        val centerWrap = FrameLayout(context)
        centerWrap.addView(
            card,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            ).apply {
                marginStart = dp(16)
                marginEnd = dp(16)
            }
        )
        scroll.addView(centerWrap)
        overlayRoot.addView(
            scroll,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        rootContainer.addView(
            overlayRoot,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
    }

    fun show() {
        if (isDisposed) return
        overlayRoot.visibility = View.VISIBLE
        refreshNow()
        startTickerIfNeeded()
    }

    fun hide() {
        overlayRoot.visibility = View.GONE
        stopTicker()
    }

    fun dispose() {
        isDisposed = true
        stopTicker()
    }

    fun startTickerIfNeeded() {
        if (isDisposed || isTickerRunning || !isVisible) return
        isTickerRunning = true
        mainHandler.postDelayed(refreshRunnable, refreshIntervalMs)
    }

    private fun stopTicker() {
        isTickerRunning = false
        mainHandler.removeCallbacks(refreshRunnable)
    }

    fun refreshNow() {
        try {
            renderSnapshot(snapshotProvider())
        } catch (t: Throwable) {
            Log.w(TAG, "Skipping loading overlay refresh after snapshot error", t)
        }
    }

    fun renderSnapshot(snap: LoadingScreenSnapshot) {
        stageText.text = snap.activeStageName

        val displayProg = if (snap.stageProgress.isCountable) snap.stageProgress else snap.overallProgress
        progressText.text = if (snap.stageProgress.isCountable) {
            val pct = snap.stageProgress.secondaryPercent
            if (pct != null) "${snap.stageProgress.text} ($pct%)" else snap.stageProgress.text
        } else {
            // Non-countable active stage displays working…; never fabricate progress percentage
            StartupProgressDisplay.WORKING_TEXT
        }
        if (displayProg.isCountable && snap.stageProgress.isCountable) {
            progressBar.isIndeterminate = false
            progressBar.max = snap.stageProgress.totalUnits.coerceAtLeast(1)
            progressBar.progress = snap.stageProgress.completedUnits.coerceIn(0, progressBar.max)
        } else if (snap.stageProgress.isCountable) {
            progressBar.isIndeterminate = false
            progressBar.max = snap.stageProgress.totalUnits.coerceAtLeast(1)
            progressBar.progress = snap.stageProgress.completedUnits
        } else {
            progressBar.isIndeterminate = true
        }

        if (!snap.failureMessage.isNullOrBlank()) {
            failureBannerText.visibility = View.VISIBLE
            failureBannerText.text = "FAILED: ${snap.failureMessage}"
        } else {
            failureBannerText.visibility = View.GONE
        }

        val modsSb = StringBuilder()
        modsSb.append("LuaKT: ").append(snap.luaKtStatus).append('\n')
        modsSb.append("Audio framework: ").append(snap.audioFrameworkStatus)
        if (snap.mods.isNotEmpty()) {
            for (m in snap.mods) {
                modsSb.append('\n').append(m.name).append(": ").append(m.statusLabel)
            }
        }
        modsText.text = modsSb.toString()

        vanillaSystemsText.text = buildString {
            append("Block registry: ").append(snap.blockRegistryStatus).append('\n')
            append("Item registry: ").append(snap.itemRegistryStatus).append('\n')
            append("Entity system: ").append(snap.entitySystemStatus).append('\n')
            append("World generator: ").append(snap.worldGeneratorStatus).append('\n')
            append("Texture atlas: ").append(snap.textureAtlasStatus).append('\n')
            append("Renderer: ").append(snap.rendererStatus)
        }

        // Three separate values, PSS + RSS on Android, NEVER summed
        memoryText.text = snap.memory.formatSummaryLine()

        val ui = snap.uiPresentation
        val lastAgoText = if (ui.lastPresentedMsAgo >= 0L) "${ui.lastPresentedMsAgo} ms ago" else "none"
        refreshChronosText.text = buildString {
            append("UI frame time p50 ")
            append(formatOneDecimal(ui.p50FrameTimeMs))
            append(" ms / p95 ")
            append(formatOneDecimal(ui.p95FrameTimeMs))
            append(" ms | UI refresh rate ")
            append(formatOneDecimal(ui.refreshRateHz.toDouble()))
            append(" Hz\nLast presented frame: ")
            append(lastAgoText)
            append(" | ")
            append(ui.statusLabel)
        }

        renderLoopText.text = "Render loop: ${ui.renderLoopState.displayLabel}"
        renderLoopText.setTextColor(
            when (ui.renderLoopState) {
                RenderLoopState.ACTIVE -> Color.rgb(120, 238, 168)
                RenderLoopState.STALLED -> Color.rgb(255, 130, 130)
                RenderLoopState.NOT_STARTED -> Color.rgb(235, 204, 128)
            }
        )

        val fpsText = snap.gameFps?.toString() ?: "N/A"
        gameFpsText.text = "Game FPS: $fpsText"
    }

    companion object {
        private const val TAG = "Tessellate.LoadingUI"
        const val DEFAULT_REFRESH_INTERVAL_MS = 500L

        fun formatStageStatusLabel(status: StageStatus): String = when (status) {
            StageStatus.PENDING -> "Pending"
            StageStatus.RUNNING -> "Loading"
            StageStatus.OK -> "Loaded"
            StageStatus.FAILED -> "Failed"
            StageStatus.SKIPPED -> "Skipped"
        }

        fun formatOneDecimal(value: Double): String {
            val tenths = ((value * 10.0) + 0.5).toLong().coerceAtLeast(0L)
            return "${tenths / 10L}.${tenths % 10L}"
        }

        fun stageTitle(stage: StartupLifecycleStage?): String {
            return stage?.displayName ?: "initializing"
        }
    }
}
