package org.sketchfield.prototype.editor

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import org.sketchfield.core.canvas.Viewport
import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.StrokeSample

/** BasicPen in sheet-local pixels, with one paint owned by the caller's thread. */
internal class CanvasPen(private val camera: Viewport) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        strokeCap = Paint.Cap.ROUND
    }

    fun draw(canvas: Canvas, samples: List<StrokeSample>, size: PenSize = PenSize.MEDIUM, breaks: Set<Int> = emptySet()) {
        fun x(p: StrokeSample) = camera.viewX(p.x, p.y)
        fun y(p: StrokeSample) = camera.viewY(p.y, p.x)
        BasicPen.replay(samples, size, breaks, dot = { p, width ->
            canvas.drawCircle(x(p), y(p), camera.viewLength(width * 0.5), paint)
        }, segment = { a, b, width ->
            paint.strokeWidth = camera.viewLength(width.toDouble())
            canvas.drawLine(x(a), y(a), x(b), y(b), paint)
        })
    }
}
