package org.sketchfield.prototype.editor

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import java.util.Locale
import org.sketchfield.core.canvas.CanvasScale
import org.sketchfield.core.canvas.RulerGuide
import org.sketchfield.core.canvas.Viewport
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** High-contrast monochrome E Ink straightedge ruler overlay with live scale ticks & angle pill. */
internal class CanvasRuler(private val camera: Viewport) {
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xEBF7F7F7.toInt()
        style = Paint.Style.FILL
    }
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF171717.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2.4f
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF404040.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 1.4f
    }
    private val pillFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val pillStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF171717.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 1.8f
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF171717.toInt()
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
        textSize = 22f
    }
    private val bodyRect = RectF()
    private val pillRect = RectF()

    fun draw(canvas: Canvas, ruler: RulerGuide, scale: CanvasScale = CanvasScale.PIXELS) {
        if (!ruler.visible) return
        val cx = ruler.cx.toFloat()
        val cy = ruler.cy.toFloat()
        val hw = ruler.halfWidthPx.toFloat()
        val hl = ruler.halfLengthPx.toFloat()
        val deg = Math.toDegrees(ruler.angleRad).toFloat()

        val save = canvas.save()
        try {
            canvas.translate(cx, cy)
            canvas.rotate(deg)
            bodyRect.set(-hl, -hw, hl, hw)
            canvas.drawRect(bodyRect, bodyPaint)
            // Crisp top & bottom straightedge rails
            canvas.drawLine(-hl, -hw, hl, -hw, edgePaint)
            canvas.drawLine(-hl, hw, hl, hw, edgePaint)

            // Crisp world-scaled tick marks along both edges (minor / medium / major every 10 / 50 / 100 world units)
            val stepWorld = chooseTickStep(camera.scale)
            val stepPx = (stepWorld * camera.scale).toFloat().coerceAtLeast(8f)
            val maxTicks = ceil(hl / stepPx).toInt().coerceAtMost(240)
            for (k in -maxTicks..maxTicks) {
                val tx = k * stepPx
                val tickLen = when {
                    k % 10 == 0 -> hw * 0.42f
                    k % 5 == 0 -> hw * 0.28f
                    else -> hw * 0.16f
                }
                canvas.drawLine(tx, -hw, tx, -hw + tickLen, tickPaint)
                canvas.drawLine(tx, hw, tx, hw - tickLen, tickPaint)
            }

            // Center angle readout badge (+ calibrated unit symbol when active)
            val degText = String.format(Locale.ROOT, "%.1f°", ruler.displayDegrees())
            val label = if (scale == CanvasScale.PIXELS) degText else "$degText · ${scale.symbol}"
            val badgeW = if (scale == CanvasScale.PIXELS) 92f else 128f
            val badgeH = 38f
            pillRect.set(-badgeW * 0.5f, -badgeH * 0.5f, badgeW * 0.5f, badgeH * 0.5f)
            canvas.drawRoundRect(pillRect, 19f, 19f, pillFillPaint)
            canvas.drawRoundRect(pillRect, 19f, 19f, pillStrokePaint)
            val textY = -(textPaint.descent() + textPaint.ascent()) * 0.5f
            canvas.drawText(label, 0f, textY, textPaint)

            // 1-tap `×` close button right beside the angle badge
            val closeX = RulerGuide.CLOSE_BTN_OFFSET_X.toFloat() + (if (scale == CanvasScale.PIXELS) 0f else 18f)
            val closeR = RulerGuide.CLOSE_BTN_RADIUS.toFloat()
            canvas.drawCircle(closeX, 0f, closeR, pillFillPaint)
            canvas.drawCircle(closeX, 0f, closeR, pillStrokePaint)
            val arm = closeR * 0.38f
            canvas.drawLine(closeX - arm, -arm, closeX + arm, arm, edgePaint)
            canvas.drawLine(closeX + arm, -arm, closeX - arm, arm, edgePaint)
        } finally {
            canvas.restoreToCount(save)
        }
    }

    private fun chooseTickStep(scale: Double): Double {
        var step = 10.0
        while (step * scale < 10.0) step *= 2.0
        while (step * scale > 40.0 && step > 2.5) step *= 0.5
        return floor(step).coerceAtLeast(1.0)
    }
}
