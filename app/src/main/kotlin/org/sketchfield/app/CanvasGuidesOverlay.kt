package org.sketchfield.app

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import org.sketchfield.v2.canvas.Camera
import org.sketchfield.v2.ink.InputPoint
import org.sketchfield.v2.tools.RulerGuide
import org.sketchfield.v2.tools.SymmetryControlTargets
import org.sketchfield.v2.tools.SymmetryGuide

/**
 * Overlay renderer and hit-layout helper for [SketchCanvasView]:
 * draws the world-anchored symmetry axes & on-axis/off-screen controls, the floating
 * straightedge ruler, lasso trail, selection bounding box, and live shape readout badges.
 */
internal class CanvasGuidesOverlay {

    sealed interface SymmetryControlsLayout {
        fun toTargets(): SymmetryControlTargets

        data class OnAxis(val hx: Float, val hy: Float, val closeX: Float, val closeY: Float) : SymmetryControlsLayout {
            override fun toTargets(): SymmetryControlTargets =
                SymmetryControlTargets.OnAxis(hx.toDouble(), hy.toDouble(), closeX.toDouble(), closeY.toDouble())
        }

        data class OffScreenPill(val recenterRect: RectF, val closeRect: RectF) : SymmetryControlsLayout {
            override fun toTargets(): SymmetryControlTargets = SymmetryControlTargets.OffScreenPill(
                recenterRect.left.toDouble(), recenterRect.top.toDouble(),
                recenterRect.right.toDouble(), recenterRect.bottom.toDouble(),
                closeRect.left.toDouble(), closeRect.top.toDouble(),
                closeRect.right.toDouble(), closeRect.bottom.toDouble(),
            )
        }
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.rgb(23, 23, 23)
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.rgb(40, 40, 40)
        pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(23, 23, 23)
        textAlign = Paint.Align.CENTER
    }
    private val lassoPath = Path()
    private val selectionRect = RectF()
    private val rulerRect = RectF()
    private val badgeRect = RectF()

    fun computeSymmetryControlsLayout(
        symmetry: SymmetryGuide,
        camera: Camera,
        viewW: Int,
        viewH: Int,
        chromeInsets: Rect,
        density: Float,
    ): SymmetryControlsLayout {
        val minHx = chromeInsets.left + 44f * density
        val maxHx = (viewW - chromeInsets.right - 94f * density).coerceAtLeast(minHx)
        val minHy = chromeInsets.top + 44f * density
        val maxHy = (viewH - chromeInsets.bottom - 44f * density).coerceAtLeast(minHy)

        val ax = camera.screenX(symmetry.axisX, symmetry.axisY)
        val ay = camera.screenY(symmetry.axisX, symmetry.axisY)

        if (ax in minHx..maxHx && ay in minHy..maxHy) {
            return SymmetryControlsLayout.OnAxis(ax, ay, ax + 46f * density, ay)
        }

        // For single-axis symmetry, slide the handle strictly along the axis line so it never
        // detaches into empty space when zoomed in or rotated.
        if (symmetry.mode == SymmetryGuide.Mode.VERTICAL || symmetry.mode == SymmetryGuide.Mode.HORIZONTAL) {
            val isVert = symmetry.mode == SymmetryGuide.Mode.VERTICAL
            val dirWx = if (isVert) symmetry.vertDirX() else symmetry.horizDirX()
            val dirWy = if (isVert) symmetry.vertDirY() else symmetry.horizDirY()
            val bx = camera.screenX(symmetry.axisX + dirWx * 100.0, symmetry.axisY + dirWy * 100.0)
            val by = camera.screenY(symmetry.axisX + dirWx * 100.0, symmetry.axisY + dirWy * 100.0)
            val dx = (bx - ax).toDouble()
            val dy = (by - ay).toDouble()
            val seg = clipInfiniteLineToRect(
                ax.toDouble(), ay.toDouble(), dx, dy,
                minHx.toDouble(), minHy.toDouble(), maxHx.toDouble(), maxHy.toDouble(),
            )
            if (seg != null) {
                val t = 0.0.coerceIn(seg.first, seg.second)
                val hx = (ax + t * dx).toFloat()
                val hy = (ay + t * dy).toFloat()
                return SymmetryControlsLayout.OnAxis(hx, hy, hx + 46f * density, hy)
            }
        }

        val pillH = 32f * density
        val closeW = 32f * density
        val recenterW = 104f * density
        val right = viewW - chromeInsets.right - 12f * density
        val top = chromeInsets.top + 12f * density
        val closeRect = RectF(right - closeW, top, right, top + pillH)
        val recenterRect = RectF(closeRect.left - 6f * density - recenterW, top, closeRect.left - 6f * density, top + pillH)
        return SymmetryControlsLayout.OffScreenPill(recenterRect, closeRect)
    }

