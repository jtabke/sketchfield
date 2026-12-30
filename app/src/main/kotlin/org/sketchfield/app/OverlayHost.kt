package org.sketchfield.app

import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ScrollView
import kotlin.math.roundToInt

/**
 * Single root-level overlay host inside the Activity's layout.
 * Replaces nested Android PopupWindows completely, making WindowManager BadTokenException
 * crashes structurally impossible across Layers, Brush Tune, Paper/Grid, and Notebook sheets.
 *
 * Uses an explicit [State] machine so chained sheet replacements (e.g. Layers -> Layer Actions ->
 * Rename) never double-fire visibility callbacks and always accumulate the full bounding rect for
 * clean regional E Ink anti-ghosting settle on final dismiss.
 */
class OverlayHost(
    context: Context,
    private val onVisibilityChanged: (visible: Boolean, dismissedCardRect: Rect?) -> Unit,
) : FrameLayout(context) {

    private sealed interface State {
        data object Hidden : State
        data class Showing(
            val card: View,
            val sessionBounds: Rect,
        ) : State
    }

    private var state: State = State.Hidden
    val isShowing: Boolean get() = state is State.Showing

    init {
        visibility = GONE
        isClickable = true
        setOnClickListener { dismiss() }
    }

    fun showCard(
        content: View,
        gravity: Int = Gravity.CENTER,
        maxWidthDp: Int = 380,
        marginStartDp: Int = 12,
        marginTopDp: Int = 56,
        marginEndDp: Int = 12,
        marginBottomDp: Int = 16,
        anchorView: View? = null,
    ) {
        val prevState = state
        val accumulated = Rect()
        if (prevState is State.Showing) {
            accumulated.set(prevState.sessionBounds)
            val prevRect = Rect(prevState.card.left, prevState.card.top, prevState.card.right, prevState.card.bottom)
            if (!prevRect.isEmpty) accumulated.union(prevRect)
        }

        removeAllViews()
        val maxW = minOf(dp(maxWidthDp), (resources.displayMetrics.widthPixels - dp(24)).coerceAtLeast(dp(220)))
        val maxH = (resources.displayMetrics.heightPixels * 0.80f).roundToInt()

        val shadowOff = dp(3)
        val radius = dp(10).toFloat()
        val hardShadow = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(Color.BLACK)
        }
        val surface = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(Color.WHITE)
            setStroke(dp(2f).coerceAtLeast(3), Color.BLACK)
        }
        val cardBg = LayerDrawable(arrayOf(hardShadow, surface)).apply {
            setLayerInset(0, shadowOff, shadowOff, 0, 0)
            setLayerInset(1, 0, 0, shadowOff, shadowOff)
        }

        val card = FrameLayout(context).apply {
            isClickable = true // Taps inside the card do not dismiss.
            background = cardBg
            setPadding(0, 0, shadowOff, shadowOff)
            val scroll = object : ScrollView(context) {
                // Eliminate Android's 100 ms ScrollView tap-timeout delay inside all E Ink popovers!
                override fun shouldDelayChildPressedState(): Boolean = false
            }.apply {
                overScrollMode = OVER_SCROLL_NEVER
                isScrollbarFadingEnabled = false
                addView(content, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            }
            addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }

        card.measure(
            MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST),
        )
        val cardH = card.measuredHeight.coerceAtMost(maxH)

        var resolvedGravity = gravity
        var topMarginPx = dp(marginTopDp)
        if (anchorView != null && anchorView.isAttachedToWindow && anchorView.height > 0) {
            val hostLoc = IntArray(2)
            val anchorLoc = IntArray(2)
            getLocationInWindow(hostLoc)
            anchorView.getLocationInWindow(anchorLoc)
            val anchorCenterY = (anchorLoc[1] - hostLoc[1]) + anchorView.height / 2
            val hostH = if (height > 0) height else resources.displayMetrics.heightPixels
            val minTop = dp(marginTopDp)
            val maxTop = (hostH - cardH - dp(marginBottomDp)).coerceAtLeast(minTop)
            topMarginPx = (anchorCenterY - cardH / 2).coerceIn(minTop, maxTop)
            resolvedGravity = (gravity and Gravity.RELATIVE_HORIZONTAL_GRAVITY_MASK) or Gravity.TOP
        }

        val lp = LayoutParams(maxW, LayoutParams.WRAP_CONTENT, resolvedGravity).apply {
            setMargins(dp(marginStartDp), topMarginPx, dp(marginEndDp), dp(marginBottomDp))
        }
        if (card.measuredHeight > maxH) lp.height = maxH

        state = State.Showing(card = card, sessionBounds = accumulated)
        // Notify host (closing BOOX raw-drawing lock) BEFORE showing the first overlay card so
        // the card's first E Ink frame never fights an active hardware scribble lock.
        if (prevState is State.Hidden) {
            onVisibilityChanged(true, null)
        }
        addView(card, lp)
        visibility = VISIBLE
        bringToFront()
    }

    fun dismiss(): Boolean {
        val showing = state as? State.Showing ?: return false
        val settleRect = Rect(showing.sessionBounds)
        val curRect = Rect(showing.card.left, showing.card.top, showing.card.right, showing.card.bottom)
        if (!curRect.isEmpty) settleRect.union(curRect)
        state = State.Hidden
        removeAllViews()
        visibility = GONE
        onVisibilityChanged(false, settleRect.takeIf { !it.isEmpty })
        return true
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()
    private fun dp(v: Float): Int = (v * resources.displayMetrics.density).roundToInt()
}
