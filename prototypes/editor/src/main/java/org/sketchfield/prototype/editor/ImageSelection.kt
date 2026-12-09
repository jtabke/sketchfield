package org.sketchfield.prototype.editor

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import org.sketchfield.core.canvas.Viewport
import org.sketchfield.core.document.DocumentImage
import org.sketchfield.core.document.ImageAsset
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.document.ImageBounds

/** A separate input mode: no stroke or raw firmware contact can start while editing an image. */
internal class ImageSelection(private val view: View, private val camera: Viewport, private val redraw: () -> Unit) {
    var enabled = false
        private set
    private var selected: Long? = null
    private data class Drag(val image: DocumentImage, val x: Double, val y: Double, val resize: Boolean)
    private var drag: Drag? = null
    private var preview: ImageBounds? = null
    private val density get() = view.resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    fun setEnabled(enabled: Boolean, select: Long? = null) {
        this.enabled = enabled
        selected = select
        drag = null
        preview = null
        redraw()
    }

    fun selected(doc: StrokeDocument?) = if (enabled) selected?.let { doc?.editableImage(it) } else null

    fun cancelDrag() {
        val moved = preview != null
        drag = null
        preview = null
        if (moved) redraw()
    }

    fun placement(asset: ImageAsset): ImageBounds? {
        if (!view.isLaidOut || view.width <= 0 || view.height <= 0) return null
        val x = view.width * .5
        val y = view.height * .5
        val c = abs(cos(camera.angle))
        val s = abs(sin(camera.angle))
        val w = asset.width.toDouble()
        val h = asset.height.toDouble()
        val scale = .8 * minOf(camera.worldLength(view.width.toDouble()) / (w * c + h * s),
            camera.worldLength(view.height.toDouble()) / (w * s + h * c))
        val cx = camera.worldX(x, y)
        val cy = camera.worldY(y, x)
        return ImageBounds.orNull(cx - w * scale / 2, cy - h * scale / 2, cx + w * scale / 2, cy + h * scale / 2)
    }

    fun bounds(image: DocumentImage) = if (drag?.image === image) preview ?: image.bounds else image.bounds

    fun touch(event: MotionEvent, doc: StrokeDocument, commit: (Long, ImageBounds) -> Unit) {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_CANCEL || event.pointerCount != 1 ||
            (android.os.Build.VERSION.SDK_INT >= 33 && event.flags and MotionEvent.FLAG_CANCELED != 0)) {
            cancelDrag()
            return
        }
        val px = event.x.toDouble()
        val py = event.y.toDouble()
        val x = camera.worldX(px, py)
        val y = camera.worldY(py, px)
        if (!x.isFinite() || !y.isFinite()) {
            cancelDrag()
            return
        }
        if (action == MotionEvent.ACTION_DOWN) {
            val current = selected(doc)
            val b = current?.bounds
            val handle = b != null && hypot(px - camera.viewX(b.right, b.bottom),
                py - camera.viewY(b.bottom, b.right)) <= 22 * density
            val hit = if (handle) current else {
                val images = doc.images
                doc.layers.asReversed().firstNotNullOfOrNull { layer ->
                    if (!layer.visible || layer.locked) null else images.lastOrNull { image ->
                        image.layerId == layer.id && image.bounds.let { x in it.left..it.right && y in it.top..it.bottom }
                    }
                }
            }
            selected = hit?.id
            drag = hit?.let { Drag(it, x, y, handle) }
            preview = null
            redraw()
        } else if (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP) {
            val motion = drag ?: return
            if (doc.editableImage(motion.image.id) !== motion.image) {
                cancelDrag()
                return
            }
            val b = motion.image.bounds
            val dx = x - motion.x
            val dy = y - motion.y
            val next = if (motion.resize) {
                val w = b.right - b.left
                val h = b.bottom - b.top
                val length = hypot(w, h)
                val change = (dx * (w / length) + dy * (h / length)) / length
                val min = minOf(1.0, camera.worldLength(28.0 * density) / maxOf(w, h))
                val scale = (1 + change).coerceIn(min, 32.0)
                ImageBounds.orNull(b.left, b.top, b.left + w * scale, b.top + h * scale)
            } else ImageBounds.orNull(b.left + dx, b.top + dy, b.right + dx, b.bottom + dy)
            preview = next
            if (action == MotionEvent.ACTION_UP) {
                val final = preview
                drag = null
                preview = null
                if (final != null && final != b) commit(motion.image.id, final)
            }
            redraw()
        }
    }

    fun draw(canvas: Canvas, doc: StrokeDocument) {
        val image = selected(doc) ?: return
        val b = bounds(image)
        val saved = canvas.save()
        canvas.translate(camera.viewX(b.left, b.top), camera.viewY(b.top, b.left))
        canvas.rotate(Math.toDegrees(camera.angle).toFloat())
        val w = camera.viewLength(b.right - b.left)
        val h = camera.viewLength(b.bottom - b.top)
        paint.style = Paint.Style.STROKE
        paint.color = Color.WHITE
        paint.strokeWidth = 4 * density
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.color = Color.BLACK
        paint.strokeWidth = 2 * density
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.style = Paint.Style.FILL
        canvas.drawCircle(w, h, 9 * density, paint)
        paint.color = Color.WHITE
        canvas.drawCircle(w, h, 6 * density, paint)
        canvas.restoreToCount(saved)
    }
}
