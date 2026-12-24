package com.nitrous.tessellate.audio

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * Native Android View overlay for the unified benchmark flow (TDD-035e §3 & §3.1):
 * 1. Simple, legible consent dialog with Silkscreen accent titles + JetBrains Mono body copy.
 * 2. Running state with stage progress bar, active stage label, and Cancel action.
 * 3. Results review with Current -> Proposed comparison cards updated **in place** without
 *    `removeAllViews()` churn, single expandable raw diagnostics, measurement context block +
 *    staleness badge, and an Export Context button.
 * 4. Explicit Failed / Cancelled recovery state with Retry and Dismiss actions.
 *
 * Uses zero rounded corners, tabular numerals (`tnum`), vertical action stacking below 480dp,
 * and strict >=48dp touch targets.
 */
class AudioBenchmarkOverlayController(
    private val context: Context,
    rootContainer: FrameLayout,
    private val pixelTypeface: Typeface,
    private val pixelBoldTypeface: Typeface,
    private val monoTypeface: Typeface = Typeface.MONOSPACE,
    private val onProceedClicked: () -> Unit,
    private val onDeclineClicked: () -> Unit,
    private val onToggleRawNumbers: () -> Unit,
    private val onToggleChange: (BenchmarkSettingKey, Boolean) -> Unit,
    private val onApplyClicked: () -> Unit,
    private val onDismissResultsClicked: () -> Unit,
    private val onCancelClicked: () -> Unit = {},
    private val onRetryClicked: () -> Unit = {},
    private val onExportContextClicked: (String) -> Unit = {}
) {
    val overlayScrim: FrameLayout
    val badgeText: TextView
    val titleText: TextView

    // Consent section
    val consentContainer: LinearLayout
    val consentBodyText: TextView
    val consentActionsContainer: LinearLayout
    val proceedButton: Button
    val declineButton: Button

    // Running section
    val runningContainer: LinearLayout
    val runningProgressBar: ProgressBar
    val runningStageText: TextView
    val runningStatusText: TextView
    val cancelButton: Button

    // Results section
    val resultsContainer: LinearLayout
    val staleWarningText: TextView
    val resultsSummaryText: TextView
    val changesListContainer: LinearLayout
    val contextCard: LinearLayout
    val contextSummaryText: TextView
    val exportContextButton: Button
    val rawDetailsBox: LinearLayout
    val rawDetailsText: TextView
    val toggleRawButton: Button
    val resultActionsContainer: LinearLayout
    val applyButton: Button
    val keepCurrentButton: Button

    // Failed / Cancelled section
    val failedContainer: LinearLayout
    val failedTitleText: TextView
    val failedMessageText: TextView
    val failedActionsContainer: LinearLayout
    val retryButton: Button
    val dismissFailedButton: Button

    val isVisible: Boolean
        get() = overlayScrim.visibility == View.VISIBLE

    val currentState: AudioBenchmarkController.UiState
        get() = lastRenderedState

    /** Count of times [changesListContainer] rebuilt child rows (kept minimal to avoid churn). */
    var comparisonRowRebuildCount: Int = 0
        private set

    private data class ChangeRowViews(
        val container: LinearLayout,
        val checkBox: CheckBox,
        val comparisonText: TextView,
        val reasonText: TextView
    )

    private val cachedChangeRows = LinkedHashMap<BenchmarkSettingKey, ChangeRowViews>()
    private var isBindingRow: Boolean = false
    private var lastStackedActions: Boolean? = null

    private var lastRenderedState: AudioBenchmarkController.UiState = AudioBenchmarkController.UiState.Idle
    private val dpFactor: Float = context.resources.displayMetrics.density

    private fun dp(value: Int): Int = (value * dpFactor + 0.5f).toInt()

    private fun sharpBoxDrawable(
        fillColor: Int,
        strokeColor: Int,
        strokeWidthDp: Int = 1
    ): GradientDrawable = GradientDrawable().apply {
        setColor(fillColor)
        cornerRadius = 0f // Zero rounded corners (TDD-035e §3.1)
        setStroke(dp(strokeWidthDp), strokeColor)
    }

    init {
        overlayScrim = FrameLayout(context).apply {
            tag = "audio_benchmark_overlay"
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            setBackgroundColor(Color.argb(232, 10, 12, 16))
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        ViewCompat.setOnApplyWindowInsetsListener(overlayScrim) { view, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(
                dp(16) + sys.left,
                dp(14) + sys.top,
                dp(16) + sys.right,
                dp(14) + sys.bottom
            )
            insets
        }

        val scrollContainer = ScrollView(context).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }

        val centerWrapper = FrameLayout(context)

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            tag = "audio_benchmark_card"
            setPadding(dp(20), dp(18), dp(20), dp(18))
            background = sharpBoxDrawable(
                fillColor = Color.rgb(24, 28, 36),
                strokeColor = Color.rgb(88, 186, 224),
                strokeWidthDp = 2
            )
            elevation = dp(14).toFloat()
        }

        badgeText = TextView(context).apply {
            tag = "audio_benchmark_badge"
            text = "TESSELLATE BENCHMARK"
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.rgb(198, 238, 255))
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = sharpBoxDrawable(
                fillColor = Color.rgb(22, 62, 86),
                strokeColor = Color.rgb(92, 196, 240)
            )
        }
        card.addView(
            badgeText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        )

        titleText = TextView(context).apply {
            tag = "audio_benchmark_title"
            text = AudioBenchmarkConsentCopy.TITLE
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            setTextColor(Color.rgb(142, 224, 255))
            letterSpacing = 0.03f
        }
        card.addView(
            titleText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        )

        // --- 1. Simple Consent Section (no nested terminal box) ---
        consentContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            tag = "audio_benchmark_consent_section"
        }

        consentBodyText = TextView(context).apply {
            tag = "audio_benchmark_consent_body"
            text = AudioBenchmarkConsentCopy.BODY
            typeface = monoTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(Color.rgb(236, 242, 252))
            setLineSpacing(dp(4).toFloat(), 1.0f)
            setPadding(0, dp(2), 0, dp(12))
        }
        consentContainer.addView(consentBodyText)

        consentActionsContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        proceedButton = Button(context).apply {
            tag = "audio_benchmark_proceed_button"
            text = AudioBenchmarkConsentCopy.PROCEED_BUTTON
            contentDescription = "Proceed with benchmark"
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(Color.WHITE)
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = sharpBoxDrawable(
                fillColor = Color.rgb(32, 126, 86),
                strokeColor = Color.rgb(88, 220, 158)
            )
            setOnClickListener { onProceedClicked() }
        }

        declineButton = Button(context).apply {
            tag = "audio_benchmark_decline_button"
            text = AudioBenchmarkConsentCopy.DECLINE_BUTTON
            contentDescription = "Decline benchmark and use conservative defaults"
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(Color.rgb(225, 232, 245))
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = sharpBoxDrawable(
                fillColor = Color.rgb(48, 56, 70),
                strokeColor = Color.rgb(122, 136, 162)
            )
            setOnClickListener { onDeclineClicked() }
        }

        consentActionsContainer.addView(proceedButton)
        consentActionsContainer.addView(declineButton)
        consentContainer.addView(consentActionsContainer)
        card.addView(consentContainer)

        // --- 2. Running Section with Stage Progress + Cancel ---
        runningContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            tag = "audio_benchmark_running_section"
            visibility = View.GONE
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = sharpBoxDrawable(
                fillColor = Color.rgb(16, 20, 28),
                strokeColor = Color.rgb(52, 88, 118)
            )
        }
        runningStageText = TextView(context).apply {
            tag = "audio_benchmark_running_stage"
            text = "Preparing benchmark..."
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.rgb(198, 238, 255))
            fontFeatureSettings = "tnum"
        }
        runningContainer.addView(
            runningStageText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        )

        runningProgressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            tag = "audio_benchmark_progress_bar"
            isIndeterminate = false
            max = 100
            progress = 0
        }
        runningContainer.addView(
            runningProgressBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(12)
            ).apply { bottomMargin = dp(10) }
        )

        runningStatusText = TextView(context).apply {
            tag = "audio_benchmark_running_text"
            text = "Testing performance headroom on a background thread.\nGameplay is paused until calibration finishes."
            typeface = monoTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(Color.rgb(206, 222, 240))
            setLineSpacing(dp(3).toFloat(), 1.0f)
        }
        runningContainer.addView(
            runningStatusText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        )

        cancelButton = Button(context).apply {
            tag = "audio_benchmark_cancel_button"
            text = "[ CANCEL ]"
            contentDescription = "Cancel running benchmark"
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.rgb(255, 210, 210))
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = sharpBoxDrawable(
                fillColor = Color.rgb(92, 34, 42),
                strokeColor = Color.rgb(214, 96, 108)
            )
            setOnClickListener { onCancelClicked() }
        }
        runningContainer.addView(
            cancelButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        card.addView(runningContainer)

        // --- 3. Results Review Section ---
        resultsContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            tag = "audio_benchmark_results_section"
            visibility = View.GONE
        }

        staleWarningText = TextView(context).apply {
            tag = "audio_benchmark_stale_warning"
            visibility = View.GONE
            text = "STALE MEASUREMENT: Device or runtime context changed since capture. Consider re-running."
            typeface = monoTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.rgb(255, 216, 140))
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = sharpBoxDrawable(
                fillColor = Color.rgb(66, 46, 18),
                strokeColor = Color.rgb(232, 168, 56)
            )
        }
        resultsContainer.addView(
            staleWarningText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        )

        resultsSummaryText = TextView(context).apply {
            tag = "audio_benchmark_results_summary"
            typeface = monoTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.rgb(214, 230, 248))
            setLineSpacing(dp(3).toFloat(), 1.0f)
        }
        resultsContainer.addView(
            resultsSummaryText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        )

        changesListContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            tag = "audio_benchmark_changes_list"
        }
        resultsContainer.addView(
            changesListContainer,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        )

        // Measurement Context + Export Block
        contextCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            tag = "audio_benchmark_context_card"
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = sharpBoxDrawable(
                fillColor = Color.rgb(16, 20, 28),
                strokeColor = Color.rgb(54, 72, 98)
            )
        }
        contextSummaryText = TextView(context).apply {
            tag = "audio_benchmark_context_text"
            typeface = monoTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.rgb(186, 208, 232))
            fontFeatureSettings = "tnum"
            setLineSpacing(dp(2).toFloat(), 1.0f)
        }
        contextCard.addView(contextSummaryText)

        exportContextButton = Button(context).apply {
            tag = "audio_benchmark_export_context_button"
            text = "[ EXPORT CONTEXT ]"
            contentDescription = "Export benchmark measurement context"
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(Color.rgb(198, 238, 255))
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = sharpBoxDrawable(
                fillColor = Color.rgb(26, 44, 66),
                strokeColor = Color.rgb(86, 152, 204)
            )
        }
        contextCard.addView(
            exportContextButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        )
        resultsContainer.addView(
            contextCard,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        )

        toggleRawButton = Button(context).apply {
            tag = "audio_benchmark_toggle_raw_button"
            text = "Show Raw Numbers"
            contentDescription = "Toggle single expandable raw benchmark numbers section"
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.rgb(186, 226, 255))
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = sharpBoxDrawable(
                fillColor = Color.rgb(28, 42, 62),
                strokeColor = Color.rgb(78, 126, 172)
            )
            setOnClickListener { onToggleRawNumbers() }
        }
        resultsContainer.addView(
            toggleRawButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        )

        rawDetailsBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            tag = "audio_benchmark_raw_box"
            visibility = View.GONE
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = sharpBoxDrawable(
                fillColor = Color.rgb(12, 16, 22),
                strokeColor = Color.rgb(66, 98, 134)
            )
        }
        rawDetailsText = TextView(context).apply {
            tag = "audio_benchmark_raw_text"
            typeface = monoTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.rgb(198, 224, 255))
            fontFeatureSettings = "tnum"
            setLineSpacing(dp(2).toFloat(), 1.0f)
        }
        rawDetailsBox.addView(rawDetailsText)
        resultsContainer.addView(
            rawDetailsBox,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        )

        resultActionsContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        applyButton = Button(context).apply {
            tag = "audio_benchmark_apply_button"
            text = "[ APPLY SELECTED ]"
            contentDescription = "Apply selected benchmark settings"
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(Color.WHITE)
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = sharpBoxDrawable(
                fillColor = Color.rgb(32, 126, 86),
                strokeColor = Color.rgb(88, 220, 158)
            )
            setOnClickListener { onApplyClicked() }
        }
        keepCurrentButton = Button(context).apply {
            tag = "audio_benchmark_keep_current_button"
            text = "[ KEEP CURRENT ]"
            contentDescription = "Dismiss benchmark proposal without applying changes"
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(Color.rgb(225, 232, 245))
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = sharpBoxDrawable(
                fillColor = Color.rgb(48, 56, 70),
                strokeColor = Color.rgb(122, 136, 162)
            )
            setOnClickListener { onDismissResultsClicked() }
        }
        resultActionsContainer.addView(applyButton)
        resultActionsContainer.addView(keepCurrentButton)
        resultsContainer.addView(resultActionsContainer)
        card.addView(resultsContainer)

        // --- 4. Explicit Failed / Cancelled Section ---
        failedContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            tag = "audio_benchmark_failed_section"
            visibility = View.GONE
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = sharpBoxDrawable(
                fillColor = Color.rgb(34, 18, 22),
                strokeColor = Color.rgb(214, 96, 108)
            )
        }
        failedTitleText = TextView(context).apply {
            tag = "audio_benchmark_failed_title"
            text = "BENCHMARK STOPPED"
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(Color.rgb(255, 168, 168))
        }
        failedContainer.addView(
            failedTitleText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        )

        failedMessageText = TextView(context).apply {
            tag = "audio_benchmark_failed_message"
            typeface = monoTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.rgb(245, 226, 228))
            setLineSpacing(dp(3).toFloat(), 1.0f)
        }
        failedContainer.addView(
            failedMessageText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        )

        failedActionsContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        retryButton = Button(context).apply {
            tag = "audio_benchmark_retry_button"
            text = "[ RETRY ]"
            contentDescription = "Retry benchmark"
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(Color.WHITE)
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = sharpBoxDrawable(
                fillColor = Color.rgb(38, 110, 158),
                strokeColor = Color.rgb(112, 198, 250)
            )
            setOnClickListener { onRetryClicked() }
        }
        dismissFailedButton = Button(context).apply {
            tag = "audio_benchmark_dismiss_failed_button"
            text = "[ DISMISS ]"
            contentDescription = "Dismiss benchmark failure notice"
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(Color.rgb(225, 232, 245))
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = sharpBoxDrawable(
                fillColor = Color.rgb(48, 56, 70),
                strokeColor = Color.rgb(122, 136, 162)
            )
            setOnClickListener { onDismissResultsClicked() }
        }
        failedActionsContainer.addView(retryButton)
        failedActionsContainer.addView(dismissFailedButton)
        failedContainer.addView(failedActionsContainer)
        card.addView(failedContainer)

        val cardMaxWidthPx = dp(680).coerceAtLeast(360)
        applyResponsiveActionLayout(stackVertically = false)

        centerWrapper.addView(
            card,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )
        centerWrapper.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val avail = v.width
            if (avail > 0) {
                val desired = avail.coerceAtMost(cardMaxWidthPx)
                val lp = card.layoutParams
                if (lp.width != desired) {
                    lp.width = desired
                    card.layoutParams = lp
                }
                applyResponsiveActionLayout(stackVertically = desired < dp(480))
            }
        }

        scrollContainer.addView(
            centerWrapper,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        )
        overlayScrim.addView(
            scrollContainer,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        rootContainer.addView(
            overlayScrim,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
    }

    private fun applyResponsiveActionLayout(stackVertically: Boolean) {
        if (lastStackedActions == stackVertically) return
        lastStackedActions = stackVertically

        fun layoutPair(container: LinearLayout, first: Button, second: Button) {
            container.orientation = if (stackVertically) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            if (stackVertically) {
                first.layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                second.layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            } else {
                first.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(10)
                }
                second.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
        }

        layoutPair(consentActionsContainer, proceedButton, declineButton)
        layoutPair(resultActionsContainer, applyButton, keepCurrentButton)
        layoutPair(failedActionsContainer, retryButton, dismissFailedButton)
    }

    fun render(state: AudioBenchmarkController.UiState) {
        lastRenderedState = state
        when (state) {
            is AudioBenchmarkController.UiState.Idle -> {
                overlayScrim.visibility = View.GONE
            }

            is AudioBenchmarkController.UiState.AwaitingConsent -> {
                badgeText.text = state.scope.displayName.uppercase()
                titleText.text = AudioBenchmarkConsentCopy.TITLE
                consentBodyText.text = AudioBenchmarkConsentCopy.BODY
                proceedButton.text = AudioBenchmarkConsentCopy.PROCEED_BUTTON
                declineButton.text = AudioBenchmarkConsentCopy.DECLINE_BUTTON
                consentContainer.visibility = View.VISIBLE
                runningContainer.visibility = View.GONE
                resultsContainer.visibility = View.GONE
                failedContainer.visibility = View.GONE
                overlayScrim.visibility = View.VISIBLE
                overlayScrim.bringToFront()
            }

            is AudioBenchmarkController.UiState.Running -> {
                badgeText.text = state.scope.displayName.uppercase()
                titleText.text = "CALIBRATING PERFORMANCE..."
                val total = state.stageCount.coerceAtLeast(1)
                val idx = state.stageIndex.coerceIn(0, total)
                runningProgressBar.max = total
                runningProgressBar.progress = idx
                runningStageText.text = "${state.stageLabel} ($idx/$total)"
                consentContainer.visibility = View.GONE
                runningContainer.visibility = View.VISIBLE
                resultsContainer.visibility = View.GONE
                failedContainer.visibility = View.GONE
                overlayScrim.visibility = View.VISIBLE
                overlayScrim.bringToFront()
            }

            is AudioBenchmarkController.UiState.ReviewingResults -> {
                val proposal = state.proposal
                badgeText.text = proposal.scope.displayName.uppercase()
                titleText.text = "BENCHMARK COMPARISON"
                consentContainer.visibility = View.GONE
                runningContainer.visibility = View.GONE
                resultsContainer.visibility = View.VISIBLE
                failedContainer.visibility = View.GONE

                staleWarningText.visibility = if (state.isStale) View.VISIBLE else View.GONE

                resultsSummaryText.text = if (proposal.metrics.stabilityPassed) {
                    "Stability check passed. Review Current vs Proposed values before applying."
                } else {
                    "Tight headroom detected. Safer defaults are proposed below."
                }

                syncComparisonCardsInPlace(proposal.changes)

                val ctx = proposal.context
                contextSummaryText.text = buildString {
                    appendLine("Device: ${ctx.displayOrUnavailable(ctx.deviceModel)} · CPU: ${ctx.displayOrUnavailable(ctx.cpuFeatures)}")
                    append("App: ${ctx.displayOrUnavailable(ctx.appVersion)} · Thermal: ${ctx.displayOrUnavailable(ctx.thermalState)} · Tick: ${ctx.tickRateHz?.toString() ?: BenchmarkMeasurementContext.UNAVAILABLE} Hz")
                }
                exportContextButton.setOnClickListener {
                    onExportContextClicked(ctx.toExportBlock(state.isStale))
                }

                toggleRawButton.text = if (state.showRawNumbers) "Hide Raw Numbers" else "Show Raw Numbers"
                rawDetailsBox.visibility = if (state.showRawNumbers) View.VISIBLE else View.GONE
                val m = proposal.metrics
                rawDetailsText.text = buildString {
                    appendLine("Workload: ${m.workloadId} (${proposal.scope.displayName})")
                    appendLine("Callback period: ${"%.2f".format(m.callbackPeriodNs / 1_000_000.0)} ms")
                    appendLine("p95: ${"%.1f".format(m.p95PeriodRatio * 100f)}% (${"%.2f".format(m.p95ElapsedNs / 1_000_000.0)} ms)")
                    appendLine("p99: ${"%.1f".format(m.p99PeriodRatio * 100f)}% (${"%.2f".format(m.p99ElapsedNs / 1_000_000.0)} ms)")
                    appendLine("CPU utilization: ${"%.1f".format(m.cpuUtilizationRatio * 100f)}%")
                    appendLine("Underruns: ${m.underrunCount} | Stable voices: ${m.stableTestedVoices} / ${m.advertisedMaxVoices}")
                    appendLine("Paths:")
                    for (change in proposal.changes) {
                        appendLine(" • ${change.label}: ${change.rawValue}")
                    }
                }.trimEnd()

                overlayScrim.visibility = View.VISIBLE
                overlayScrim.bringToFront()
            }

            is AudioBenchmarkController.UiState.Failed -> {
                badgeText.text = state.scope.displayName.uppercase()
                val isCancelled = state.code == com.nitrous.tessellate.api.BenchmarkCode.CANCELLED
                titleText.text = if (isCancelled) "BENCHMARK CANCELLED" else "BENCHMARK FAILED"
                failedTitleText.text = if (isCancelled) {
                    "Run Cancelled (${state.code.name})"
                } else {
                    "Run Failed (${state.code.name} / code ${state.code.code})"
                }
                failedMessageText.text = "${state.message}\nNo settings were modified."
                consentContainer.visibility = View.GONE
                runningContainer.visibility = View.GONE
                resultsContainer.visibility = View.GONE
                failedContainer.visibility = View.VISIBLE
                overlayScrim.visibility = View.VISIBLE
                overlayScrim.bringToFront()
            }
        }
    }

    /**
     * Reuses existing [ChangeRowViews] keyed by [BenchmarkSettingKey] so checkbox toggles and raw-details
     * expansion update **in place** with zero `removeAllViews()` churn (TDD-035e §3).
     */
    private fun syncComparisonCardsInPlace(changes: List<ProposedSettingChange>) {
        val targetKeys = changes.map { it.key }
        if (cachedChangeRows.keys.toList() != targetKeys) {
            changesListContainer.removeAllViews()
            cachedChangeRows.clear()
            comparisonRowRebuildCount++
            for (change in changes) {
                val views = createComparisonCard(change)
                cachedChangeRows[change.key] = views
                changesListContainer.addView(
                    views.container,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8) }
                )
            }
        }

        isBindingRow = true
        try {
            for (change in changes) {
                val views = cachedChangeRows[change.key] ?: continue
                views.checkBox.text = change.label
                if (views.checkBox.isChecked != change.accepted) {
                    views.checkBox.isChecked = change.accepted
                }
                views.comparisonText.text = "Current: ${change.currentDisplayValue}  →  Proposed: ${change.recommendedDisplayValue}"
                views.reasonText.text = change.reason
            }
        } finally {
            isBindingRow = false
        }
    }

    private fun createComparisonCard(change: ProposedSettingChange): ChangeRowViews {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            tag = "benchmark_card_${change.key.name.lowercase()}"
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = sharpBoxDrawable(
                fillColor = Color.rgb(16, 20, 28),
                strokeColor = Color.rgb(48, 62, 82)
            )
        }
        val cb = CheckBox(context).apply {
            tag = "audio_benchmark_toggle_${change.key.name.lowercase()}"
            text = change.label
            contentDescription = "Toggle ${change.label} proposed change"
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.rgb(242, 248, 255))
            minHeight = dp(48)
            minimumHeight = dp(48)
            isChecked = change.accepted
            setOnCheckedChangeListener { _, isChecked ->
                if (!isBindingRow) {
                    onToggleChange(change.key, isChecked)
                }
            }
        }
        row.addView(cb)

        val comparisonText = TextView(context).apply {
            tag = "benchmark_compare_${change.key.name.lowercase()}"
            typeface = monoTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(Color.rgb(122, 224, 178))
            fontFeatureSettings = "tnum"
            setPadding(dp(34), dp(2), dp(4), dp(2))
        }
        row.addView(comparisonText)

        val reasonText = TextView(context).apply {
            tag = "benchmark_reason_${change.key.name.lowercase()}"
            typeface = monoTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.rgb(172, 192, 214))
            setPadding(dp(34), 0, dp(4), dp(2))
        }
        row.addView(reasonText)

        return ChangeRowViews(
            container = row,
            checkBox = cb,
            comparisonText = comparisonText,
            reasonText = reasonText
        )
    }
}