    fun drawLassoTrail(canvas: Canvas, poly: List<InputPoint>, camera: Camera, density: Float) {
        if (poly.size < 2) return
        lassoPath.rewind()
        lassoPath.moveTo(camera.screenX(poly[0].x, poly[0].y), camera.screenY(poly[0].x, poly[0].y))
        for (i in 1 until poly.size) {
            lassoPath.lineTo(camera.screenX(poly[i].x, poly[i].y), camera.screenY(poly[i].x, poly[i].y))
        }
        dashPaint.strokeWidth = 2f * density
        canvas.drawPath(lassoPath, dashPaint)
    }

    fun drawSelectionBox(canvas: Canvas, screenRect: RectF, density: Float) {
        val pad = 8f * density
        selectionRect.set(screenRect.left - pad, screenRect.top - pad, screenRect.right + pad, screenRect.bottom + pad)
        dashPaint.strokeWidth = 1.8f * density
        canvas.drawRect(selectionRect, dashPaint)
    }

    fun drawSymmetry(
        canvas: Canvas,
        symmetry: SymmetryGuide,
        camera: Camera,
        viewW: Int,
        viewH: Int,
        chromeInsets: Rect,
        density: Float,
        showControls: Boolean,
    ) {
        val refWx = camera.worldX(viewW * 0.5, viewH * 0.5)
        val refWy = camera.worldY(viewW * 0.5, viewH * 0.5)
        val halfSpan = (hypot(viewW.toDouble(), viewH.toDouble()) / camera.scale.coerceAtLeast(0.05)) * 1.25
        dashPaint.strokeWidth = 1.6f * density
        if (symmetry.mode == SymmetryGuide.Mode.VERTICAL || symmetry.mode == SymmetryGuide.Mode.QUADRANT) {
            val seg = symmetry.axisSegmentNear(refWx, refWy, halfSpan, isVertical = true)
            canvas.drawLine(
                camera.screenX(seg.x0, seg.y0), camera.screenY(seg.x0, seg.y0),
                camera.screenX(seg.x1, seg.y1), camera.screenY(seg.x1, seg.y1),
                dashPaint,
            )
        }
        if (symmetry.mode == SymmetryGuide.Mode.HORIZONTAL || symmetry.mode == SymmetryGuide.Mode.QUADRANT) {
            val seg = symmetry.axisSegmentNear(refWx, refWy, halfSpan, isVertical = false)
            canvas.drawLine(
                camera.screenX(seg.x0, seg.y0), camera.screenY(seg.x0, seg.y0),
                camera.screenX(seg.x1, seg.y1), camera.screenY(seg.x1, seg.y1),
                dashPaint,
            )
        }
        if (!showControls) return

        when (val layout = computeSymmetryControlsLayout(symmetry, camera, viewW, viewH, chromeInsets, density)) {
            is SymmetryControlsLayout.OnAxis -> {
                strokePaint.strokeWidth = 1.8f * density
                if (!symmetry.locked) {
                    canvas.drawCircle(layout.hx, layout.hy, 14f * density, fillPaint)
                    canvas.drawCircle(layout.hx, layout.hy, 14f * density, strokePaint)
                    textPaint.textSize = 11f * density
                    textPaint.isFakeBoldText = false
                    canvas.drawText("✥", layout.hx, layout.hy + 4f * density, textPaint)
                }
                canvas.drawCircle(layout.closeX, layout.closeY, 13f * density, fillPaint)
                canvas.drawCircle(layout.closeX, layout.closeY, 13f * density, strokePaint)
                textPaint.textSize = 11.5f * density
                textPaint.isFakeBoldText = true
                canvas.drawText("×", layout.closeX, layout.closeY + 4f * density, textPaint)
            }
            is SymmetryControlsLayout.OffScreenPill -> {
                val r = 10f * density
                strokePaint.strokeWidth = 1.6f * density
                canvas.drawRoundRect(layout.recenterRect, r, r, fillPaint)
                canvas.drawRoundRect(layout.recenterRect, r, r, strokePaint)
                textPaint.textSize = 11f * density
                textPaint.isFakeBoldText = true
                canvas.drawText(
                    "⌖ Recenter",
                    layout.recenterRect.centerX(),
                    layout.recenterRect.centerY() + 4f * density,
                    textPaint,
                )
                canvas.drawRoundRect(layout.closeRect, r, r, fillPaint)
                canvas.drawRoundRect(layout.closeRect, r, r, strokePaint)
                canvas.drawText(
                    "×",
                    layout.closeRect.centerX(),
                    layout.closeRect.centerY() + 4f * density,
                    textPaint,
                )
            }
        }
    }

