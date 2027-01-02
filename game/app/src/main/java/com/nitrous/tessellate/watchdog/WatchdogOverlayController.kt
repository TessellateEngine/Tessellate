package com.nitrous.tessellate.watchdog

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.nitrous.tessellate.R

/**
 * High-contrast dark diagnostic overlay displayed on top of [MainActivity]'s root container
 * whenever [StartupWatchdog] detects a malformed startup file or loading screen freeze.
 */
class WatchdogOverlayController(
    private val context: Context,
    rootContainer: FrameLayout,
    pixelTypeface: Typeface,
    pixelBoldTypeface: Typeface,
    private val onReplaceClicked: (WatchdogIssue) -> Unit,
    private val onCloseClicked: () -> Unit,
    private val onActionClicked: ((WatchdogIssue, RecoveryAction) -> Unit)? = null,
    private val diagnosticsProvider: (() -> StartupDiagnosticsReport)? = null,
    private val onRestartNormalClicked: (() -> Unit)? = null
) {
    val overlayScrim: FrameLayout
    val badgeText: TextView
    val titleText: TextView
    val messageText: TextView
    val policyMetaText: TextView
    val detailText: TextView
    val replaceColumn: LinearLayout
    val waitButton: Button
    val retryButton: Button
    val replaceButton: Button
    val replaceCaptionText: TextView
    val closeButton: Button
    val closeCaptionText: TextView
    val restoreBackupButton: Button
    val safeModeButton: Button
    val diagnosticsButton: Button

    val diagnosticsPanel: LinearLayout
    val diagnosticsText: TextView
    val diagnosticsBackButton: Button

    val safeModeBanner: LinearLayout
    val safeModeBannerText: TextView
    val safeModeDiagnosticsButton: Button
    val safeModeRestartNormalButton: Button

    var currentIssue: WatchdogIssue? = null
        private set

    val isVisible: Boolean
        get() = overlayScrim.visibility == View.VISIBLE

    val isSafeModeBannerVisible: Boolean
        get() = safeModeBanner.visibility == View.VISIBLE

    private val cardBodyContainer: LinearLayout

    init {
        val density = context.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density + 0.5f).toInt()

        overlayScrim = FrameLayout(context).apply {
            tag = "watchdog_overlay"
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            setBackgroundColor(Color.argb(228, 8, 11, 16))
            setPadding(dp(20), dp(20), dp(20), dp(20))
        }

        ViewCompat.setOnApplyWindowInsetsListener(overlayScrim) { view, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(
                dp(20) + sys.left,
                dp(20) + sys.top,
                dp(20) + sys.right,
                dp(20) + sys.bottom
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
            tag = "watchdog_card"
            setPadding(dp(22), dp(20), dp(22), dp(20))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.rgb(26, 31, 42), Color.rgb(16, 20, 28))
            ).apply {
                cornerRadius = 0f // Zero rounded corners (TDD-036 §7)
                setStroke(dp(2), Color.rgb(224, 82, 82))
            }
            elevation = dp(14).toFloat()
        }

        badgeText = TextView(context).apply {
            tag = "watchdog_badge"
            text = context.getString(R.string.watchdog_badge)
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.rgb(255, 198, 198))
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = GradientDrawable().apply {
                setColor(Color.argb(210, 125, 32, 42))
                cornerRadius = 0f // Zero rounded corners (TDD-036 §7)
                setStroke(dp(1), Color.rgb(235, 105, 105))
            }
        }
        card.addView(
            badgeText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        )

        titleText = TextView(context).apply {
            tag = "watchdog_title"
            text = context.getString(R.string.watchdog_title_froze)
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTextColor(Color.rgb(255, 108, 108))
            letterSpacing = 0.04f
        }
        card.addView(
            titleText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        )

        cardBodyContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        val terminalBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.rgb(10, 14, 21))
                cornerRadius = 0f // Zero rounded corners (TDD-036 §7)
                setStroke(dp(1), Color.rgb(52, 65, 88))
            }
        }

        messageText = TextView(context).apply {
            tag = "watchdog_message"
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(Color.rgb(245, 248, 255))
            setLineSpacing(dp(4).toFloat(), 1.0f)
        }
        terminalBox.addView(messageText)

        policyMetaText = TextView(context).apply {
            tag = "watchdog_policy_meta"
            typeface = pixelTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.rgb(235, 204, 128))
            setLineSpacing(dp(2).toFloat(), 1.0f)
        }
        terminalBox.addView(
            policyMetaText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        )

        detailText = TextView(context).apply {
            tag = "watchdog_detail"
            typeface = pixelTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.rgb(168, 184, 210))
            setLineSpacing(dp(3).toFloat(), 1.0f)
        }
        terminalBox.addView(
            detailText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        )

        cardBodyContainer.addView(
            terminalBox,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        )

        val actionsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }

        waitButton = Button(context).apply {
            tag = "watchdog_wait_button"
            text = context.getString(R.string.watchdog_wait_label)
            contentDescription = context.getString(R.string.watchdog_wait_desc)
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.WHITE)
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            visibility = View.GONE
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.rgb(44, 96, 146))
                cornerRadius = 0f
                setStroke(dp(1), Color.rgb(112, 178, 240))
            }
            setOnClickListener {
                currentIssue?.let { issue ->
                    onActionClicked?.invoke(issue, RecoveryAction.WAIT)
                }
            }
        }

        retryButton = Button(context).apply {
            tag = "watchdog_retry_button"
            text = context.getString(R.string.watchdog_retry_label)
            contentDescription = context.getString(R.string.watchdog_retry_desc)
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.WHITE)
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            visibility = View.GONE
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.rgb(34, 128, 86))
                cornerRadius = 0f
                setStroke(dp(1), Color.rgb(88, 218, 156))
            }
            setOnClickListener {
                currentIssue?.let { issue ->
                    onActionClicked?.invoke(issue, RecoveryAction.RETRY)
                }
            }
        }

        replaceColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        replaceButton = Button(context).apply {
            tag = "watchdog_replace_button"
            text = context.getString(R.string.watchdog_replace_label)
            contentDescription = context.getString(R.string.watchdog_replace_desc)
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.WHITE)
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.rgb(34, 128, 86))
                cornerRadius = 0f
                setStroke(dp(1), Color.rgb(88, 218, 156))
            }
            setOnClickListener {
                currentIssue?.let { issue ->
                    val replaceAction = replaceActionFor(issue)
                    if (onActionClicked != null && replaceAction != null) {
                        onActionClicked.invoke(issue, replaceAction)
                    } else {
                        onReplaceClicked(issue)
                    }
                }
            }
        }
        replaceColumn.addView(
            replaceButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        replaceCaptionText = TextView(context).apply {
            tag = "watchdog_replace_caption"
            text = context.getString(R.string.watchdog_replace_desc)
            typeface = pixelTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.rgb(156, 224, 188))
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), dp(6), dp(4), 0)
        }
        replaceColumn.addView(replaceCaptionText)

        val closeColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        closeButton = Button(context).apply {
            tag = "watchdog_close_button"
            text = context.getString(R.string.watchdog_close_label)
            contentDescription = context.getString(R.string.watchdog_close_desc)
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.rgb(255, 224, 224))
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.rgb(102, 34, 42))
                cornerRadius = 0f
                setStroke(dp(1), Color.rgb(218, 92, 106))
            }
            setOnClickListener { onCloseClicked() }
        }
        closeColumn.addView(
            closeButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        closeCaptionText = TextView(context).apply {
            tag = "watchdog_close_caption"
            text = context.getString(R.string.watchdog_close_desc)
            typeface = pixelTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.rgb(225, 168, 175))
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), dp(6), dp(4), 0)
        }
        closeColumn.addView(closeCaptionText)

        actionsRow.addView(
            waitButton,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f).apply {
                marginEnd = dp(8)
            }
        )
        actionsRow.addView(
            retryButton,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f).apply {
                marginEnd = dp(8)
            }
        )
        actionsRow.addView(
            closeColumn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f)
        )
        cardBodyContainer.addView(actionsRow)
        cardBodyContainer.addView(
            replaceColumn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        )

        val secondaryRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        restoreBackupButton = Button(context).apply {
            tag = "watchdog_restore_backup_button"
            text = context.getString(R.string.watchdog_restore_backup_label)
            contentDescription = context.getString(R.string.watchdog_restore_backup_desc)
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.WHITE)
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            visibility = View.GONE
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.rgb(42, 98, 162))
                cornerRadius = 0f // Zero rounded corners (TDD-036 §7)
                setStroke(dp(1), Color.rgb(112, 178, 245))
            }
            setOnClickListener {
                currentIssue?.let { issue ->
                    onActionClicked?.invoke(issue, RecoveryAction.RESTORE_SETTINGS_BACKUP)
                }
            }
        }

        safeModeButton = Button(context).apply {
            tag = "watchdog_safe_mode_button"
            text = context.getString(R.string.watchdog_safe_mode_label)
            contentDescription = context.getString(R.string.watchdog_safe_mode_desc)
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.rgb(255, 242, 196))
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            visibility = View.GONE
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.rgb(138, 92, 24))
                cornerRadius = 0f // Zero rounded corners (TDD-036 §7)
                setStroke(dp(1), Color.rgb(245, 190, 78))
            }
            setOnClickListener {
                currentIssue?.let { issue ->
                    onActionClicked?.invoke(issue, RecoveryAction.ENTER_SAFE_MODE)
                }
            }
        }

        diagnosticsButton = Button(context).apply {
            tag = "watchdog_diagnostics_button"
            text = context.getString(R.string.watchdog_diagnostics_label)
            contentDescription = context.getString(R.string.watchdog_diagnostics_desc)
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.rgb(210, 226, 255))
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            visibility = View.GONE
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.rgb(42, 52, 74))
                cornerRadius = 0f // Zero rounded corners (TDD-036 §7)
                setStroke(dp(1), Color.rgb(116, 138, 178))
            }
            setOnClickListener {
                val report = diagnosticsProvider?.invoke()
                if (report != null) {
                    showDiagnostics(report)
                }
            }
        }

        secondaryRow.addView(
            restoreBackupButton,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) }
        )
        secondaryRow.addView(
            safeModeButton,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) }
        )
        secondaryRow.addView(
            diagnosticsButton,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        cardBodyContainer.addView(
            secondaryRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        )
        card.addView(cardBodyContainer)

        diagnosticsPanel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            tag = "watchdog_diagnostics_panel"
            visibility = View.GONE
        }
        val diagScroll = ScrollView(context).apply {
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.rgb(10, 14, 21))
                cornerRadius = 0f // Zero rounded corners (TDD-036 §7)
                setStroke(dp(1), Color.rgb(66, 92, 136))
            }
        }
        diagnosticsText = TextView(context).apply {
            tag = "watchdog_diagnostics_text"
            typeface = pixelTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.rgb(218, 232, 255))
            setLineSpacing(dp(2).toFloat(), 1.0f)
        }
        diagScroll.addView(diagnosticsText)
        diagnosticsPanel.addView(
            diagScroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(210)
            ).apply { bottomMargin = dp(10) }
        )
        diagnosticsBackButton = Button(context).apply {
            tag = "watchdog_diagnostics_back_button"
            text = context.getString(R.string.watchdog_diagnostics_back)
            contentDescription = context.getString(R.string.watchdog_diagnostics_back)
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.WHITE)
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            background = GradientDrawable().apply {
                setColor(Color.rgb(48, 66, 96))
                cornerRadius = 0f // Zero rounded corners (TDD-036 §7)
            }
            setOnClickListener { closeDiagnosticsPanel() }
        }
        diagnosticsPanel.addView(
            diagnosticsBackButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        card.addView(diagnosticsPanel)

        val cardMaxWidthPx = dp(520).coerceAtLeast(320)
        val cardParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        )
        centerWrapper.addView(card, cardParams)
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

        // Persistent non-blocking Safe Mode status banner anchored top-left
        safeModeBanner = LinearLayout(context).apply {
            tag = "safe_mode_banner"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(10), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.argb(228, 96, 60, 14))
                cornerRadius = 0f // Zero rounded corners (TDD-036 §7)
                setStroke(dp(1), Color.rgb(245, 188, 66))
            }
            elevation = dp(8).toFloat()
        }
        safeModeBannerText = TextView(context).apply {
            tag = "safe_mode_banner_text"
            text = context.getString(R.string.safe_mode_banner_title)
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.rgb(255, 240, 188))
            setPadding(dp(2), 0, dp(8), 0)
        }
        safeModeDiagnosticsButton = Button(context).apply {
            tag = "safe_mode_diagnostics_button"
            text = context.getString(R.string.safe_mode_diagnostics)
            contentDescription = context.getString(R.string.safe_mode_diagnostics)
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.WHITE)
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            minWidth = dp(48)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.rgb(52, 72, 108))
                cornerRadius = 0f // Zero rounded corners (TDD-036 §7)
            }
            setOnClickListener {
                diagnosticsProvider?.invoke()?.let { showDiagnostics(it) }
            }
        }
        safeModeRestartNormalButton = Button(context).apply {
            tag = "safe_mode_restart_normal_button"
            text = context.getString(R.string.safe_mode_restart_normal)
            contentDescription = context.getString(R.string.safe_mode_restart_normal)
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.WHITE)
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            minWidth = dp(48)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.rgb(36, 124, 84))
                cornerRadius = 0f // Zero rounded corners (TDD-036 §7)
            }
            setOnClickListener {
                onRestartNormalClicked?.invoke()
            }
        }
        safeModeBanner.addView(safeModeBannerText)
        safeModeBanner.addView(
            safeModeDiagnosticsButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
        )
        safeModeBanner.addView(
            safeModeRestartNormalButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        rootContainer.addView(
            safeModeBanner,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            ).apply {
                leftMargin = dp(10)
                topMargin = dp(8)
            }
        )

        rootContainer.addView(
            overlayScrim,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
    }

    private fun replaceActionFor(issue: WatchdogIssue): RecoveryAction? {
        val actions = issue.supportedActions
        return when {
            RecoveryAction.REPLACE_WITH_REPAIRED in actions -> RecoveryAction.REPLACE_WITH_REPAIRED
            RecoveryAction.REBUILD_CACHE in actions -> RecoveryAction.REBUILD_CACHE
            else -> null
        }
    }

    fun show(issue: WatchdogIssue) {
        currentIssue = issue
        diagnosticsPanel.visibility = View.GONE
        cardBodyContainer.visibility = View.VISIBLE
        badgeText.text = context.getString(R.string.watchdog_badge)
        titleText.text = issue.title
        messageText.text = issue.formatTerminalMessage()
        policyMetaText.text = issue.formatPolicySummary()
        detailText.text = issue.detailText

        waitButton.visibility =
            if (RecoveryAction.WAIT in issue.supportedActions) View.VISIBLE else View.GONE
        retryButton.visibility =
            if (RecoveryAction.RETRY in issue.supportedActions) View.VISIBLE else View.GONE

        val replaceAction = replaceActionFor(issue)
        replaceColumn.visibility = if (replaceAction != null) View.VISIBLE else View.GONE
        replaceButton.text = issue.replaceButtonLabel
        replaceCaptionText.text = issue.replaceDescription
        closeButton.visibility =
            if (RecoveryAction.CLOSE_APP in issue.supportedActions) View.VISIBLE else View.GONE
        closeButton.text = issue.closeButtonLabel
        closeCaptionText.text = issue.closeDescription

        restoreBackupButton.visibility =
            if (RecoveryAction.RESTORE_SETTINGS_BACKUP in issue.supportedActions) View.VISIBLE else View.GONE
        safeModeButton.visibility =
            if (RecoveryAction.ENTER_SAFE_MODE in issue.supportedActions) View.VISIBLE else View.GONE
        diagnosticsButton.visibility =
            if (RecoveryAction.OPEN_DIAGNOSTICS in issue.supportedActions && diagnosticsProvider != null) {
                View.VISIBLE
            } else {
                View.GONE
            }

        overlayScrim.visibility = View.VISIBLE
        overlayScrim.bringToFront()
    }

    fun showDiagnostics(report: StartupDiagnosticsReport) {
        titleText.text = context.getString(R.string.watchdog_diagnostics_title)
        diagnosticsText.text = report.formatPlainText()
        cardBodyContainer.visibility = View.GONE
        diagnosticsPanel.visibility = View.VISIBLE
        overlayScrim.visibility = View.VISIBLE
        overlayScrim.bringToFront()
    }

    fun closeDiagnosticsPanel() {
        val issue = currentIssue
        if (issue != null) {
            show(issue)
        } else {
            hide()
        }
    }

    fun updateSafeModeBanner(config: SafeModeConfig) {
        if (config.enabled) {
            val bypassedCount = config.describeBypassedFeatures().size
            safeModeBannerText.text = "SAFE MODE ($bypassedCount bypassed)"
            safeModeBanner.visibility = View.VISIBLE
            if (!isVisible) {
                safeModeBanner.bringToFront()
            }
        } else {
            safeModeBanner.visibility = View.GONE
        }
    }

    fun hide() {
        currentIssue = null
        diagnosticsPanel.visibility = View.GONE
        cardBodyContainer.visibility = View.VISIBLE
        overlayScrim.visibility = View.GONE
    }
}
