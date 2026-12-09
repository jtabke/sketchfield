package org.sketchfield.prototype.editor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import org.sketchfield.core.canvas.Viewport
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.ink.InkBounds
import org.sketchfield.prototype.editor.InkStageTimings.Stage.RETAINED_BUILD

/** Disposable opaque pixels beneath an append-only Android contact. Never document state. */
internal class RetainedInkPage(private val page: EditorPage, private val timings: InkStageTimings?) {
    private var raster: Bitmap? = null
    private var backing: Canvas? = null
    private var document: StrokeDocument? = null
    private var revision = -1L
    private var center: Viewport.Center? = null
    private var prepared = false
    private var blocked = false
    private var clearedRows = 0
    private var nextStroke = 0
    private var bounds: InkBounds? = null
    private val pen = CanvasPen(page.camera)
    var steps = 0L
        private set
    var builds = 0L
        private set
    var promotions = 0L
        private set
    var unchangedLifts = 0L
        private set

    fun clear() {
        document = null
        prepared = false
        raster?.recycle()
        raster = null
        backing = null
    }

    private var keyWidth = 0
    private var keyHeight = 0

    private fun sameKey(doc: StrokeDocument, rev: Long, width: Int, height: Int) =
        document === doc && revision == rev && keyWidth == width && keyHeight == height &&
            center == page.camera.center(width, height)

    fun ready(width: Int, height: Int): Boolean = page.document?.let {
        !it.hasImages && !page.imageSelection.enabled && prepared && sameKey(it, it.revision, width, height)
    } == true

    fun needsPreparation(width: Int, height: Int): Boolean {
        val doc = page.document ?: return false
        return !doc.hasImages && !page.imageSelection.enabled && width > 0 && height > 0 &&
            width.toLong() * height <= TranslucentDraft.MAX_PIXELS &&
            (!sameKey(doc, doc.revision, width, height) || (!prepared && !blocked))
    }

    /** A preparation step never posts pixels or runs inside touch or surface drawing. */
    fun prepare(width: Int, height: Int) {
        if (!needsPreparation(width, height)) return
        val doc = checkNotNull(page.document)
        timings.measure(RETAINED_BUILD) {
            steps++
            if (!sameKey(doc, doc.revision, width, height)) {
                if (raster?.width != width || raster?.height != height) clear()
                document = doc
                revision = doc.revision
                keyWidth = width
                keyHeight = height
                center = page.camera.center(width, height)
                bounds = page.camera.worldBounds(-1.0, -1.0, width + 1.0, height + 1.0)
                clearedRows = 0
                nextStroke = 0
                prepared = false
                blocked = false
            }
            if (raster == null) {
                val bitmap = try { Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888) }
                catch (_: OutOfMemoryError) { blocked = true; return }
                bitmap.density = Bitmap.DENSITY_NONE
                raster = bitmap
                backing = Canvas(bitmap)
                return // Do not combine the allocation with replay in the same callback.
            }
            val canvas = checkNotNull(backing)
            val deadline = System.nanoTime() + SLICE_NS
            if (clearedRows < height) {
                val bottom = minOf(height, clearedRows + maxOf(1, CLEAR_PIXELS / width))
                val save = canvas.save()
                try {
                    canvas.clipRect(0, clearedRows, width, bottom)
                    canvas.drawColor(Color.WHITE)
                } finally { canvas.restoreToCount(save) }
                clearedRows = bottom
                if (bottom < height || System.nanoTime() >= deadline) return
            }
            val visible = checkNotNull(bounds)
            var visits = 0
            while (nextStroke < doc.strokeCount && visits++ < MAX_VISITS && System.nanoTime() < deadline) {
                val stroke = doc[nextStroke++]
                if (!stroke.inkBounds.intersects(visible.left, visible.top, visible.right, visible.bottom)) continue
                // A single Canvas stroke is indivisible. Do not schedule very long ones as idle work.
                if (stroke.samples.size > MAX_STROKE_SAMPLES) { blocked = true; return }
                pen.draw(canvas, stroke)
            }
            if (nextStroke == doc.strokeCount) {
                prepared = true
                builds++
            }
        }
    }

    /** The holder may enlarge damage, so only a fully prepared underlay can be used. */
    fun draw(target: Canvas, width: Int, height: Int): Boolean {
        val draft = page.hasTranslucentDraft
        if ((page.hasPenContact && !draft) || !ready(width, height)) return false
        target.drawBitmap(checkNotNull(raster), 0f, 0f, null)
        return !draft || page.drawTranslucentDraft(target)
    }

    /** Fold the complete stroke into the already-current underlay. Only changed UP pixels need posting. */
    fun promote(before: Long, start: Int, width: Int, height: Int, total: Rect, terminal: Rect,
        damage: (Rect) -> Unit): Boolean {
        val doc = page.document ?: return false
        if (!prepared || !sameKey(doc, before, width, height)) return false
        val changed = page.translucentTerminalChanges(start, terminal)
        if (!total.isEmpty) {
            val canvas = checkNotNull(backing)
            val save = canvas.save()
            val drawn = try {
                canvas.clipRect(total)
                page.drawTranslucentDraft(canvas)
            } finally { canvas.restoreToCount(save) }
            if (!drawn) return false
        }
        revision = doc.revision
        promotions++
        if (changed) damage(terminal) else unchangedLifts++
        return true
    }

    private companion object {
        const val SLICE_NS = 2_000_000L // Soft budget: cannot preempt allocator or one Canvas stroke.
        const val CLEAR_PIXELS = 512 * 1024
        const val MAX_VISITS = 64
        const val MAX_STROKE_SAMPLES = 512
    }
}
