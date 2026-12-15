package org.sketchfield.prototype.editor

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import kotlin.math.roundToInt

/** Cached Geist typography weights and shared monochrome E Ink tile backgrounds. */
internal object EInkTheme {
    @Volatile private var cachedRegular: Typeface? = null
    @Volatile private var cachedMedium: Typeface? = null
    @Volatile private var cachedSemibold: Typeface? = null
    @Volatile private var cachedBold: Typeface? = null

    private fun baseFont(context: Context): Typeface = context.resources.getFont(R.font.geist)

    fun regular(context: Context): Typeface =
        cachedRegular ?: Typeface.create(baseFont(context), 400, false).also { cachedRegular = it }

    fun medium(context: Context): Typeface =
        cachedMedium ?: Typeface.create(baseFont(context), 500, false).also { cachedMedium = it }

    fun semibold(context: Context): Typeface =
        cachedSemibold ?: Typeface.create(baseFont(context), 600, false).also { cachedSemibold = it }

    fun bold(context: Context): Typeface =
        cachedBold ?: Typeface.create(baseFont(context), 700, false).also { cachedBold = it }

    /** High-contrast monochrome selectable tile background tuned for E Ink focus/active states. */
    fun selectableTileBackground(context: Context, cornerDp: Int = 10): StateListDrawable {
        val radius = context.dp(cornerDp).toFloat()
        val ink = context.getColor(R.color.editor_ink)
        val paper = context.getColor(R.color.editor_paper)
        val divider = context.getColor(R.color.editor_divider)
        val pressed = context.getColor(R.color.editor_pressed)
        val activeFill = context.getColor(R.color.editor_active_fill)
        val stroke1 = context.dp(1).coerceAtLeast(1)
        val stroke15 = (context.resources.displayMetrics.density * 1.5f).roundToInt().coerceAtLeast(1)
        val stroke2 = context.dp(2).coerceAtLeast(1)

        fun shape(fill: Int, strokeWidth: Int, strokeColor: Int) = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fill)
            setStroke(strokeWidth, strokeColor)
            cornerRadius = radius
        }

        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), shape(pressed, stroke15, ink))
            addState(intArrayOf(android.R.attr.state_focused, android.R.attr.state_activated), shape(activeFill, stroke2, ink))
            addState(intArrayOf(android.R.attr.state_focused), shape(paper, stroke2, ink))
            addState(intArrayOf(android.R.attr.state_activated), shape(activeFill, stroke15, ink))
            addState(intArrayOf(), shape(paper, stroke1, divider))
        }
    }
}
