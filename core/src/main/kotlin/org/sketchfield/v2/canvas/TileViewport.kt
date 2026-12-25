package org.sketchfield.v2.canvas

import kotlin.math.cos
import kotlin.math.sin
import org.sketchfield.v2.document.WorldBounds

/** Paper surface tones optimized for E Ink readability and product-sketching marker work. */
enum class PaperTone(
    val wire: Int,
    val label: String,
    val bgArgb: Int,
    val gridArgb: Int,
    val invertBlackInk: Boolean,
) {
    WHITE(0, "White", 0xFFFFFFFF.toInt(), 0xFFB8B8B8.toInt(), false),
    WARM_CREAM(1, "Warm Cream", 0xFFF7F2E6.toInt(), 0xFFC8BEAA.toInt(), false),
    COOL_GRAY(2, "Cool Gray", 0xFFE6E9EC.toInt(), 0xFFADB4BC.toInt(), false),
    DARK_SLATE(3, "Dark Slate", 0xFF181A1B.toInt(), 0xFF3E444A.toInt(), true);

    companion object {
        fun decode(wire: Int): PaperTone = entries.firstOrNull { it.wire == wire } ?: WHITE
    }
}

/** Background drafting patterns including Isometric 30° for product sketching. */
enum class PaperPattern(val wire: Int, val label: String) {
    NONE(0, "Blank"),
    DOTS(1, "Dot grid"),
    SQUARE(2, "Square grid"),
    ISOMETRIC_30(3, "Isometric 30°");

    companion object {
        const val BASE_SPACING = 64.0
        fun decode(wire: Int): PaperPattern = entries.firstOrNull { it.wire == wire } ?: NONE
    }
}

/** Double-precision infinite camera supporting pan, pinch-zoom, and optional rotation. */
class Camera(
    var left: Double = 0.0,
    var top: Double = 0.0,
    var scale: Double = 1.0,
    var angleRad: Double = 0.0,
) {
    fun copy(): Camera = Camera(left, top, scale, angleRad)

    fun screenX(wx: Double, wy: Double): Float {
        val dx = wx - left
        val dy = wy - top
        return if (angleRad == 0.0) {
            (dx * scale).toFloat()
        } else {
            val c = cos(angleRad); val s = sin(angleRad)
            ((dx * c - dy * s) * scale).toFloat()
        }
    }

    fun screenY(wx: Double, wy: Double): Float {
        val dx = wx - left
        val dy = wy - top
        return if (angleRad == 0.0) {
            (dy * scale).toFloat()
        } else {
            val c = cos(angleRad); val s = sin(angleRad)
            ((dx * s + dy * c) * scale).toFloat()
        }
    }

    fun worldX(sx: Double, sy: Double): Double {
        val ux = sx / scale
        val uy = sy / scale
        return if (angleRad == 0.0) {
            left + ux
        } else {
            val c = cos(angleRad); val s = sin(angleRad)
            left + ux * c + uy * s
        }
    }

    fun worldY(sx: Double, sy: Double): Double {
        val ux = sx / scale
        val uy = sy / scale
        return if (angleRad == 0.0) {
            top + uy
        } else {
            val c = cos(angleRad); val s = sin(angleRad)
            top - ux * s + uy * c
        }
    }

    fun panScreen(dxPx: Double, dyPx: Double) {
        val wx0 = worldX(0.0, 0.0); val wy0 = worldY(0.0, 0.0)
        val wx1 = worldX(dxPx, dyPx); val wy1 = worldY(dxPx, dyPx)
        left -= (wx1 - wx0)
        top -= (wy1 - wy0)
    }

    fun zoomAround(pivotSx: Double, pivotSy: Double, factor: Double, deltaAngleRad: Double = 0.0) {
        val anchorWx = worldX(pivotSx, pivotSy)
        val anchorWy = worldY(pivotSx, pivotSy)
        scale = (scale * factor).coerceIn(MIN_SCALE, MAX_SCALE)
        if (deltaAngleRad != 0.0) angleRad += deltaAngleRad
        val newWx = worldX(pivotSx, pivotSy)
        val newWy = worldY(pivotSx, pivotSy)
        left += (anchorWx - newWx)
        top += (anchorWy - newWy)
    }

    fun visibleWorldBounds(viewW: Int, viewH: Int): WorldBounds {
        val w = viewW.toDouble().coerceAtLeast(1.0)
        val h = viewH.toDouble().coerceAtLeast(1.0)
        val x0 = worldX(0.0, 0.0); val y0 = worldY(0.0, 0.0)
        val x1 = worldX(w, 0.0); val y1 = worldY(w, 0.0)
        val x2 = worldX(0.0, h); val y2 = worldY(0.0, h)
        val x3 = worldX(w, h); val y3 = worldY(w, h)
        return WorldBounds(
            minOf(x0, x1, x2, x3),
            minOf(y0, y1, y2, y3),
            maxOf(x0, x1, x2, x3),
            maxOf(y0, y1, y2, y3),
        )
    }

    fun fitBounds(bounds: WorldBounds, viewW: Int, viewH: Int, marginPx: Double = 48.0) {
        if (viewW <= 0 || viewH <= 0) return
        val availW = (viewW - 2.0 * marginPx).coerceAtLeast(32.0)
        val availH = (viewH - 2.0 * marginPx).coerceAtLeast(32.0)
        val bw = bounds.width.coerceAtLeast(16.0)
        val bh = bounds.height.coerceAtLeast(16.0)
        angleRad = 0.0
        scale = minOf(availW / bw, availH / bh).coerceIn(MIN_SCALE, MAX_SCALE)
        val cx = (bounds.left + bounds.right) * 0.5
        val cy = (bounds.top + bounds.bottom) * 0.5
        left = cx - (viewW * 0.5) / scale
        top = cy - (viewH * 0.5) / scale
    }

    companion object {
        const val MIN_SCALE = 0.10
        const val MAX_SCALE = 12.0
    }
}
