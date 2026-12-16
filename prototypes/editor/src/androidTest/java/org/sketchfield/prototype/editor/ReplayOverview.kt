package org.sketchfield.prototype.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import org.sketchfield.core.canvas.Viewport
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.ink.InkBounds
import org.sketchfield.core.ink.StrokeSample
import org.sketchfield.fixtures.checkReplayPrefix
import org.sketchfield.fixtures.populateReplayScene
import kotlin.math.abs

private const val WARMUPS = 8
private const val RUNS = 20

private fun Viewport.project(bounds: InkBounds) =
    RectF(viewX(bounds.left), viewY(bounds.top), viewX(bounds.right), viewY(bounds.bottom))

// Audit a separate production draw. Count and check the Canvas commands without rasterizing ink.
private fun EditorSheet.auditStop(label: String, ids: List<Long>, bitmap: Bitmap, report: (String) -> Unit): RectF {
    val document = checkNotNull(page.document)
    val camera = page.camera
    val paper = RectF(0f, 0f, width.toFloat(), height.toFloat())
    val visible = (0 until document.strokeCount).mapNotNull { i ->
        val stroke = document[i]
        val b = camera.project(stroke.inkBounds)
        if (paper.contains(b)) stroke else {
            check(b.right < -1f || b.bottom < -1f || b.left > width + 1f || b.top > height + 1f) {
                "$label: ID ${stroke.id} partially visible or in the AA fringe: $b"
            }
            null
        }
    }
    check(visible.map { it.id } == ids) { "$label: expected ${ids.size} visible IDs in order, got ${visible.size}" }
    fun x(p: StrokeSample) = camera.viewX(p.x)
    fun y(p: StrokeSample) = camera.viewY(p.y)
    val starts = visible.associateBy { s -> s.samples.first().let { x(it) to y(it) } }
    check(starts.size == visible.size) { "$label: ambiguous first dots" }

    val paintBounds = RectF()
    val tmpBounds = RectF()
    var dots = 0
    var lines = 0
    var paths = 0
    var strokeHadDraw = false
    draw(object : Canvas(bitmap) {
        override fun drawCircle(cx: Float, cy: Float, radius: Float, paint: Paint) {
            val matched = starts[cx to cy]
            if (matched == null) {
                // End-cap circle emitted after a ribbon path.
                paintBounds.union(cx - radius, cy - radius, cx + radius, cy + radius)
                return
            }
            check(dots == 0 || strokeHadDraw) { "$label: stroke ID ${ids[dots - 1]} emitted no path/line" }
            val stroke = visible.getOrNull(dots) ?: error("$label: extra dot ($cx, $cy)")
            check(matched === stroke && radius == camera.viewLength(BasicPen.width(stroke.samples[0].pressure) * 0.5)) {
                "$label: expected first dot for ID ${stroke.id} at ($cx, $cy), got ID ${matched.id} or wrong radius"
            }
            paintBounds.union(cx - radius, cy - radius, cx + radius, cy + radius)
            dots++
            strokeHadDraw = false
        }

        override fun drawLine(x0: Float, y0: Float, x1: Float, y1: Float, paint: Paint) {
            check(dots > 0) { "$label: segment before dot" }
            val r = paint.strokeWidth * 0.5f
            paintBounds.union(minOf(x0, x1) - r, minOf(y0, y1) - r, maxOf(x0, x1) + r, maxOf(y0, y1) + r)
            lines++
            strokeHadDraw = true
        }

        override fun drawLines(pts: FloatArray, offset: Int, count: Int, paint: Paint) {
            check(dots > 0) { "$label: drawLines before dot" }
            check(paint.strokeCap == Paint.Cap.ROUND) { "$label: expected round cap" }
            val r = paint.strokeWidth * 0.5f
            var i = offset
            val end = offset + count
            while (i + 3 < end) {
                val x0 = pts[i]; val y0 = pts[i + 1]; val x1 = pts[i + 2]; val y1 = pts[i + 3]
                paintBounds.union(minOf(x0, x1) - r, minOf(y0, y1) - r, maxOf(x0, x1) + r, maxOf(y0, y1) + r)
                lines++
                i += 4
            }
            paths++
            strokeHadDraw = true
        }

        override fun drawPath(path: android.graphics.Path, paint: Paint) {
            check(dots > 0) { "$label: path before dot" }
            @Suppress("DEPRECATION")
            path.computeBounds(tmpBounds, true)
            val r = if (paint.style == Paint.Style.FILL) 0f else paint.strokeWidth * 0.5f
            paintBounds.union(tmpBounds.left - r, tmpBounds.top - r, tmpBounds.right + r, tmpBounds.bottom + r)
            paths++
            strokeHadDraw = true
        }
    })
    check(dots == ids.size && (dots == 0 || strokeHadDraw)) {
        "$label: submitted $dots dots (strokeHadDraw=$strokeHadDraw)"
    }
    val drawCalls = if (lines > 0) lines else paths
    check(drawCalls in ids.size..(ids.size * 63)) { "$label: submitted $dots dots, $lines segments, $paths batches" }
    check(paper.contains(paintBounds)) { "$label: paint $paintBounds outside $paper" }
    report("size=${document.strokeCount} $label scale=${camera.scale} visible=${visible.size} submitted=$dots " +
        "dots=$dots segments=$lines batches=$paths paintedPx=$paintBounds (verified ID order + filled ribbon)")
    return paintBounds
}

