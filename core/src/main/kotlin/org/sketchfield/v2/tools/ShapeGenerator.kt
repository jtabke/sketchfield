package org.sketchfield.v2.tools

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import org.sketchfield.v2.ink.InputPoint
import org.sketchfield.v2.ink.ProductBrush

/** Industrial-design shape primitives for crisp diagrams & product ideation. */
enum class ShapeKind(val label: String) {
    LINE("Straight line"),
    ARROW("Arrow"),
    RECTANGLE("Rectangle"),
    ROUNDED_RECT("Rounded box"),
    ELLIPSE("Ellipse"),
    DIAMOND("Diamond");
}

/** Stroke line pattern for straight lines and geometric shapes (canonical enum in org.sketchfield.v2.ink). */
typealias LineStyle = org.sketchfield.v2.ink.LineStyle

/**
 * Generates crisp geometric shapes and styled (solid / dashed / dotted) sub-strokes.
 * Shared by both live drag preview ([SketchCanvasView]) and final commit ([StylusToolController])
 * via [buildForTool] so preview and committed ink are guaranteed 100% identical.
 */
object ShapeGenerator {
    private const val MAX_SEGMENTS = 180
    private const val REFERENCE_PRESSURE = 0.65f

    /** Result of [buildForTool] carrying both the generated sub-strokes and the world brush scale. */
    data class BuiltShape(
        val worldScale: Float,
        val strokes: List<List<InputPoint>>,
    )

    /** Single source of truth for building a shape using the active [ToolState] and [cameraScale]. */
    fun buildForTool(
        kind: ShapeKind,
        start: InputPoint,
        end: InputPoint,
        angleSnap: Boolean,
        lineStyle: LineStyle,
        toolState: ToolState,
        cameraScale: Double,
    ): BuiltShape {
        val worldScale = ProductBrush.worldScaleForZoom(toolState.widthScale, cameraScale)
        val strokeW = toolState.brush.widthAt(REFERENCE_PRESSURE, worldScale).toDouble()
        return BuiltShape(
            worldScale = worldScale,
            strokes = buildStrokes(kind, start, end, angleSnap, lineStyle, strokeW),
        )
    }

    fun build(kind: ShapeKind, start: InputPoint, end: InputPoint, angleSnap: Boolean): List<InputPoint> {
        val tEnd = if (angleSnap && (kind == ShapeKind.LINE || kind == ShapeKind.ARROW)) snap15(start, end) else end
        // Fixed nominal drafting pressure so live preview and ACTION_UP (pressure=0) commit
        // always render with 100% identical stroke width and dot/dash sizing.
        val p = REFERENCE_PRESSURE
        val t = tEnd.timeMs
        return when (kind) {
            ShapeKind.LINE -> listOf(start.copy(pressure = p), tEnd.copy(pressure = p))
            ShapeKind.ARROW -> buildArrow(start, tEnd, p, t)
            ShapeKind.RECTANGLE -> {
                val l = minOf(start.x, tEnd.x); val r = maxOf(start.x, tEnd.x)
                val top = minOf(start.y, tEnd.y); val b = maxOf(start.y, tEnd.y)
                listOf(
                    InputPoint(l, top, t, p), InputPoint(r, top, t, p),
                    InputPoint(r, b, t, p), InputPoint(l, b, t, p), InputPoint(l, top, t, p),
                )
            }
            ShapeKind.ROUNDED_RECT -> buildRoundedRect(start, tEnd, p, t)
            ShapeKind.ELLIPSE -> buildEllipse(start, tEnd, p, t)
            ShapeKind.DIAMOND -> {
                val cx = (start.x + tEnd.x) * 0.5; val cy = (start.y + tEnd.y) * 0.5
                listOf(
                    InputPoint(cx, minOf(start.y, tEnd.y), t, p),
                    InputPoint(maxOf(start.x, tEnd.x), cy, t, p),
                    InputPoint(cx, maxOf(start.y, tEnd.y), t, p),
                    InputPoint(minOf(start.x, tEnd.x), cy, t, p),
                    InputPoint(cx, minOf(start.y, tEnd.y), t, p),
                )
            }
        }
    }

    /**
     * Build the shaft and arrowhead of an [ShapeKind.ARROW] as two separate polylines so
     * non-solid line styles can render a dashed/dotted shaft with a crisp solid arrowhead.
     */
    fun buildArrowParts(start: InputPoint, end: InputPoint, angleSnap: Boolean): Pair<List<InputPoint>, List<InputPoint>> {
        val tEnd = if (angleSnap) snap15(start, end) else end
        val p = REFERENCE_PRESSURE
        val t = tEnd.timeMs
        val shaft = listOf(start.copy(pressure = p), tEnd.copy(pressure = p))
        val head = buildArrowHead(start, tEnd, p, t)
        return shaft to head
    }

