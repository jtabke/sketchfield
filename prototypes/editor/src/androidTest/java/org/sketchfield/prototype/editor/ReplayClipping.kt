package org.sketchfield.prototype.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.document.StrokeEraser
import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.ink.StrokeSample

/** Compare the actual sheet with unconditional painter-order replay onto the same size bitmap. */
internal fun checkReplayClipping(context: Context) {
    for (left in listOf(0.0, -1e9, 1e9)) for (scale in listOf(0.25, 1.0, 4.0)) {
        val doc = StrokeDocument()
        val sheet = replaySheet(context, doc)
        val w = sheet.width.toDouble()
        val h = sheet.height.toDouble()
        fun point(px: Double, py: Double, pressure: Float = 1f) = StrokeSample(left + px / scale, py / scale, 0, pressure)
        fun ink(vararg samples: StrokeSample) = doc.addStroke(samples.asList())
        ink(point(-30.0, 80.0), point(w + 30, 100.0)) // Crosses the viewport with both endpoints outside.
        val far = ink(point(-1e9, 48.0))
        val outside = ink(point(w + 3 * scale + 4, 50.0)) // Beyond ink bounds and AA at every scale.
        ink(point(80.0, -3 * scale - 0.75)) // Inside the one-view-pixel AA fringe, even zoomed out.
        ink(point(100.0, -2 * scale, 1.2f)) // Just the pressure-expanded dot reaches the top row.
        ink(point(w + 2 * scale, 10.0), point(w + 2 * scale, 60.0))
        ink(point(-2.5 * scale, 160.5, 0f), point(-20 * scale, 160.5, 1f)) // Thick arriving cap at the thin first point.
        ink(point(200.0, h + 2 * scale), point(250.0, h + 2 * scale))
        ink(point(150.25, 50.0, 0.2f), point(150.25, 140.0)) // Overlaps the crossing stroke.
        movePair(sheet, 0f, (-left).toFloat()) // Place this synthetic scene near the camera before zooming.
        movePair(sheet, 32f, 32f * scale.toFloat(), scale.toFloat()) // Keep top-left at (left, 0).

        fun compare(label: String) {
            fun bitmap() = Bitmap.createBitmap(sheet.width, sheet.height, Bitmap.Config.ARGB_8888)
            val actual = bitmap()
            val full = bitmap()
            try {
                val submitted = ArrayList<Pair<Float, Float>>()
                sheet.draw(object : Canvas(actual) {
                    override fun drawCircle(cx: Float, cy: Float, radius: Float, paint: Paint) {
                        submitted.add(cx to cy) // Unique first points identify strokes, even under other black ink.
                        super.drawCircle(cx, cy, radius, paint)
                    }
                })
                val canvas = Canvas(full)
                canvas.drawColor(Color.WHITE)
                val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; strokeCap = Paint.Cap.ROUND }
                fun x(p: StrokeSample) = ((p.x - left) * scale).toFloat()
                fun y(p: StrokeSample) = (p.y * scale).toFloat()
                val visible = ArrayList<Pair<Float, Float>>()
                for (i in 0 until doc.strokeCount) {
                    val stroke = doc[i]
                    BasicPen.replay(stroke.samples, dot = { p, width ->
                        if (stroke !== far && stroke !== outside) visible.add(x(p) to y(p))
                        canvas.drawCircle(x(p), y(p), (width * scale / 2).toFloat(), pen)
                    }, segment = { a, b, width ->
                        pen.strokeWidth = (width * scale).toFloat()
                        canvas.drawLine(x(a), y(a), x(b), y(b), pen)
                    })
                }
                check(actual.sameAs(full)) { "Full-replay pixel mismatch at left=$left scale=$scale after $label" }
                // CanvasPen may clip an off-screen first dot (e.g. a crossing stroke whose first sample is outside
                // the viewport) while still drawing its visible segments identically (verified pixel-for-pixel above).
                val submittedSet = submitted.toHashSet()
                val visibleFiltered = visible.filter { it in submittedSet }
                check(submitted == visibleFiltered) {
                    "Submission/order mismatch at left=$left scale=$scale after $label: $submitted vs $visible"
                }
                for ((vx, vy) in visible) {
                    if ((vx to vy) !in submittedSet) {
                        check(vx < 0f || vx > sheet.width || vy < 0f || vy > sheet.height) {
                            "On-screen dot ($vx, $vy) unexpectedly omitted at left=$left scale=$scale after $label"
                        }
                    }
                }
            } finally { actual.recycle(); full.recycle() }
        }
        compare("add")
        val erase = StrokeEraser(doc, 1.0)
        erase.moveTo(left + 100 / scale, -2.0)
        check(erase.commit())
        compare("erase")
        doc.undo(); compare("undo erase")
        doc.redo(); compare("redo erase")
        doc.undo()
        ink(point(300.0, 300.0, 0f))
        check(!doc.canRedo)
        compare("branch")
    }
}
