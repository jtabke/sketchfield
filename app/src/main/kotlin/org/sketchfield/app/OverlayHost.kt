package org.sketchfield.app

import android.content.Context
import android.graphics.Color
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
 */
class OverlayHost(
    context: Context,
    private val onVisibilityChanged: (visible: Boolean, dismissedCardRect: android.graphics.Rect?) -> Unit,
) : FrameLayout(context) {

    val isShowing: Boolean get() = childCount > 0
    private var activeCard: View? = null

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
    ) {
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
        activeCard = card

        val lp = LayoutParams(maxW, LayoutParams.WRAP_CONTENT, gravity).apply {
            setMargins(dp(marginStartDp), dp(marginTopDp), dp(marginEndDp), dp(marginBottomDp))
        }
        card.measure(
            MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST),
        )
        if (card.measuredHeight > maxH) lp.height = maxH
        // Notify host (closing BOOX raw-drawing lock) BEFORE showing the overlay card so
        // the card's first E Ink frame never fights an active hardware scribble lock.
        onVisibilityChanged(true, null)
        addView(card, lp)
        visibility = VISIBLE
        bringToFront()
    }

    fun dismiss(): Boolean {
        if (childCount == 0 && visibility != VISIBLE) return false
        val rect = activeCard?.let { c ->
            android.graphics.Rect(c.left, c.top, c.right, c.bottom).takeIf { !it.isEmpty }
        }
        activeCard = null
        removeAllViews()
        visibility = GONE
        onVisibilityChanged(false, rect)
        return true
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()
    private fun dp(v: Float): Int = (v * resources.displayMetrics.density).roundToInt()
}
