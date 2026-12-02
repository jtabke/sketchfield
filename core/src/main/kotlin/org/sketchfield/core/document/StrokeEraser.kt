package org.sketchfield.core.document

import org.sketchfield.core.geometry.eraserSweepHitsSegment
import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.ink.StrokeSample

/** Pending whole-stroke erase. The sheet can hide the hits; the document changes only at commit. */
class StrokeEraser(private val document: StrokeDocument, private val radius: Double) {
    init { require(radius.isFinite() && radius >= 0.0) }

    private val hits = HashSet<Stroke>()
    private var hasPoint = false
    private var lastX = 0.0
    private var lastY = 0.0
    val hasHits: Boolean get() = hits.isNotEmpty()
    fun hides(stroke: Stroke): Boolean = stroke in hits

    /** Append a world position. The first is a tap; later positions sweep from the previous one. */
    fun moveTo(x: Double, y: Double): Boolean {
        require(x.isFinite() && y.isFinite())
        if (hasPoint && x == lastX && y == lastY) return false
        val fromX = if (hasPoint) lastX else x
        val fromY = if (hasPoint) lastY else y
        lastX = x
        lastY = y
        hasPoint = true

        val before = hits.size
        for (i in 0 until document.strokeCount) {
            val stroke = document[i]
            if (stroke !in hits && touches(stroke, fromX, fromY, x, y)) hits.add(stroke)
        }
        return hits.size != before // Only new hits change the preview.
    }

    private fun touches(stroke: Stroke, x0: Double, y0: Double, x1: Double, y1: Double): Boolean {
        fun overlaps(a: StrokeSample, b: StrokeSample, width: Float) = eraserSweepHitsSegment(
            x0, y0, x1, y1, radius, a.x, a.y, b.x, b.y, width * 0.5,
        )
        BasicPen.replay(stroke.samples, dot = { p, width ->
            if (overlaps(p, p, width)) return true
        }, segment = { a, b, width ->
            if (overlaps(a, b, width)) return true
        })
        return false
    }

    fun commit(): Boolean {
        val changed = document.erase(hits)
        cancel()
        return changed
    }

    /** Forget the path as well as its preview. A new contact must never sweep from the old one. */
    fun cancel() {
        hits.clear()
        hasPoint = false
    }
}
