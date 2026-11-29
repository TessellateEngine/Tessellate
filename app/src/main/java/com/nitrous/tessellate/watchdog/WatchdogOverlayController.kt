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
    private val onCloseClicked: () -> Unit
) {
    val overlayScrim: FrameLayout
    val badgeText: TextView
    val titleText: TextView
    val messageText: TextView
    val detailText: TextView
    val replaceButton: Button
    val replaceCaptionText: TextView
    val closeButton: Button
    val closeCaptionText: TextView

    var currentIssue: WatchdogIssue? = null
        private set

    val isVisible: Boolean
        get() = overlayScrim.visibility == View.VISIBLE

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
                cornerRadius = dp(12).toFloat()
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
                cornerRadius = dp(6).toFloat()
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

        val terminalBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.rgb(10, 14, 21))
                cornerRadius = dp(8).toFloat()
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

        card.addView(
            terminalBox,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(16) }
        )

        val actionsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }

        val replaceColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        replaceButton = Button(context).apply {
            tag = "watchdog_replace_button"
            text = context.getString(R.string.watchdog_replace_label)
            contentDescription = context.getString(R.string.watchdog_replace_desc)
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(Color.WHITE)
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.rgb(34, 128, 86))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.rgb(88, 218, 156))
            }
            setOnClickListener {
                currentIssue?.let { issue -> onReplaceClicked(issue) }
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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(Color.rgb(255, 224, 224))
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.rgb(102, 34, 42))
                cornerRadius = dp(8).toFloat()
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
            replaceColumn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.35f).apply {
                marginEnd = dp(10)
            }
        )
        actionsRow.addView(
            closeColumn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f)
        )
        card.addView(actionsRow)

        val cardMaxWidthPx = dp(480).coerceAtLeast(320)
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

        rootContainer.addView(
            overlayScrim,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
    }

    fun show(issue: WatchdogIssue) {
        currentIssue = issue
        titleText.text = issue.title
        messageText.text = issue.formatTerminalMessage()
        detailText.text = issue.detailText
        replaceButton.text = issue.replaceButtonLabel
        replaceCaptionText.text = issue.replaceDescription
        closeButton.text = issue.closeButtonLabel
        closeCaptionText.text = issue.closeDescription
        overlayScrim.visibility = View.VISIBLE
        overlayScrim.bringToFront()
    }

    fun hide() {
        currentIssue = null
        overlayScrim.visibility = View.GONE
    }
}
