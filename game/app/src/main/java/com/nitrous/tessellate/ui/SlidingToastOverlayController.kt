package com.nitrous.tessellate.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.abs

/**
 * Minecraft-style sliding toast overlay anchored at top-right (TDD-035e §7).
 *
 * - Sharp pixel styling (no rounded corners), pixel accent title + monospace body.
 * - Slides in from top-right, slides out to right on timeout or dismiss.
 * - **Swipe right** dismisses the active toast AND clears all pending toasts (backlog clear).
 * - Tap-dismiss provides an accessible non-swipe alternative.
 * - Announces active toast on show for accessibility.
 * - Lives on the activity root container so it survives settings-screen close;
 *   call [onAppPauseOrRecreate] on pause/destroy.
 */
class SlidingToastOverlayController(
    private val context: Context,
    rootContainer: FrameLayout,
    private val toastManager: SlidingToastManager,
    pixelBoldTypeface: Typeface,
    monoTypeface: Typeface
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val dpFactor: Float = context.resources.displayMetrics.density
    private val touchSlop: Int = ViewConfiguration.get(context).scaledTouchSlop

    private fun dp(value: Int): Int = (value * dpFactor + 0.5f).toInt()

    val toastCard: LinearLayout
    val accentStripe: View
    val iconBadgeText: TextView
    val titleText: TextView
    val bodyText: TextView
    val actionHintText: TextView

    private var displayedId: Long = -1L
    private var topInsetPx: Int = 0
    private var rightInsetPx: Int = 0
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var isDragging: Boolean = false
    private var tickScheduled: Boolean = false

    private val tickRunnable = object : Runnable {
        override fun run() {
            tickScheduled = false
            val active = toastManager.drainAndTick()
            syncView(active)
            if (active != null || toastManager.pendingCount > 0) {
                scheduleTick(120L)
            }
        }
    }

    init {
        toastCard = LinearLayout(context).apply {
            tag = "sliding_toast_card"
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            minimumHeight = dp(48)
            elevation = dp(18).toFloat()
            background = GradientDrawable().apply {
                setColor(Color.argb(244, 22, 26, 34))
                cornerRadius = 0f // Zero rounded corners (TDD-035e §3.1 / RSO aesthetic)
                setStroke(dp(2), Color.rgb(74, 88, 108))
            }
        }

        accentStripe = View(context).apply {
            setBackgroundColor(Color.rgb(92, 196, 240))
        }
        toastCard.addView(
            accentStripe,
            LinearLayout.LayoutParams(dp(5), ViewGroup.LayoutParams.MATCH_PARENT)
        )

        iconBadgeText = TextView(context).apply {
            tag = "sliding_toast_icon_badge"
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            setTextColor(Color.rgb(220, 232, 248))
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = GradientDrawable().apply {
                setColor(Color.rgb(34, 42, 56))
                cornerRadius = 0f
                setStroke(dp(1), Color.rgb(74, 88, 108))
            }
        }
        toastCard.addView(
            iconBadgeText,
            LinearLayout.LayoutParams(dp(36), dp(36)).apply {
                gravity = Gravity.CENTER_VERTICAL
                marginStart = dp(10)
            }
        )

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(14), dp(8))
        }

        titleText = TextView(context).apply {
            tag = "sliding_toast_title"
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.rgb(245, 249, 255))
            gravity = Gravity.START
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        bodyText = TextView(context).apply {
            tag = "sliding_toast_body"
            typeface = monoTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.rgb(200, 214, 232))
            gravity = Gravity.START
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(dp(2).toFloat(), 1.0f)
        }
        actionHintText = TextView(context).apply {
            tag = "sliding_toast_action_hint"
            typeface = pixelBoldTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTextColor(Color.rgb(122, 206, 250))
            gravity = Gravity.START
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        textCol.addView(
            titleText,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(2) }
        )
        textCol.addView(
            bodyText,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        textCol.addView(
            actionHintText,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        )
        toastCard.addView(
            textCol,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )

        toastCard.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!isDragging && abs(dx) > touchSlop && abs(dx) > abs(dy)) {
                        isDragging = true
                    }
                    if (isDragging && dx > 0f) {
                        v.translationX = dx
                        v.alpha = (1f - (dx / dp(220).coerceAtLeast(1))).coerceIn(0.2f, 1f)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val dx = event.rawX - downX
                    if (isDragging && dx > dp(72)) {
                        // Swipe right: dismiss active AND clear all pending toasts (TDD-035e §7)
                        animateOutAndRun(v) {
                            toastManager.swipeRightDismissAndClearBacklog()
                            syncView(null)
                        }
                    } else if (!isDragging) {
                        // Accessible non-swipe alternative: tap-dismiss advances to next toast
                        v.performClick()
                        val next = toastManager.tapDismiss()
                        syncView(next)
                        if (next != null || toastManager.pendingCount > 0) scheduleTick(120L)
                    } else {
                        v.animate().translationX(0f).alpha(1f).setDuration(140L).start()
                    }
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.animate().translationX(0f).alpha(1f).setDuration(140L).start()
                    isDragging = false
                    true
                }
                else -> false
            }
        }

        val initialWidth = resolveCardWidth(rootContainer.resources.displayMetrics.widthPixels)
        val lp = FrameLayout.LayoutParams(initialWidth, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.END
            topMargin = dp(12)
            marginEnd = dp(12)
        }
        rootContainer.addView(toastCard, lp)

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            topInsetPx = sys.top
            rightInsetPx = sys.right
            val curLp = toastCard.layoutParams as FrameLayout.LayoutParams
            curLp.width = resolveCardWidth(v.width.takeIf { it > 0 } ?: v.resources.displayMetrics.widthPixels)
            curLp.topMargin = dp(12) + topInsetPx
            curLp.marginEnd = dp(12) + rightInsetPx
            toastCard.layoutParams = curLp
            insets
        }
    }

    private fun resolveCardWidth(containerWidthPx: Int): Int {
        val maxAllowed = (containerWidthPx - rightInsetPx - dp(24)).coerceAtLeast(dp(180))
        return minOf(dp(300), maxAllowed)
    }

    /** Call after enqueueing a toast from any thread to wake the main-thread drainer. */
    fun notifyEnqueued() {
        mainHandler.post {
            val active = toastManager.drainAndTick()
            syncView(active)
            if (active != null || toastManager.pendingCount > 0) {
                scheduleTick(120L)
            }
        }
    }

    /** Clears queued/active toasts on app pause or activity recreate (TDD-035e §7). */
    fun onAppPauseOrRecreate() {
        mainHandler.removeCallbacks(tickRunnable)
        tickScheduled = false
        toastManager.onAppPauseOrRecreate()
        syncView(null)
    }

    private fun scheduleTick(delayMs: Long) {
        if (!tickScheduled) {
            tickScheduled = true
            mainHandler.postDelayed(tickRunnable, delayMs)
        }
    }

    private fun animateOutAndRun(view: View, onEnd: () -> Unit) {
        view.animate()
            .translationX(dp(340).toFloat())
            .alpha(0f)
            .setDuration(180L)
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    view.animate().setListener(null)
                    view.translationX = 0f
                    view.alpha = 1f
                    onEnd()
                }
            })
            .start()
    }

    private fun syncView(msg: ToastMessage?) {
        if (msg == null) {
            if (toastCard.visibility == View.VISIBLE && displayedId != -1L) {
                displayedId = -1L
                animateOutAndRun(toastCard) {
                    toastCard.visibility = View.GONE
                }
            } else {
                toastCard.visibility = View.GONE
            }
            return
        }
        if (msg.id == displayedId) return
        displayedId = msg.id

        accentStripe.setBackgroundColor(accentColorFor(msg.kind))
        val icon = msg.icon
        if (icon != null) {
            iconBadgeText.visibility = View.VISIBLE
            iconBadgeText.text = when (icon.type) {
                ToastIconType.TEXTURE -> "TEX"
                ToastIconType.BLOCK -> "BLK"
                ToastIconType.MODEL -> "MOD"
            }
            iconBadgeText.contentDescription = if (icon.isModelPending) {
                "Model icon pending (${icon.ref})"
            } else {
                "${icon.type.wireName} icon (${icon.ref})"
            }
        } else {
            iconBadgeText.visibility = View.GONE
        }

        titleText.text = msg.title
        bodyText.text = msg.body
        bodyText.visibility = if (msg.body.isBlank()) View.GONE else View.VISIBLE

        val hintParts = ArrayList<String>(2)
        msg.action?.let { hintParts.add("[ ${it.label.uppercase()} ]") }
        if (msg.sticky) hintParts.add("PINNED")
        if (hintParts.isNotEmpty()) {
            actionHintText.visibility = View.VISIBLE
            actionHintText.text = hintParts.joinToString(" · ")
        } else {
            actionHintText.visibility = View.GONE
        }

        toastCard.contentDescription = "${msg.announcementText()}. Tap to dismiss, or swipe right to dismiss all."

        toastCard.animate().setListener(null).cancel()
        toastCard.visibility = View.VISIBLE
        toastCard.bringToFront()
        toastCard.requestLayout()
        val slideOffset = (toastCard.layoutParams?.width?.takeIf { it > 0 } ?: dp(300)).toFloat() + dp(40)
        toastCard.translationX = slideOffset
        toastCard.alpha = 0f
        toastCard.animate()
            .translationX(0f)
            .alpha(1f)
            .setDuration(220L)
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    toastCard.translationX = 0f
                    toastCard.alpha = 1f
                }

                override fun onAnimationEnd(animation: Animator) {
                    toastCard.animate().setListener(null)
                    toastCard.translationX = 0f
                    toastCard.alpha = 1f
                }
            })
            .start()

        toastCard.announceForAccessibility(msg.announcementText())
    }

    private fun accentColorFor(kind: ToastKind): Int = when (kind) {
        ToastKind.ACHIEVEMENT -> Color.rgb(245, 198, 76)
        ToastKind.RECIPE_UNLOCK -> Color.rgb(92, 220, 146)
        ToastKind.WARNING -> Color.rgb(242, 138, 72)
        ToastKind.SETTINGS -> Color.rgb(92, 196, 240)
        ToastKind.INFO -> Color.rgb(168, 192, 224)
    }
}