    fun drawRuler(canvas: Canvas, ruler: RulerGuide, density: Float) {
        canvas.save()
        canvas.translate(ruler.centerX.toFloat(), ruler.centerY.toFloat())
        canvas.rotate(Math.toDegrees(ruler.angleRad).toFloat())
        rulerRect.set(-ruler.halfLength.toFloat(), -ruler.halfWidth.toFloat(), ruler.halfLength.toFloat(), ruler.halfWidth.toFloat())
        fillPaint.color = Color.argb(238, 255, 255, 255)
        canvas.drawRoundRect(rulerRect, 6f * density, 6f * density, fillPaint)
        fillPaint.color = Color.WHITE
        strokePaint.strokeWidth = 1.8f * density
        canvas.drawRoundRect(rulerRect, 6f * density, 6f * density, strokePaint)

        val step = 12f * density
        var x = -ruler.halfLength.toFloat() + step
        var idx = 1
        strokePaint.strokeWidth = 1.1f * density
        while (x < ruler.halfLength.toFloat() - step) {
            val tick = if (idx % 5 == 0) 9f * density else 5f * density
            canvas.drawLine(x, -ruler.halfWidth.toFloat(), x, -ruler.halfWidth.toFloat() + tick, strokePaint)
            canvas.drawLine(x, ruler.halfWidth.toFloat(), x, ruler.halfWidth.toFloat() - tick, strokePaint)
            x += step; idx++
        }

        val deg = ((Math.toDegrees(ruler.angleRad).roundToInt() % 180) + 180) % 180
        textPaint.textSize = 12f * density
        textPaint.isFakeBoldText = true
        canvas.drawText("$deg°", 0f, 4.5f * density, textPaint)
        val closeOffset = (ruler.halfLength * 0.42).toFloat()
        strokePaint.strokeWidth = 1.6f * density
        canvas.drawCircle(closeOffset, 0f, 13f * density, fillPaint)
        canvas.drawCircle(closeOffset, 0f, 13f * density, strokePaint)
        canvas.drawText("×", closeOffset, 4.5f * density, textPaint)
        canvas.restore()
    }

    fun drawBadge(canvas: Canvas, cx: Float, cy: Float, text: String, density: Float) {
        textPaint.textSize = 11.5f * density
        textPaint.isFakeBoldText = true
        val tw = textPaint.measureText(text)
        badgeRect.set(cx - tw * 0.5f - 10f * density, cy - 12f * density, cx + tw * 0.5f + 10f * density, cy + 10f * density)
        canvas.drawRoundRect(badgeRect, 11f * density, 11f * density, fillPaint)
        strokePaint.strokeWidth = 1.4f * density
        canvas.drawRoundRect(badgeRect, 11f * density, 11f * density, strokePaint)
        canvas.drawText(text, cx, cy + 3.5f * density, textPaint)
    }

    private fun clipInfiniteLineToRect(
        px: Double, py: Double, dx: Double, dy: Double,
        minX: Double, minY: Double, maxX: Double, maxY: Double,
    ): Pair<Double, Double>? {
        var tMin = Double.NEGATIVE_INFINITY
        var tMax = Double.POSITIVE_INFINITY
        fun clipAxis(p: Double, d: Double, lo: Double, hi: Double): Boolean {
            if (abs(d) < 1e-9) return p in lo..hi
            var t1 = (lo - p) / d
            var t2 = (hi - p) / d
            if (t1 > t2) { val tmp = t1; t1 = t2; t2 = tmp }
            if (t1 > tMin) tMin = t1
            if (t2 < tMax) tMax = t2
            return tMin <= tMax
        }
        if (!clipAxis(px, dx, minX, maxX)) return null
        if (!clipAxis(py, dy, minY, maxY)) return null
        return tMin to tMax
    }
}
