package org.sketchfield.prototype.editor

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import org.sketchfield.core.canvas.Viewport
import org.sketchfield.core.document.DocumentText

/** Shared Android canvas renderer for world-space DocumentText labels. */
internal class CanvasTexts(private val camera: Viewport) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.SANS_SERIF
        textAlign = Paint.Align.LEFT
    }

    fun draw(canvas: Canvas, texts: List<DocumentText>, layerId: Long) {
        if (texts.isEmpty()) return
        val scale = camera.scale.toFloat()
        val angleDeg = Math.toDegrees(camera.angle).toFloat()
        for (item in texts) {
            if (item.layerId != layerId) continue
            val vx = camera.viewX(item.x, item.y)
            val vy = camera.viewY(item.y, item.x)
            val viewSize = (item.fontSize * scale).coerceAtLeast(1f)
            paint.color = opaqueInkArgb(item.color)
            paint.textSize = viewSize
            val lineStep = viewSize * DocumentText.LINE_HEIGHT_FACTOR.toFloat()
            val lines = item.text.split('\n')
            val save = if (angleDeg != 0f) {
                canvas.save().also { canvas.rotate(angleDeg, vx, vy) }
            } else -1
            try {
                // Anchor (vx, vy) is top-left of the text block; first baseline sits at vy + viewSize.
                var baseline = vy + viewSize
                for (line in lines) {
                    if (line.isNotEmpty()) canvas.drawText(line, vx, baseline, paint)
                    baseline += lineStep
                }
            } finally {
                if (save != -1) canvas.restoreToCount(save)
            }
        }
    }
}
