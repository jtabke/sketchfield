package org.sketchfield.prototype.editor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import org.sketchfield.core.canvas.Viewport
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.prototype.editor.InkStageTimings.Stage.RETAINED_BUILD

/** Disposable opaque pixels beneath an append-only Android contact. Never document state. */
internal class RetainedInkPage(private val page: EditorPage, private val timings: InkStageTimings?) {
    private var raster: Bitmap? = null
    private var backing: Canvas? = null
    private var document: StrokeDocument? = null
    private var revision = -1L
    private var center: Viewport.Center? = null
    var builds = 0L
        private set
    var promotions = 0L
        private set
    var unchangedLifts = 0L
        private set

    fun clear() {
        document = null
        raster?.recycle()
        raster = null
        backing = null
    }

    private fun matches(doc: StrokeDocument, rev: Long, width: Int, height: Int) =
        document === doc && revision == rev && raster?.width == width && raster?.height == height &&
            center == page.camera.center(width, height)

    /** The surface holder may enlarge damage. Retain the whole underlay, not just the requested clip. */
    fun draw(target: Canvas, width: Int, height: Int): Boolean {
        val doc = page.document ?: return false
        val draft = page.hasTranslucentDraft
        if (page.hasPenContact && !draft) return false // Eraser, shapes and opaque draft use the control.
        if (!matches(doc, doc.revision, width, height)) {
            if (!draft || width <= 0 || height <= 0 || width.toLong() * height > TranslucentDraft.MAX_PIXELS) return false
            timings.measure(RETAINED_BUILD) {
                if (raster?.width != width || raster?.height != height) {
                    clear()
                    val bitmap = try { Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888) }
                    catch (_: OutOfMemoryError) { return false }
                    bitmap.density = Bitmap.DENSITY_NONE
                    raster = bitmap
                    backing = Canvas(bitmap)
                }
                val canvas = checkNotNull(backing)
                canvas.drawColor(Color.WHITE)
                page.draw(canvas, showDraft = false)
                document = doc
                revision = doc.revision
                center = page.camera.center(width, height)
                builds++
            }
        }
        target.drawBitmap(checkNotNull(raster), 0f, 0f, null)
        return !draft || page.drawTranslucentDraft(target)
    }

    /** Fold the complete stroke into the already-current underlay. Only changed UP pixels need posting. */
    fun promote(before: Long, start: Int, width: Int, height: Int, total: Rect, terminal: Rect,
        damage: (Rect) -> Unit): Boolean {
        val doc = page.document ?: return false
        if (!matches(doc, before, width, height)) return false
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
}
