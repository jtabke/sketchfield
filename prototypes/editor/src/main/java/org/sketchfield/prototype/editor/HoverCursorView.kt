package org.sketchfield.prototype.editor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot

/**
 * Lightweight, non-touchable overlay that renders a crisp monochrome Wacom/EMR
 * hover cursor (exact eraser radius ring or precision crosshair/ring) without
 * disturbing BOOX TouchHelper raw-drawing surfaces.
 */
internal class HoverCursorView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {
    enum class Style { NONE, ERASER, PARTIAL_ERASER, PRECISION }

    private val density = resources.displayMetrics.density
    private val moveThresholdPx = 2f * density
    private var visibleCursor = false
    private var cursorX = 0f
    private var cursorY = 0f
    private var cursorRadius = 8f * density
    private var cursorStyle = Style.NONE

    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
        strokeWidth = 3f * density
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.rgb(23, 23, 23)
        strokeWidth = 1.4f * density
    }
    private val centerDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.rgb(23, 23, 23)
    }

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun clear() {
        if (!visibleCursor) return
        val oldX = cursorX
        val oldY = cursorY
        val oldR = cursorRadius
        visibleCursor = false
        invalidateLocal(oldX, oldY, oldR)
    }

    fun update(event: MotionEvent, style: Style, radiusPx: Float) {
        if (style == Style.NONE) {
            clear()
            return
        }
        val tool = event.getToolType(0)
        if (tool != MotionEvent.TOOL_TYPE_STYLUS && tool != MotionEvent.TOOL_TYPE_ERASER) {
            clear()
            return
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_EXIT -> clear()
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                val x = event.x
                val y = event.y
                val r = radiusPx.coerceIn(5f * density, 32f * density)
                if (visibleCursor &&
                    cursorStyle == style &&
                    kotlin.math.abs(r - cursorRadius) < 0.5f &&
                    hypot((x - cursorX).toDouble(), (y - cursorY).toDouble()) < moveThresholdPx) {
                    return
                }
                val hadOld = visibleCursor
                val oldX = cursorX
                val oldY = cursorY
                val oldR = cursorRadius
                visibleCursor = true
                cursorX = x
                cursorY = y
                cursorRadius = r
                cursorStyle = style
                if (hadOld) invalidateLocal(oldX, oldY, oldR)
                invalidateLocal(x, y, r)
            }
        }
    }

    @Suppress("DEPRECATION") // Targeted dirty rect minimizes E Ink surface invalidation.
    private fun invalidateLocal(cx: Float, cy: Float, r: Float) {
        val pad = (r + 8f * density).toInt()
        invalidate(
            (cx - pad).toInt().coerceAtLeast(0),
            (cy - pad).toInt().coerceAtLeast(0),
            (cx + pad).toInt().coerceAtMost(width),
            (cy + pad).toInt().coerceAtMost(height),
        )
    }

    override fun onDraw(canvas: Canvas) {
        if (!visibleCursor || cursorStyle == Style.NONE) return
        when (cursorStyle) {
            Style.ERASER -> {
                canvas.drawCircle(cursorX, cursorY, cursorRadius, haloPaint)
                canvas.drawCircle(cursorX, cursorY, cursorRadius, ringPaint)
                val cross = 3f * density
                canvas.drawLine(cursorX - cross, cursorY - cross, cursorX + cross, cursorY + cross, ringPaint)
                canvas.drawLine(cursorX + cross, cursorY - cross, cursorX - cross, cursorY + cross, ringPaint)
            }
            Style.PARTIAL_ERASER -> {
                canvas.drawCircle(cursorX, cursorY, cursorRadius, haloPaint)
                canvas.drawCircle(cursorX, cursorY, cursorRadius, ringPaint)
                canvas.drawCircle(cursorX, cursorY, 2f * density, centerDotPaint)
            }
            Style.PRECISION -> {
                val r = cursorRadius.coerceAtMost(10f * density)
                canvas.drawCircle(cursorX, cursorY, r, haloPaint)
                canvas.drawCircle(cursorX, cursorY, r, ringPaint)
                canvas.drawCircle(cursorX, cursorY, 1.5f * density, centerDotPaint)
            }
            Style.NONE -> Unit
        }
    }
}
