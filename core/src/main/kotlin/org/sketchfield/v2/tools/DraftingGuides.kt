package org.sketchfield.v2.tools

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import org.sketchfield.v2.document.CanvasObject
import org.sketchfield.v2.document.FillObject
import org.sketchfield.v2.document.SceneDocument
import org.sketchfield.v2.document.StrokeObject
import org.sketchfield.v2.document.WorldBounds
import org.sketchfield.v2.ink.InputPoint
import org.sketchfield.v2.ink.PackedSamples

/** Industrial-design shape primitives for crisp diagrams & product ideation. */
enum class ShapeKind(val label: String) {
    LINE("Straight line"),
    ARROW("Arrow"),
    RECTANGLE("Rectangle"),
    ROUNDED_RECT("Rounded box"),
    ELLIPSE("Ellipse"),
    DIAMOND("Diamond");
}

/** Stroke line pattern for straight lines and geometric shapes. */
enum class LineStyle(val wire: Int, val label: String) {
    SOLID(0, "Solid"),
    DASHED(1, "Dashed"),
    DOTTED(2, "Dotted");

    companion object {
        fun decode(wire: Int): LineStyle = entries.firstOrNull { it.wire == wire } ?: SOLID
    }
}

object ShapeGenerator {
    private const val MAX_SEGMENTS = 180

