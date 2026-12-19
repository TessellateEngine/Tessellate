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
 * Native Android View overlay for the TDD-033.5 Part D2 Nitrous audio benchmark flow:
 * 1. Exact locked consent prompt (`TESSELATE WANTS TO TEST` + Nitrous copy + `[ PROCEED. ]` / `[ NO THANKS ]`).
 * 2. Running indicator while gameplay is paused on the background benchmark thread.
 * 3. Results review with readable labels by default, per-change toggle checkboxes,
 *    and an expandable raw numbers toggle.
 *
 * Styled to match [com.nitrous.tessellate.watchdog.WatchdogOverlayController] with >=48dp touch targets.
 */
class AudioBenchmarkOverlayController(
    private val context: Context,
    rootContainer: FrameLayout,
    private val pixelTypeface: Typeface,
    private val pixelBoldTypeface: Typeface,
    private val onProceedClicked: () -> Unit,
    private val onDeclineClicked: () -> Unit,
    private val onToggleRawNumbers: () -> Unit,
    private val onToggleChange: (BenchmarkSettingKey, Boolean) -> Unit,
    private val onApplyClicked: () -> Unit,
    private val onDismissResultsClicked: () -> Unit
) {
    val overlayScrim: FrameLayout
    val badgeText: TextView
    val titleText: TextView

    // Consent section
    val consentContainer: LinearLayout
    val consentBodyText: TextView
    val proceedButton: Button
    val declineButton: Button

    // Running section
    val runningContainer: LinearLayout
    val runningStatusText: TextView

    // Results section
    val resultsContainer: LinearLayout
    val resultsSummaryText: TextView
    val changesListContainer: LinearLayout
    val rawDetailsBox: LinearLayout
    val rawDetailsText: TextView
    val toggleRawButton: Button
    val applyButton: Button
    val keepCurrentButton: Button

    val isVisible: Boolean
        get() = overlayScrim.visibility == View.VISIBLE

    val currentState: AudioBenchmarkController.UiState
        get() = lastRenderedState

    private var lastRenderedState: AudioBenchmarkController.UiState = AudioBenchmarkController.UiState.Idle
    private val dpFactor: Float = context.resources.displayMetrics.density

    private fun dp(value: Int): Int = (value * dpFactor + 0.5f).toInt()

    init {
        overlayScrim = FrameLayout(context).apply {
            tag = "audio_benchmark_overlay"
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            setBackgroundColor(Color.argb(228, 8, 11, 16))
            setPadding(dp(20), dp(16), dp(20), dp(16))
        }

        ViewCompat.setOnApplyWindowInsetsListener(overlayScrim) { view, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(
                dp(20) + sys.left,
                dp(16) + sys.top,
                dp(20) + sys.right,
                dp(16) + sys.bottom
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
            setPadding(dp(22), dp(18), dp(22), dp(18))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.rgb(24, 30, 42), Color.rgb(14, 18, 27))
            ).apply {
                cornerRadius = dp(12).toFloat()
                setStroke(dp(2), Color.rgb(88, 186, 224))
            }
            elevation = dp(14).toFloat()
        }

        badgeText = TextView(context).apply {
            tag = "audio_benchmark_badge"
            text = "NITROUS AUDIO CALIBRATION"
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.rgb(198, 238, 255))
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = GradientDrawable().apply {
                setColor(Color.argb(210, 22, 74, 102))
                cornerRadius = dp(6).toFloat()
                setStroke(dp(1), Color.rgb(92, 196, 240))
            }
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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTextColor(Color.rgb(142, 224, 255))
            letterSpacing = 0.04f
        }
        card.addView(
            titleText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        )

        // --- 1. Consent Prompt Section ---
        consentContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            tag = "audio_benchmark_consent_section"
        }

        val terminalBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.rgb(10, 14, 21))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.rgb(52, 68, 92))
            }
        }

        consentBodyText = TextView(context).apply {
            tag = "audio_benchmark_consent_body"
            text = AudioBenchmarkConsentCopy.BODY
            typeface = pixelTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.rgb(240, 246, 255))
            setLineSpacing(dp(4).toFloat(), 1.0f)
        }
        terminalBox.addView(consentBodyText)
        consentContainer.addView(
            terminalBox,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        )

        val consentActions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        proceedButton = Button(context).apply {
            tag = "audio_benchmark_proceed_button"
            text = AudioBenchmarkConsentCopy.PROCEED_BUTTON
            contentDescription = "Proceed with audio benchmark"
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.WHITE)
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.rgb(32, 126, 86))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.rgb(88, 220, 158))
            }
            setOnClickListener { onProceedClicked() }
        }

        declineButton = Button(context).apply {
            tag = "audio_benchmark_decline_button"
            text = AudioBenchmarkConsentCopy.DECLINE_BUTTON
            contentDescription = "Decline audio benchmark and use conservative defaults"
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.rgb(225, 232, 245))
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.rgb(54, 62, 78))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.rgb(122, 136, 162))
            }
            setOnClickListener { onDeclineClicked() }
        }

        consentActions.addView(
            proceedButton,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(10) }
        )
        consentActions.addView(
            declineButton,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        consentContainer.addView(consentActions)
        card.addView(consentContainer)

        // --- 2. Running Section ---
        runningContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            tag = "audio_benchmark_running_section"
            visibility = View.GONE
            setPadding(dp(14), dp(16), dp(14), dp(16))
            background = GradientDrawable().apply {
                setColor(Color.rgb(10, 14, 21))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.rgb(52, 88, 118))
            }
        }
        val spinner = ProgressBar(context).apply {
            isIndeterminate = true
        }
        runningContainer.addView(
            spinner,
            LinearLayout.LayoutParams(dp(32), dp(32)).apply { marginEnd = dp(14) }
        )
        runningStatusText = TextView(context).apply {
            tag = "audio_benchmark_running_text"
            text = "Testing audio headroom on a background thread...\nGameplay is paused until calibration finishes."
            typeface = pixelTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.rgb(222, 238, 255))
            setLineSpacing(dp(3).toFloat(), 1.0f)
        }
        runningContainer.addView(
            runningStatusText,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        card.addView(runningContainer)

        // --- 3. Results Review Section ---
        resultsContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            tag = "audio_benchmark_results_section"
            visibility = View.GONE
        }

        resultsSummaryText = TextView(context).apply {
            tag = "audio_benchmark_results_summary"
            typeface = pixelTypeface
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

        toggleRawButton = Button(context).apply {
            tag = "audio_benchmark_toggle_raw_button"
            text = "Show Raw Numbers"
            contentDescription = "Toggle expandable raw benchmark numbers"
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.rgb(186, 226, 255))
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.rgb(28, 42, 62))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.rgb(78, 126, 172))
            }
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
            background = GradientDrawable().apply {
                setColor(Color.rgb(8, 12, 18))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.rgb(66, 98, 134))
            }
        }
        rawDetailsText = TextView(context).apply {
            tag = "audio_benchmark_raw_text"
            typeface = pixelTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.rgb(198, 224, 255))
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

        val resultActions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        applyButton = Button(context).apply {
            tag = "audio_benchmark_apply_button"
            text = "[ APPLY SELECTED ]"
            contentDescription = "Apply selected audio benchmark settings"
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.WHITE)
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.rgb(32, 126, 86))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.rgb(88, 220, 158))
            }
            setOnClickListener { onApplyClicked() }
        }
        keepCurrentButton = Button(context).apply {
            tag = "audio_benchmark_keep_current_button"
            text = "[ KEEP CURRENT ]"
            contentDescription = "Dismiss benchmark proposal without applying changes"
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.rgb(225, 232, 245))
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.rgb(54, 62, 78))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.rgb(122, 136, 162))
            }
            setOnClickListener { onDismissResultsClicked() }
        }
        resultActions.addView(
            applyButton,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.2f).apply { marginEnd = dp(10) }
        )
        resultActions.addView(
            keepCurrentButton,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        resultsContainer.addView(resultActions)
        card.addView(resultsContainer)

        val cardMaxWidthPx = dp(560).coerceAtLeast(320)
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

    fun render(state: AudioBenchmarkController.UiState) {
        lastRenderedState = state
        when (state) {
            is AudioBenchmarkController.UiState.Idle -> {
                overlayScrim.visibility = View.GONE
            }
            is AudioBenchmarkController.UiState.AwaitingConsent -> {
                titleText.text = AudioBenchmarkConsentCopy.TITLE
                consentBodyText.text = AudioBenchmarkConsentCopy.BODY
                proceedButton.text = AudioBenchmarkConsentCopy.PROCEED_BUTTON
                declineButton.text = AudioBenchmarkConsentCopy.DECLINE_BUTTON
                consentContainer.visibility = View.VISIBLE
                runningContainer.visibility = View.GONE
                resultsContainer.visibility = View.GONE
                overlayScrim.visibility = View.VISIBLE
                overlayScrim.bringToFront()
            }
            is AudioBenchmarkController.UiState.Running -> {
                titleText.text = "CALIBRATING AUDIO..."
                consentContainer.visibility = View.GONE
                runningContainer.visibility = View.VISIBLE
                resultsContainer.visibility = View.GONE
                overlayScrim.visibility = View.VISIBLE
                overlayScrim.bringToFront()
            }
            is AudioBenchmarkController.UiState.ReviewingResults -> {
                titleText.text = "PROPOSED AUDIO TWEAKS"
                consentContainer.visibility = View.GONE
                runningContainer.visibility = View.GONE
                resultsContainer.visibility = View.VISIBLE

                val proposal = state.proposal
                resultsSummaryText.text = if (proposal.metrics.stabilityPassed) {
                    "Stability check passed. Toggle each proposed change before applying."
                } else {
                    "Tight headroom detected. Safer defaults are recommended below."
                }

                changesListContainer.removeAllViews()
                for (change in proposal.changes) {
                    val row = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(10), dp(6), dp(10), dp(6))
                        background = GradientDrawable().apply {
                            setColor(Color.rgb(12, 16, 24))
                            cornerRadius = dp(6).toFloat()
                            setStroke(dp(1), Color.rgb(44, 58, 78))
                        }
                    }
                    val cb = CheckBox(context).apply {
                        tag = "audio_benchmark_toggle_${change.key.name.lowercase()}"
                        text = "${change.label}: ${change.recommendedDisplayValue}"
                        contentDescription = "Toggle ${change.label} change"
                        typeface = pixelBoldTypeface
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        setTextColor(Color.rgb(238, 246, 255))
                        minHeight = dp(48)
                        minimumHeight = dp(48)
                        isChecked = change.accepted
                        setOnCheckedChangeListener { _, isChecked ->
                            onToggleChange(change.key, isChecked)
                        }
                    }
                    row.addView(cb)

                    val reasonView = TextView(context).apply {
                        text = if (state.showRawNumbers) {
                            "${change.reason}\nRaw: ${change.rawValue}"
                        } else {
                            change.reason
                        }
                        typeface = pixelTypeface
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                        setTextColor(Color.rgb(166, 188, 214))
                        setPadding(dp(32), 0, dp(4), dp(2))
                    }
                    row.addView(reasonView)

                    changesListContainer.addView(
                        row,
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(6) }
                    )
                }

                toggleRawButton.text = if (state.showRawNumbers) "Hide Raw Numbers" else "Show Raw Numbers"
                rawDetailsBox.visibility = if (state.showRawNumbers) View.VISIBLE else View.GONE
                val m = proposal.metrics
                rawDetailsText.text = buildString {
                    appendLine("Workload: ${m.workloadId}")
                    appendLine("Callback period: ${"%.2f".format(m.callbackPeriodNs / 1_000_000.0)} ms")
                    appendLine("p95: ${"%.1f".format(m.p95PeriodRatio * 100f)}% (${"%.2f".format(m.p95ElapsedNs / 1_000_000.0)} ms)")
                    appendLine("p99: ${"%.1f".format(m.p99PeriodRatio * 100f)}% (${"%.2f".format(m.p99ElapsedNs / 1_000_000.0)} ms)")
                    appendLine("CPU utilization: ${"%.1f".format(m.cpuUtilizationRatio * 100f)}%")
                    appendLine("Underruns: ${m.underrunCount}")
                    append("Stable voices: ${m.stableTestedVoices} / advertised ${m.advertisedMaxVoices}")
                }

                overlayScrim.visibility = View.VISIBLE
                overlayScrim.bringToFront()
            }
        }
    }
}