    /**
     * Build one or more strokes for [kind] honoring [lineStyle].
     * For [LineStyle.DASHED] and [LineStyle.DOTTED], dashes/dots are emitted as crisp sub-strokes
     * spaced proportionally to [strokeWidthWorld] (with [ShapeKind.ARROW] keeping its arrowhead solid).
     */
    fun buildStrokes(
        kind: ShapeKind,
        start: InputPoint,
        end: InputPoint,
        angleSnap: Boolean,
        lineStyle: LineStyle = LineStyle.SOLID,
        strokeWidthWorld: Double = 4.0,
    ): List<List<InputPoint>> {
        if (lineStyle == LineStyle.SOLID) {
            val pts = build(kind, start, end, angleSnap)
            return if (pts.size >= 2) listOf(pts) else emptyList()
        }
        val tEnd = if (angleSnap && (kind == ShapeKind.LINE || kind == ShapeKind.ARROW)) snap15(start, end) else end
        val p = REFERENCE_PRESSURE
        val t = tEnd.timeMs
        val w = strokeWidthWorld.coerceAtLeast(1.0)
        if (kind == ShapeKind.ARROW) {
            val shaft = listOf(start.copy(pressure = p), tEnd.copy(pressure = p))
            val styledShaft = stylePolyline(shaft, lineStyle, w)
            val head = buildArrowHead(start, tEnd, p, t)
            return styledShaft + listOf(head)
        }
        val pts = build(kind, start, end, angleSnap)
        if (pts.size < 2) return emptyList()
        return stylePolyline(pts, lineStyle, w)
    }

    private fun stylePolyline(pts: List<InputPoint>, style: LineStyle, strokeWidthWorld: Double): List<List<InputPoint>> {
        val total = polylineLength(pts)
        if (!total.isFinite() || total < 1e-3) return listOf(pts)
        return when (style) {
            LineStyle.SOLID -> listOf(pts)
            LineStyle.DASHED -> {
                var dash = maxOf(14.0, strokeWidthWorld * 4.5)
                var gap = maxOf(10.0, strokeWidthWorld * 3.0)
                val period = dash + gap
                if (total / period > MAX_SEGMENTS) {
                    val scale = (total / period) / MAX_SEGMENTS
                    dash *= scale
                    gap *= scale
                }
                splitDashed(pts, dash, gap)
            }
            LineStyle.DOTTED -> {
                var spacing = maxOf(9.0, strokeWidthWorld * 2.6)
                if (total / spacing > MAX_SEGMENTS) {
                    spacing = total / MAX_SEGMENTS
                }
                splitDotted(pts, spacing)
            }
        }
    }

    private fun polylineLength(pts: List<InputPoint>): Double {
        var total = 0.0
        for (i in 1 until pts.size) {
            total += hypot(pts[i].x - pts[i - 1].x, pts[i].y - pts[i - 1].y)
        }
        return total
    }

    private fun splitDashed(pts: List<InputPoint>, dashLen: Double, gapLen: Double): List<List<InputPoint>> {
        val out = ArrayList<List<InputPoint>>()
        var drawing = true
        var rem = dashLen
        var current = ArrayList<InputPoint>().apply { add(pts[0]) }
        var cx = pts[0].x
        var cy = pts[0].y
        val p = pts[0].pressure
        val t = pts[0].timeMs

        for (i in 1 until pts.size) {
            val tx = pts[i].x
            val ty = pts[i].y
            var segRem = hypot(tx - cx, ty - cy)
            if (segRem <= 1e-6) continue
            val ux = (tx - cx) / segRem
            val uy = (ty - cy) / segRem
            while (segRem > 1e-6) {
                if (segRem >= rem) {
                    cx += ux * rem
                    cy += uy * rem
                    segRem -= rem
                    if (drawing) {
                        current.add(InputPoint(cx, cy, t, p))
                        if (current.size >= 2) out.add(current)
                        current = ArrayList()
                        drawing = false
                        rem = gapLen
                    } else {
                        current = ArrayList<InputPoint>().apply { add(InputPoint(cx, cy, t, p)) }
                        drawing = true
                        rem = dashLen
                    }
                } else {
                    cx = tx
                    cy = ty
                    rem -= segRem
                    segRem = 0.0
                    if (drawing) current.add(InputPoint(cx, cy, t, p))
                }
            }
        }
        if (drawing && current.size >= 2) out.add(current)
        return if (out.isEmpty()) listOf(pts) else out
    }