    fun build(kind: ShapeKind, start: InputPoint, end: InputPoint, angleSnap: Boolean): List<InputPoint> {
        val tEnd = if (angleSnap && (kind == ShapeKind.LINE || kind == ShapeKind.ARROW)) snap15(start, end) else end
        val p = ((start.pressure + tEnd.pressure) * 0.5f).coerceIn(0.4f, 0.85f)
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
        val p = ((start.pressure + tEnd.pressure) * 0.5f).coerceIn(0.4f, 0.85f)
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
        val dx = b.x - a.x; val dy = b.y - a.y
        val len = hypot(dx, dy).coerceAtLeast(1.0)
        val head = (len * 0.18).coerceIn(10.0, 36.0)
        val ang = atan2(dy, dx)
        val wing = Math.toRadians(28.0)
        val lx = b.x - head * cos(ang - wing); val ly = b.y - head * sin(ang - wing)
        val rx = b.x - head * cos(ang + wing); val ry = b.y - head * sin(ang + wing)
        return listOf(
            InputPoint(a.x, a.y, t, p),
            InputPoint(b.x, b.y, t, p),
            InputPoint(lx, ly, t, p),
            InputPoint(b.x, b.y, t, p),
            InputPoint(rx, ry, t, p),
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

/** Floating interactive industrial-design straightedge in screen coordinates. */
class RulerGuide {
    var visible = false
    var centerX = 500.0
    var centerY = 500.0
    var angleRad = 0.0
    var halfWidth = 34.0
    var halfLength = 520.0

    fun reset(viewW: Int, viewH: Int, density: Float) {
        centerX = viewW * 0.5
        centerY = viewH * 0.5
        angleRad = 0.0
        halfWidth = 30.0 * density
        halfLength = maxOf(viewW, viewH) * 0.45
    }

    fun closeButtonCenter(): Pair<Double, Double> {
        val c = cos(angleRad); val s = sin(angleRad)
        val offset = halfLength * 0.42
        return (centerX + c * offset) to (centerY + s * offset)
    }

    fun hitTestClose(sx: Double, sy: Double, radiusPx: Double): Boolean {
        val (cx, cy) = closeButtonCenter()
        return hypot(sx - cx, sy - cy) <= radiusPx
    }

    fun hitTestBody(sx: Double, sy: Double): Boolean {
        val dx = sx - centerX; val dy = sy - centerY
        val c = cos(-angleRad); val s = sin(-angleRad)
        val lx = dx * c - dy * s
        val ly = dx * s + dy * c
        return abs(lx) <= halfLength && abs(ly) <= halfWidth
    }

    fun translate(dx: Double, dy: Double) {
        centerX += dx; centerY += dy
    }

    fun transformTwoFinger(ox0: Double, oy0: Double, ox1: Double, oy1: Double, nx0: Double, ny0: Double, nx1: Double, ny1: Double, snap15: Boolean) {
        val ocx = (ox0 + ox1) * 0.5; val ocy = (oy0 + oy1) * 0.5
        val ncx = (nx0 + nx1) * 0.5; val ncy = (ny0 + ny1) * 0.5
        centerX += (ncx - ocx); centerY += (ncy - ocy)
        val oAng = atan2(oy1 - oy0, ox1 - ox0)
        val nAng = atan2(ny1 - ny0, nx1 - nx0)
        var dAng = nAng - oAng
        while (dAng > PI) dAng -= 2.0 * PI
        while (dAng < -PI) dAng += 2.0 * PI
        angleRad += dAng
        if (snap15) {
            val step = Math.toRadians(15.0)
            val nearest = (angleRad / step).roundToInt() * step
            if (abs(angleRad - nearest) < Math.toRadians(2.8)) angleRad = nearest
        }
    }

    data class Projection(val sx: Double, val sy: Double, val edgeSign: Int)

    fun projectStylus(sx: Double, sy: Double, lockedEdge: Int, snapBandPx: Double): Projection? {
        val dx = sx - centerX; val dy = sy - centerY
        val c = cos(-angleRad); val s = sin(-angleRad)
        val lx = dx * c - dy * s
        val ly = dx * s + dy * c
        val edge = if (lockedEdge != 0) lockedEdge else {
            val topDist = abs(ly + halfWidth)
            val botDist = abs(ly - halfWidth)
            when {
                topDist <= snapBandPx && topDist <= botDist -> -1
                botDist <= snapBandPx -> +1
                else -> return null
            }
        }
        val clampedX = lx.coerceIn(-halfLength, halfLength)
        val edgeY = edge * halfWidth
        val rc = cos(angleRad); val rs = sin(angleRad)
        return Projection(centerX + clampedX * rc - edgeY * rs, centerY + clampedX * rs + edgeY * rc, edge)
    }
}

/** Real-time product-sketching Symmetry / Mirror guide anchored in world space (with arbitrary angle). */
class SymmetryGuide {
    enum class Mode(val label: String) {
        OFF("Off"),
        VERTICAL("Vertical mirror"),
        HORIZONTAL("Horizontal mirror"),
        QUADRANT("4-Way mirror");
    }

    data class LineSegment(val x0: Double, val y0: Double, val x1: Double, val y1: Double)

    var mode: Mode = Mode.OFF
    var axisX: Double = 0.0
    var axisY: Double = 0.0
    /** World-space rotation of the symmetry frame (0 = world X/Y; -camera.angleRad aligns to screen). */
    var angleRad: Double = 0.0
    var locked: Boolean = false
    val active: Boolean get() = mode != Mode.OFF

    fun copy(): SymmetryGuide = SymmetryGuide().also {
        it.mode = mode
        it.axisX = axisX
        it.axisY = axisY
        it.angleRad = angleRad
        it.locked = locked
    }

    /** Unit direction vector of the "horizontal" symmetry axis in world space. */
    fun horizDirX(): Double = cos(angleRad)
    fun horizDirY(): Double = sin(angleRad)

    /** Unit direction vector of the "vertical" symmetry axis in world space. */
    fun vertDirX(): Double = -sin(angleRad)
    fun vertDirY(): Double = cos(angleRad)

    /**
     * Compute a world-space segment along the infinite symmetry line anchored to the closest
     * point to ([refWx], [refWy]), extending ±[halfSpanWorld]. Guarantees the drawn guide line
     * spans edge-to-edge at any zoom level and distance from ([axisX], [axisY]).
     */
    fun axisSegmentNear(refWx: Double, refWy: Double, halfSpanWorld: Double, isVertical: Boolean): LineSegment {
        val dx = if (isVertical) vertDirX() else horizDirX()
        val dy = if (isVertical) vertDirY() else horizDirY()
        val t = (refWx - axisX) * dx + (refWy - axisY) * dy
        val qx = axisX + t * dx
        val qy = axisY + t * dy
        return LineSegment(
            qx - dx * halfSpanWorld,
            qy - dy * halfSpanWorld,
            qx + dx * halfSpanWorld,
            qy + dy * halfSpanWorld,
        )
    }

    /** Mirror a single world-space point across active symmetry planes (including the original point). */
    fun mirrorPoints(wx: Double, wy: Double): List<Pair<Double, Double>> {
        if (!active) return listOf(wx to wy)
        val c = cos(angleRad); val s = sin(angleRad)
        fun flipVert(x: Double, y: Double): Pair<Double, Double> {
            val du = (x - axisX) * c + (y - axisY) * s
            return (x - 2.0 * du * c) to (y - 2.0 * du * s)
        }
        fun flipHoriz(x: Double, y: Double): Pair<Double, Double> {
            val dv = -(x - axisX) * s + (y - axisY) * c
            return (x + 2.0 * dv * s) to (y - 2.0 * dv * c)
        }
        return when (mode) {
            Mode.OFF -> listOf(wx to wy)
            Mode.VERTICAL -> listOf(wx to wy, flipVert(wx, wy))
            Mode.HORIZONTAL -> listOf(wx to wy, flipHoriz(wx, wy))
            Mode.QUADRANT -> {
                val fv = flipVert(wx, wy)
                listOf(wx to wy, fv, flipHoriz(wx, wy), flipHoriz(fv.first, fv.second))
            }
        }
    }

    fun mirrorBatches(samples: PackedSamples): List<PackedSamples> {
        if (!active) return listOf(samples)
        val c = cos(angleRad); val s = sin(angleRad)
        fun flipVert(src: PackedSamples): PackedSamples {
            val n = src.size
            val nxs = DoubleArray(n)
            val nys = DoubleArray(n)
            for (i in 0 until n) {
                val x = src.xs[i]; val y = src.ys[i]
                val du = (x - axisX) * c + (y - axisY) * s
                nxs[i] = x - 2.0 * du * c
                nys[i] = y - 2.0 * du * s
            }
            return PackedSamples(nxs, nys, src.times.copyOf(), src.pressures.copyOf(), src.tilts.copyOf())
        }
        fun flipHoriz(src: PackedSamples): PackedSamples {
            val n = src.size
            val nxs = DoubleArray(n)
            val nys = DoubleArray(n)
            for (i in 0 until n) {
                val x = src.xs[i]; val y = src.ys[i]
                val dv = -(x - axisX) * s + (y - axisY) * c
                nxs[i] = x + 2.0 * dv * s
                nys[i] = y - 2.0 * dv * c
            }
            return PackedSamples(nxs, nys, src.times.copyOf(), src.pressures.copyOf(), src.tilts.copyOf())
        }
        return when (mode) {
            Mode.OFF -> listOf(samples)
            Mode.VERTICAL -> listOf(samples, flipVert(samples))
            Mode.HORIZONTAL -> listOf(samples, flipHoriz(samples))
            Mode.QUADRANT -> {
                val fv = flipVert(samples)
                listOf(samples, fv, flipHoriz(samples), flipHoriz(fv))
            }
        }
    }
}

/** Pure-Kotlin Lasso polygon & tap selection across unified CanvasObjects in the active layer. */
object LassoSelector {
    fun select(document: SceneDocument, polygon: List<InputPoint>, tapTolerance: Double): Set<Long> {
        val activeId = document.activeLayerId
        val out = LinkedHashSet<Long>()
        if (polygon.isEmpty()) return out
        val isTap = polygon.size <= 3 || run {
            val first = polygon.first()
            polygon.all { hypot(it.x - first.x, it.y - first.y) <= tapTolerance }
        }
        if (isTap) {
            val p = polygon.first()
            val probe = WorldBounds(p.x - tapTolerance, p.y - tapTolerance, p.x + tapTolerance, p.y + tapTolerance)
            for (obj in document.queryBounds(probe).asReversed()) {
                if (obj.layerId != activeId) continue
                val hit = when (obj) {
                    is StrokeObject -> obj.hitTest(p.x, p.y, tapTolerance)
                    is FillObject -> obj.hitTest(p.x, p.y)
                    else -> obj.bounds.expand(tapTolerance).intersects(p.x, p.y, p.x, p.y)
                }
                if (hit) {
                    out.add(obj.id)
                    break
                }
            }
            return out
        }
        var minX = Double.POSITIVE_INFINITY; var maxX = Double.NEGATIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY; var maxY = Double.NEGATIVE_INFINITY
        for (pt in polygon) {
            if (pt.x < minX) minX = pt.x; if (pt.x > maxX) maxX = pt.x
            if (pt.y < minY) minY = pt.y; if (pt.y > maxY) maxY = pt.y
        }
        val polyBounds = WorldBounds(minX, minY, maxX, maxY)
        for (obj in document.queryBounds(polyBounds)) {
            if (obj.layerId != activeId) continue
            val inside = when (obj) {
                is StrokeObject -> {
                    val s = obj.samples
                    val step = (s.size / 12).coerceAtLeast(1)
                    var hit = false
                    var i = 0
                    while (i < s.size) {
                        if (pointInPoly(s.x(i), s.y(i), polygon)) { hit = true; break }
                        i += step
                    }
                    hit
                }
                else -> pointInPoly((obj.bounds.left + obj.bounds.right) * 0.5, (obj.bounds.top + obj.bounds.bottom) * 0.5, polygon)
            }
            if (inside) out.add(obj.id)
        }
        return out
    }

    private fun pointInPoly(x: Double, y: Double, poly: List<InputPoint>): Boolean {
        var inside = false
        var j = poly.lastIndex
        for (i in poly.indices) {
            val xi = poly[i].x; val yi = poly[i].y
            val xj = poly[j].x; val yj = poly[j].y
            if ((yi > y) != (yj > y) && x < (xj - xi) * (y - yi) / ((yj - yi).takeIf { abs(it) > 1e-12 } ?: 1e-12) + xi) {
                inside = !inside
            }
            j = i
        }
        return inside
    }
}

/**
 * Hold-to-snap freehand shape recognizer built on [ShapeInk].
 * Recognizes straight lines, tilted/orthogonal rectangles & squares, triangles, and ellipses/circles
 * when the stylus pauses still at the end of a stroke (>= [minHoldMs]). Works identically on BOOX
 * raw-ink strokes and GPU WYSIWYG strokes with zero extra latency during normal freehand drawing.
 */
object ShapeRecognizer {
    /** Recognize a crisp geometric shape from stroke samples (used by live hold-still timer). */
    fun recognizeLiveSnap(
        samples: PackedSamples,
        cameraScale: Double,
        minSizePx: Double = 18.0,
    ): PackedSamples? {
        val n = samples.size
        if (n < 5) return null
        val scale = cameraScale.coerceAtLeast(0.05)
        // Trim trailing stationary hold-jitter points (< 3.5 px around endpoint) so micro-tremor
        // during the 380 ms hold never distorts small shapes or inflates travel length.
        val endX = samples.x(n - 1)
        val endY = samples.y(n - 1)
        val jitterRad = 3.5 / scale
        var bodyEnd = n - 1
        while (bodyEnd > 4 && hypot(samples.x(bodyEnd - 1) - endX, samples.y(bodyEnd - 1) - endY) <= jitterRad) {
            bodyEnd--
        }
        val count = (bodyEnd + 1).coerceIn(5, n)
        val viewSamples = ArrayList<StrokeSample>(count)
        var pSum = 0f
        for (i in 0 until count) {
            val p = samples.pressure(i)
            pSum += p
            viewSamples.add(
                StrokeSample(
                    x = samples.x(i) * scale,
                    y = samples.y(i) * scale,
                    timeMs = samples.timeMs(i),
                    pressure = p,
                )
            )
        }
        val recognized = ShapeInk.recognize(viewSamples, minSize = minSizePx) ?: return null
        if (recognized.size < 2) return null
        val avgP = (pSum / count).coerceIn(0.35f, 0.85f)
        val inv = 1.0 / scale
        val out = ArrayList<InputPoint>(recognized.size)
        for (s in recognized) {
            out.add(InputPoint(s.x * inv, s.y * inv, s.timeMs, avgP, 0f))
        }
        return PackedSamples.from(out)
    }

    fun recognizeHoldSnap(
        samples: PackedSamples,
        cameraScale: Double,
        minHoldMs: Long = 380L,
        holdRadiusPx: Double = 14.0,
        minSizePx: Double = 18.0,
    ): PackedSamples? {
        val n = samples.size
        if (n < 5) return null
        val scale = cameraScale.coerceAtLeast(0.05)
        val holdRadWorld = holdRadiusPx / scale
        val endX = samples.x(n - 1)
        val endY = samples.y(n - 1)
        val endT = samples.timeMs(n - 1)
        var dwellStart = n - 1
        while (dwellStart > 0 && hypot(samples.x(dwellStart - 1) - endX, samples.y(dwellStart - 1) - endY) <= holdRadWorld) {
            dwellStart--
        }
        val dwellMs = endT - samples.timeMs(dwellStart)
        if (dwellMs < minHoldMs) return null

        val bodyCount = (dwellStart + 1).coerceIn(5, n)
        val body = if (bodyCount == n) samples else PackedSamples(
            samples.xs.copyOf(bodyCount),
            samples.ys.copyOf(bodyCount),
            samples.times.copyOf(bodyCount),
            samples.pressures.copyOf(bodyCount),
            samples.tilts.copyOf(bodyCount),
        )
        return recognizeLiveSnap(body, scale, minSizePx)
    }
}
