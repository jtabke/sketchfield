package org.sketchfield.v2.tools

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import org.sketchfield.v2.document.CanvasObject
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

object ShapeGenerator {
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

/** Real-time product-sketching Symmetry / Mirror guide in world space. */
class SymmetryGuide {
    enum class Mode(val label: String) {
        OFF("Off"),
        VERTICAL("Vertical mirror"),
        HORIZONTAL("Horizontal mirror"),
        QUADRANT("4-Way mirror");
    }

    var mode: Mode = Mode.OFF
    var axisX: Double = 0.0
    var axisY: Double = 0.0
    val active: Boolean get() = mode != Mode.OFF

    fun mirrorBatches(samples: PackedSamples): List<PackedSamples> {
        if (!active) return listOf(samples)
        fun flipX(src: PackedSamples) = PackedSamples(
            DoubleArray(src.size) { 2.0 * axisX - src.xs[it] },
            src.ys.copyOf(), src.times.copyOf(), src.pressures.copyOf(), src.tilts.copyOf(),
        )
        fun flipY(src: PackedSamples) = PackedSamples(
            src.xs.copyOf(),
            DoubleArray(src.size) { 2.0 * axisY - src.ys[it] },
            src.times.copyOf(), src.pressures.copyOf(), src.tilts.copyOf(),
        )
        return when (mode) {
            Mode.OFF -> listOf(samples)
            Mode.VERTICAL -> listOf(samples, flipX(samples))
            Mode.HORIZONTAL -> listOf(samples, flipY(samples))
            Mode.QUADRANT -> {
                val fx = flipX(samples)
                listOf(samples, fx, flipY(samples), flipY(fx))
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
            for (obj in document.objects.asReversed()) {
                if (obj.layerId != activeId) continue
                val hit = when (obj) {
                    is StrokeObject -> obj.hitTest(p.x, p.y, tapTolerance)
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
        for (obj in document.objects) {
            if (obj.layerId != activeId || !obj.bounds.intersects(polyBounds)) continue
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
 * Hold-to-snap freehand shape recognizer built on [org.sketchfield.core.ink.ShapeInk].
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
        val viewSamples = ArrayList<org.sketchfield.core.ink.StrokeSample>(count)
        var pSum = 0f
        for (i in 0 until count) {
            val p = samples.pressure(i)
            pSum += p
            viewSamples.add(
                org.sketchfield.core.ink.StrokeSample(
                    x = samples.x(i) * scale,
                    y = samples.y(i) * scale,
                    timeMs = samples.timeMs(i),
                    pressure = p,
                )
            )
        }
        val recognized = org.sketchfield.core.ink.ShapeInk.recognize(viewSamples, minSize = minSizePx) ?: return null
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