    private fun splitDotted(pts: List<InputPoint>, spacing: Double): List<List<InputPoint>> {
        val out = ArrayList<List<InputPoint>>()
        val p = pts[0].pressure
        val t = pts[0].timeMs
        out.add(listOf(InputPoint(pts[0].x, pts[0].y, t, p)))
        var distToNext = spacing
        var cx = pts[0].x
        var cy = pts[0].y
        for (i in 1 until pts.size) {
            val tx = pts[i].x
            val ty = pts[i].y
            var segRem = hypot(tx - cx, ty - cy)
            if (segRem <= 1e-6) continue
            val ux = (tx - cx) / segRem
            val uy = (ty - cy) / segRem
            while (segRem >= distToNext - 1e-6) {
                cx += ux * distToNext
                cy += uy * distToNext
                segRem -= distToNext
                out.add(listOf(InputPoint(cx, cy, t, p)))
                distToNext = spacing
            }
            distToNext -= segRem
            cx = tx
            cy = ty
        }
        return out
    }

    private fun buildArrowHead(a: InputPoint, b: InputPoint, p: Float, t: Long): List<InputPoint> {
        val dx = b.x - a.x; val dy = b.y - a.y
        val len = hypot(dx, dy).coerceAtLeast(1.0)
        val head = (len * 0.18).coerceIn(10.0, 36.0)
        val ang = atan2(dy, dx)
        val wing = Math.toRadians(28.0)
        val lx = b.x - head * cos(ang - wing); val ly = b.y - head * sin(ang - wing)
        val rx = b.x - head * cos(ang + wing); val ry = b.y - head * sin(ang + wing)
        return listOf(
            InputPoint(lx, ly, t, p),
            InputPoint(b.x, b.y, t, p),
            InputPoint(rx, ry, t, p),
        )
    }

    private fun snap15(a: InputPoint, b: InputPoint): InputPoint {
        val dx = b.x - a.x; val dy = b.y - a.y
        val len = hypot(dx, dy)
        if (len < 1e-3) return b
        val step = Math.toRadians(15.0)
        val snapped = (atan2(dy, dx) / step).roundToInt() * step
        return b.copy(x = a.x + cos(snapped) * len, y = a.y + sin(snapped) * len)
    }

    private fun buildArrow(a: InputPoint, b: InputPoint, p: Float, t: Long): List<InputPoint> {
        val head = buildArrowHead(a, b, p, t)
        return listOf(
            InputPoint(a.x, a.y, t, p),
            InputPoint(b.x, b.y, t, p),
            head[0],
            head[1],
            head[2],
        )
    }

    private fun buildRoundedRect(a: InputPoint, b: InputPoint, p: Float, t: Long): List<InputPoint> {
        val l = minOf(a.x, b.x); val r = maxOf(a.x, b.x)
        val top = minOf(a.y, b.y); val bot = maxOf(a.y, b.y)
        val rad = minOf((r - l) * 0.22, (bot - top) * 0.22, 32.0).coerceAtLeast(2.0)
        val pts = ArrayList<InputPoint>(40)
        fun arc(cx: Double, cy: Double, startDeg: Double, endDeg: Double) {
            for (i in 0..5) {
                val deg = startDeg + (endDeg - startDeg) * (i / 5.0)
                val radA = Math.toRadians(deg)
                pts.add(InputPoint(cx + cos(radA) * rad, cy + sin(radA) * rad, t, p))
            }
        }
        arc(r - rad, top + rad, -90.0, 0.0)
        arc(r - rad, bot - rad, 0.0, 90.0)
        arc(l + rad, bot - rad, 90.0, 180.0)
        arc(l + rad, top + rad, 180.0, 270.0)
        pts.add(pts.first())
        return pts
    }

    private fun buildEllipse(a: InputPoint, b: InputPoint, p: Float, t: Long): List<InputPoint> {
        val cx = (a.x + b.x) * 0.5; val cy = (a.y + b.y) * 0.5
        val rx = abs(b.x - a.x) * 0.5; val ry = abs(b.y - a.y) * 0.5
        val steps = 48
        return List(steps + 1) { i ->
            val ang = 2.0 * PI * i / steps
            InputPoint(cx + cos(ang) * rx, cy + sin(ang) * ry, t, p)
        }
    }
}
