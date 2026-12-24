package org.sketchfield.app

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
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
    private val onVisibilityChanged: (Boolean) -> Unit,
) : FrameLayout(context) {

    val isShowing: Boolean get() = childCount > 0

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

        val card = FrameLayout(context).apply {
            isClickable = true // Taps inside the card do not dismiss.
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(Color.WHITE)
                setStroke(dp(1.5f).coerceAtLeast(2), Color.rgb(20, 20, 20))
            }
            val scroll = ScrollView(context).apply {
                overScrollMode = OVER_SCROLL_NEVER
                addView(content, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            }
            addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }

        val lp = LayoutParams(maxW, LayoutParams.WRAP_CONTENT, gravity).apply {
            setMargins(dp(marginStartDp), dp(marginTopDp), dp(marginEndDp), dp(marginBottomDp))
        }
        card.measure(
            MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST),
        )
        if (card.measuredHeight > maxH) lp.height = maxH
        addView(card, lp)

        visibility = VISIBLE
        bringToFront()
        onVisibilityChanged(true)
    }

    fun dismiss(): Boolean {
        if (childCount == 0 && visibility != VISIBLE) return false
        removeAllViews()
        visibility = GONE
        onVisibilityChanged(false)
        return true
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()
    private fun dp(v: Float): Int = (v * resources.displayMetrics.density).roundToInt()
}