/** Real Overview and subsequent software view draw, on the exact sparse replay fixtures. */
internal fun checkReplayOverview(context: Context, report: (String) -> Unit) {
    for (size in listOf(1000, 10000)) {
        val doc = StrokeDocument()
        val hash = populateReplayScene(doc, size)
        // Put a real Redo on the stack. This outlier is not committed at either stop or in the hash.
        val outlier = doc.addStroke(listOf(StrokeSample(10_000.0, 10_000.0, size * 100L, 1f)))
        doc.undo()
        val before = doc.snapshot()
        check(doc.canUndo && doc.canRedo)
        val dense = replaySheet(context, doc)
        val sparse = replaySheet(context, doc)
        for (sheet in listOf(dense, sparse)) {
            check(!sheet.isAttachedToWindow && sheet.width == 512 && sheet.height == 512 &&
                sheet.paddingLeft == 0 && sheet.paddingRight == 0 && sheet.paddingTop == 0 && sheet.paddingBottom == 0)
            sheet.page.commitEdit = { error("Navigation must not commit an edit") }
        }
        report("v1 seed=31 samples=64 size=$size viewport=512x512 sha256=$hash")
        val bitmap = Bitmap.createBitmap(dense.width, dense.height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            fun panReturn() {
                movePair(sparse, 384f, 128f)
                movePair(sparse, 128f, 384f)
            }
            panReturn()
            sparse.auditStop("sparse return", replayHomeIds, bitmap, report)

            val camera = dense.page.camera
            val world = checkNotNull(doc.inkBounds())
            val margin = dense.width * 0.05 // Shorter side of this square writable rectangle.
            val usable = dense.width - 2 * margin
            val unclamped = minOf(usable / (world.right - world.left), usable / (world.bottom - world.top))
            dense.overview()
            val scale = camera.scale
            val left = camera.worldX(0.0)
            val top = camera.worldY(0.0)
            check(abs(scale - unclamped) < 1e-12) { "size=$size: Overview scale=$scale, unclamped=$unclamped" }
            val fitted = camera.project(world)
            val inset = minOf(fitted.left, fitted.top, dense.width - fitted.right, dense.height - fitted.bottom)
            check(abs(inset - margin) < 0.001 && abs(fitted.centerX() - dense.width / 2f) < 0.001f &&
                abs(fitted.centerY() - dense.height / 2f) < 0.001f) { "size=$size: fitted bounds $fitted" }
            report("size=$size worldBounds=[${world.left}, ${world.top}, ${world.right}, ${world.bottom}] " +
                "unclampedScale=$unclamped fitOrigin=($left, $top) fitBoundsPx=$fitted")
            val painted = dense.auditStop("Overview", (1L..size.toLong()).toList(), bitmap, report)
            check(RectF(fitted).apply { inset(-0.001f, -0.001f) }.contains(painted)) { "Paint $painted exceeds fit $fitted" }

            val fitTimes = ArrayList<ReplayTime>(RUNS)
            val denseTimes = ArrayList<ReplayTime>(RUNS)
            val sparseTimes = ArrayList<ReplayTime>(RUNS)
            fun measureOverview(scored: Boolean) {
                // Each timed fit must change scale again. Dispatch the zoom before starting either clock.
                movePair(dense, 32f, 64f, 2f)
                check(camera.scale == 2 * scale) { "size=$size: failed to leave fitted camera" }
                val fit = timeReplay { dense.overview() }
                val draw = timeReplay { dense.draw(canvas) }
                check(camera.scale == scale && camera.worldX(0.0) == left && camera.worldY(0.0) == top) {
                    "size=$size: Overview did not restore the audited camera"
                }
                if (scored) { fitTimes.add(fit); denseTimes.add(draw) }
            }
            fun measureSparse(scored: Boolean) {
                panReturn()
                val draw = timeReplay { sparse.draw(canvas) }
                val c = sparse.page.camera
                check(c.scale == 1.0 && c.worldX(0.0) == 0.0 && c.worldY(0.0) == 0.0) { "Sparse camera did not return" }
                if (scored) sparseTimes.add(draw)
            }
            repeat(WARMUPS + RUNS) { i ->
                val scored = i >= WARMUPS
                if (i % 2 == 0) { measureOverview(scored); measureSparse(scored) }
                else { measureSparse(scored); measureOverview(scored) }
            }
            fun times(stop: String, values: List<ReplayTime>) =
                report("size=$size $stop warmups=$WARMUPS runs=${values.size} p50/p95 ms: " +
                    "UI-thread CPU=${values.percentiles { it.cpu }} elapsed=${values.percentiles { it.elapsed }}")
            times("Overview fit", fitTimes)
            times("Overview draw", denseTimes)
            times("sparse return draw", sparseTimes)
        } finally { bitmap.recycle() }

        val after = doc.snapshot()
        check(before.revision == after.revision && before.nextId == after.nextId && before.strokes == after.strokes)
        check(checkReplayPrefix(doc, size) == hash && doc.canUndo && doc.canRedo)
        doc.redo()
        check(doc.strokeCount == size + 1 && doc[size] === outlier)
        doc.undo()
        var undone = 0
        while (doc.canUndo) {
            val expectedCount = before.strokes.size - undone
            check(doc.strokeCount == expectedCount && doc[expectedCount - 1] === before.strokes[expectedCount - 1])
            doc.undo()
            undone++
        }
        check(undone >= minOf(before.strokes.size, StrokeDocument.DEFAULT_MAX_HISTORY_EDITS - 2)) {
            "size=$size: expected bounded Undo steps, got $undone"
        }
        report("size=$size navigation preserved revision=${after.revision}, IDs/samples, allocator, Redo outlier and $undone bounded Undo steps")
    }
}
