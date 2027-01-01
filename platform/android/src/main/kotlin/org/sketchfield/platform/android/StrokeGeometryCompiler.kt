package org.sketchfield.platform.android

import android.graphics.Path
import kotlin.math.abs
import kotlin.math.sqrt
import org.sketchfield.v2.document.StrokeObject
import org.sketchfield.v2.ink.BlendKind
import org.sketchfield.v2.ink.LineStyle
import org.sketchfield.v2.ink.PackedSamples
import org.sketchfield.v2.ink.ProductBrush
import org.sketchfield.v2.ink.StylusCalibration

/**
 * Compiles and caches origin-relative world-space vector [Path]s for committed [StrokeObject]s
 * (preserving full Double infinite-canvas precision) and provides shared marker-pass splitting.
 */
internal class StrokeGeometryCompiler {
    sealed interface CachedStroke {
        val originX: Double
        val originY: Double
        val widthScale: Float
        val flow: Float
        val lineStyle: LineStyle

        class ConstantPath(
            override val originX: Double,
            override val originY: Double,
            override val widthScale: Float,
            override val flow: Float,
            override val lineStyle: LineStyle,
            val strokeWidthWorld: Float,
            val path: Path?,
            val dotRadius: Float,
        ) : CachedStroke

        class MarkerPass(
            val path: Path?,
            val dotX: Float,
            val dotY: Float,
        )

        class MarkerPasses(
            override val originX: Double,
            override val originY: Double,
            override val widthScale: Float,
            override val flow: Float,
            override val lineStyle: LineStyle,
            val strokeWidthWorld: Float,
            val passes: List<MarkerPass>,
        ) : CachedStroke

        class RibbonPath(
            override val originX: Double,
            override val originY: Double,
            override val widthScale: Float,
            override val flow: Float,
            override val lineStyle: LineStyle,
            val path: Path,
        ) : CachedStroke

        class PencilRun(val path: Path, val band: Int, val alpha: Int)

        class PencilRuns(
            override val originX: Double,
            override val originY: Double,
            override val widthScale: Float,
            override val flow: Float,
            override val lineStyle: LineStyle,
            val runs: List<PencilRun>,
        ) : CachedStroke

        class DashedPath(
            override val originX: Double,
            override val originY: Double,
            override val widthScale: Float,
            override val flow: Float,
            override val lineStyle: LineStyle,
            val brush: ProductBrush,
            val strokeWidthWorld: Float,
            val path: Path?,
            val dotRadius: Float,
            val pencilBand: Int = 1,
            val pencilAlpha: Int = 220,
        ) : CachedStroke

        class DottedPath(
            override val originX: Double,
            override val originY: Double,
            override val widthScale: Float,
            override val flow: Float,
            override val lineStyle: LineStyle,
            val brush: ProductBrush,
            val strokeWidthWorld: Float,
            val path: Path,
            val pencilBand: Int = 1,
            val pencilAlpha: Int = 220,
        ) : CachedStroke
    }

    private sealed interface MarkerPassState {
        data class AwaitingHeading(val passStart: Int) : MarkerPassState
        class Tracking(
            var passStart: Int,
            var refDx: Float,
            var refDy: Float,
        ) : MarkerPassState
    }

    data class PencilRunKey(val band: Int, val alpha: Int)

    private class LiveMarkerState(
        val originX: Double,
        val originY: Double,
        val widthScale: Float,
        val flow: Float,
        val w: Float,
    ) {
        var compiledCount: Int = 1
        var xs = FloatArray(128)
        var ys = FloatArray(128)
        var arcs = FloatArray(128)
        var m: Int = 1
        var passState: MarkerPassState = MarkerPassState.AwaitingHeading(passStart = 0)
        val passes = ArrayList<CachedStroke.MarkerPass>(8).apply {
            add(CachedStroke.MarkerPass(null, 0f, 0f))
        }
        var activePath: Path? = null

        fun ensureCap(need: Int) {
            if (need <= xs.size) return
            var next = xs.size
            while (next < need) next *= 2
            xs = xs.copyOf(next)
            ys = ys.copyOf(next)
            arcs = arcs.copyOf(next)
        }
    }

    private val strokeCache = HashMap<Long, CachedStroke>(256)
    private var liveMarkerState: LiveMarkerState? = null

    // Reusable ribbon buffers (zero allocation per stroke).
    private var ribX = FloatArray(128)
    private var ribY = FloatArray(128)
    private var ribR = FloatArray(128)
    private var ribLx = FloatArray(128)
    private var ribLy = FloatArray(128)
    private var ribRx = FloatArray(128)
    private var ribRy = FloatArray(128)

    val size: Int get() = strokeCache.size

    fun clear() {
        strokeCache.clear()
        liveMarkerState = null
    }

    fun pruneDead(liveIds: Set<Long>) {
        strokeCache.keys.retainAll(liveIds)
    }

    fun getOrCompile(obj: StrokeObject): CachedStroke {
        val existing = strokeCache[obj.id]
        return if (existing != null &&
            existing.originX == obj.samples.x(0) &&
            existing.originY == obj.samples.y(0) &&
            existing.widthScale == obj.widthScale &&
            existing.lineStyle == obj.lineStyle
        ) {
            existing
        } else {
            compile(obj.samples, obj.brush, obj.widthScale, flow = 1.0f, lineStyle = obj.lineStyle)
                .also { strokeCache[obj.id] = it }
        }
    }

    fun compile(
        samples: PackedSamples,
        brush: ProductBrush,
        widthScale: Float,
        flow: Float = 1.0f,
        fastLivePreview: Boolean = false,
        lineStyle: LineStyle = LineStyle.SOLID,
    ): CachedStroke {
        val ox = samples.x(0); val oy = samples.y(0)
        val n = samples.size

        if (lineStyle == LineStyle.DASHED) {
            return compileDashedPath(ox, oy, widthScale, flow, brush, samples)
        }
        if (lineStyle == LineStyle.DOTTED) {
            return compileDottedPath(ox, oy, widthScale, flow, brush, samples)
        }

        if (!brush.pressureSensitive && brush.profile.blendKind != BlendKind.CHISEL_NIB) {
            val w = brush.widthAt(0.5f, widthScale).coerceAtLeast(0.02f)
            if (brush == ProductBrush.MARKER) {
                if (fastLivePreview) {
                    return compileLiveMarker(ox, oy, widthScale, flow, samples, w)
                }
                return compileMarkerPasses(ox, oy, widthScale, flow, samples, w)
            }
            if (n == 1) return CachedStroke.ConstantPath(ox, oy, widthScale, flow, LineStyle.SOLID, w, null, w * 0.5f)
            val p = Path()
            p.moveTo(0f, 0f)
            var lx = 0f; var ly = 0f; var moved = false
            val minStep = minOf(0.4f, w * 0.2f).coerceAtLeast(0.01f)
            for (i in 1 until n) {
                val x = (samples.x(i) - ox).toFloat()
                val y = (samples.y(i) - oy).toFloat()
                if (i < n - 1 && abs(x - lx) < minStep && abs(y - ly) < minStep) continue
                p.lineTo(x, y)
                lx = x; ly = y; moved = true
            }
            return CachedStroke.ConstantPath(ox, oy, widthScale, flow, LineStyle.SOLID, w, if (moved) p else null, w * 0.5f)
        }

        if (brush == ProductBrush.PENCIL && !fastLivePreview) {
            return compilePencilRuns(ox, oy, widthScale, flow, samples)
        }
        return compileOpaqueRibbon(ox, oy, widthScale, flow, brush, samples)
    }

    private fun ensureCap(need: Int) {
        if (need <= ribX.size) return
        var next = ribX.size
        while (next < need) next *= 2
        ribX = ribX.copyOf(next); ribY = ribY.copyOf(next); ribR = ribR.copyOf(next)
        ribLx = ribLx.copyOf(next); ribLy = ribLy.copyOf(next)
        ribRx = ribRx.copyOf(next); ribRy = ribRy.copyOf(next)
    }

    private fun compileLiveMarker(
        ox: Double,
        oy: Double,
        widthScale: Float,
        flow: Float,
        samples: PackedSamples,
        w: Float,
    ): CachedStroke.MarkerPasses {
        val n = samples.size
        val existing = liveMarkerState
        val st = if (existing != null &&
            existing.originX == ox &&
            existing.originY == oy &&
            existing.widthScale == widthScale &&
            existing.flow == flow &&
            n >= existing.compiledCount
        ) {
            existing
        } else {
            LiveMarkerState(ox, oy, widthScale, flow, w).also { liveMarkerState = it }
        }

        if (n <= st.compiledCount) {
            return CachedStroke.MarkerPasses(ox, oy, widthScale, flow, LineStyle.SOLID, w, st.passes)
        }

        val minStep = minOf(0.8f, w * 0.12f).coerceAtLeast(0.02f)
        val minSeg = minOf(0.5f, w * 0.08f).coerceAtLeast(0.01f)
        val minTurnArc = (w * 0.50f).coerceAtLeast(0.15f)
        val minCrossArc = (w * 2.0f).coerceAtLeast(0.6f)
        val crossRadSq = (w * 0.58f) * (w * 0.58f)

        for (i in st.compiledCount until n) {
            val sx = (samples.x(i) - ox).toFloat()
            val sy = (samples.y(i) - oy).toFloat()
            val prevIdx = st.m - 1
            val dx = sx - st.xs[prevIdx]
            val dy = sy - st.ys[prevIdx]
            val d = sqrt(dx * dx + dy * dy)
            if (d < minStep) continue

            val curIdx = st.m
            st.ensureCap(curIdx + 1)
            st.xs[curIdx] = sx
            st.ys[curIdx] = sy
            st.arcs[curIdx] = st.arcs[prevIdx] + d
            st.m = curIdx + 1

            var startedNewPass = false
            if (d >= minSeg) {
                val ux = dx / d
                val uy = dy / d
                when (val ps = st.passState) {
                    is MarkerPassState.AwaitingHeading -> {
                        st.passState = MarkerPassState.Tracking(ps.passStart, ux, uy)
                    }
                    is MarkerPassState.Tracking -> {
                        val passArc = st.arcs[curIdx] - st.arcs[ps.passStart]
                        var shouldSplit = false
                        if (passArc >= minTurnArc && (ps.refDx * ux + ps.refDy * uy) < -0.20f) {
                            shouldSplit = true
                        } else if (passArc >= minCrossArc && curIdx - ps.passStart >= 6) {
                            val curArc = st.arcs[curIdx]
                            var checks = 0
                            var j = curIdx - 4
                            while (j >= ps.passStart && checks < 64) {
                                if (curArc - st.arcs[j] >= minCrossArc) {
                                    val ex = sx - st.xs[j]
                                    val ey = sy - st.ys[j]
                                    if (ex * ex + ey * ey < crossRadSq) {
                                        shouldSplit = true
                                        break
                                    }
                                    checks++
                                }
                                j -= 2
                            }
                        }
                        if (shouldSplit && prevIdx > ps.passStart) {
                            val newPath = Path()
                            newPath.moveTo(st.xs[prevIdx], st.ys[prevIdx])
                            newPath.lineTo(sx, sy)
                            st.passes.add(CachedStroke.MarkerPass(newPath, st.xs[prevIdx], st.ys[prevIdx]))
                            st.activePath = newPath
                            ps.passStart = prevIdx
                            ps.refDx = ux
                            ps.refDy = uy
                            startedNewPass = true
                        } else {
                            val bx = ps.refDx * 0.72f + ux * 0.28f
                            val by = ps.refDy * 0.72f + uy * 0.28f
                            val bl = sqrt(bx * bx + by * by)
                            if (bl > 1e-4f) {
                                ps.refDx = bx / bl
                                ps.refDy = by / bl
                            }
                        }
                    }
                }
            }
            if (!startedNewPass) {
                val curPath = st.activePath
                if (curPath == null) {
                    val p = Path()
                    p.moveTo(st.xs[prevIdx], st.ys[prevIdx])
                    p.lineTo(sx, sy)
                    st.activePath = p
                    st.passes[st.passes.lastIndex] = CachedStroke.MarkerPass(p, st.xs[prevIdx], st.ys[prevIdx])
                } else {
                    curPath.lineTo(sx, sy)
                }
            }
        }
        st.compiledCount = n
        return CachedStroke.MarkerPasses(ox, oy, widthScale, flow, LineStyle.SOLID, w, st.passes)
    }

    private fun buildFilteredPolyline(
        ox: Double,
        oy: Double,
        samples: PackedSamples,
        minStep: Float,
    ): Int {
        val n = samples.size
        ensureCap(1)
        ribX[0] = 0f; ribY[0] = 0f; ribR[0] = 0f
        var m = 1
        for (i in 1 until n) {
            val sx = (samples.x(i) - ox).toFloat()
            val sy = (samples.y(i) - oy).toFloat()
            val dx = sx - ribX[m - 1]
            val dy = sy - ribY[m - 1]
            val d = sqrt(dx * dx + dy * dy)
            if (i < n - 1 && d < minStep) continue
            if (d <= 1e-5f) continue
            ensureCap(m + 1)
            ribX[m] = sx; ribY[m] = sy; ribR[m] = ribR[m - 1] + d
            m++
        }
        return m
    }

    private fun averagePressureAndTilt(brush: ProductBrush, samples: PackedSamples): Pair<Float, Float> {
        if (!brush.pressureSensitive) return 0.5f to 0f
        val n = samples.size
        var sumP = 0f
        var sumT = 0f
        for (i in 0 until n) {
            sumP += samples.pressure(i)
            if (brush.tiltSensitive) sumT += samples.tiltRad(i)
        }
        return (sumP / n) to (if (brush.tiltSensitive) sumT / n else 0f)
    }

    private fun compileDashedPath(
        ox: Double,
        oy: Double,
        widthScale: Float,
        flow: Float,
        brush: ProductBrush,
        samples: PackedSamples,
    ): CachedStroke.DashedPath {
        val (avgP, avgT) = averagePressureAndTilt(brush, samples)
        val w = brush.widthAt(avgP, widthScale, avgT).coerceAtLeast(0.02f)
        val band = if (brush == ProductBrush.PENCIL) grainBand(avgP) else 1
        val pAlpha = if (brush == ProductBrush.PENCIL) quantizeAlpha(StylusCalibration.pencilAlpha(avgP, avgT, flow)) else 255
        if (samples.size <= 1) {
            return CachedStroke.DashedPath(ox, oy, widthScale, flow, LineStyle.DASHED, brush, w, null, w * 0.5f, band, pAlpha)
        }
        val minStep = minOf(0.5f, w * 0.15f).coerceAtLeast(0.01f)
        val m = buildFilteredPolyline(ox, oy, samples, minStep)
        val totalLen = ribR[m - 1]
        if (m <= 1 || totalLen <= 1e-4f) {
            return CachedStroke.DashedPath(ox, oy, widthScale, flow, LineStyle.DASHED, brush, w, null, w * 0.5f, band, pAlpha)
        }

        var dashLen = maxOf(14f, w * 3.8f)
        var gapLen = maxOf(10f, w * 2.6f)
        val cycle = dashLen + gapLen
        val maxSegments = 180f
        if (totalLen / cycle > maxSegments) {
            val scale = totalLen / (maxSegments * cycle)
            dashLen *= scale
            gapLen *= scale
        }

        val out = Path()
        var inDash = true
        var remaining = dashLen
        var dashOpen = false
        for (i in 1 until m) {
            val x0 = ribX[i - 1]; val y0 = ribY[i - 1]
            val dx = ribX[i] - x0; val dy = ribY[i] - y0
            val segLen = ribR[i] - ribR[i - 1]
            if (segLen <= 1e-5f) continue
            var offset = 0f
            while (offset < segLen - 1e-5f) {
                val step = minOf(remaining, segLen - offset)
                val nextOffset = offset + step
                if (inDash) {
                    if (!dashOpen) {
                        val t0 = offset / segLen
                        out.moveTo(x0 + dx * t0, y0 + dy * t0)
                        dashOpen = true
                    }
                    val t1 = nextOffset / segLen
                    out.lineTo(x0 + dx * t1, y0 + dy * t1)
                }
                offset = nextOffset
                remaining -= step
                if (remaining <= 1e-4f) {
                    inDash = !inDash
                    remaining = if (inDash) dashLen else gapLen
                    dashOpen = false
                }
            }
        }
        return CachedStroke.DashedPath(
            ox, oy, widthScale, flow, LineStyle.DASHED, brush, w,
            if (out.isEmpty) null else out, w * 0.5f, band, pAlpha,
        )
    }

    private fun compileDottedPath(
        ox: Double,
        oy: Double,
        widthScale: Float,
        flow: Float,
        brush: ProductBrush,
        samples: PackedSamples,
    ): CachedStroke.DottedPath {
        val (avgP, avgT) = averagePressureAndTilt(brush, samples)
        val w = brush.widthAt(avgP, widthScale, avgT).coerceAtLeast(0.02f)
        val dotR = (w * 0.52f).coerceAtLeast(0.02f)
        val band = if (brush == ProductBrush.PENCIL) grainBand(avgP) else 1
        val pAlpha = if (brush == ProductBrush.PENCIL) quantizeAlpha(StylusCalibration.pencilAlpha(avgP, avgT, flow)) else 255
        val out = Path()
        if (samples.size <= 1) {
            out.addCircle(0f, 0f, dotR, Path.Direction.CCW)
            return CachedStroke.DottedPath(ox, oy, widthScale, flow, LineStyle.DOTTED, brush, w, out, band, pAlpha)
        }
        val minStep = minOf(0.5f, w * 0.15f).coerceAtLeast(0.01f)
        val m = buildFilteredPolyline(ox, oy, samples, minStep)
        val totalLen = ribR[m - 1]
        if (m <= 1 || totalLen <= 1e-4f) {
            out.addCircle(0f, 0f, dotR, Path.Direction.CCW)
            return CachedStroke.DottedPath(ox, oy, widthScale, flow, LineStyle.DOTTED, brush, w, out, band, pAlpha)
        }

        val maxDots = 180
        val spacing = maxOf(maxOf(9f, w * 2.4f), totalLen / (maxDots - 1).toFloat())
        out.addCircle(ribX[0], ribY[0], dotR, Path.Direction.CCW)
        var dots = 1
        var s = spacing
        var segIdx = 0
        while (s <= totalLen + 1e-3f && dots < maxDots) {
            val target = minOf(s, totalLen)
            while (segIdx < m - 2 && ribR[segIdx + 1] < target) segIdx++
            val a0 = ribR[segIdx]
            val a1 = ribR[segIdx + 1]
            val segLen = a1 - a0
            val t = if (segLen > 1e-5f) ((target - a0) / segLen).coerceIn(0f, 1f) else 0f
            val px = ribX[segIdx] + (ribX[segIdx + 1] - ribX[segIdx]) * t
            val py = ribY[segIdx] + (ribY[segIdx + 1] - ribY[segIdx]) * t
            out.addCircle(px, py, dotR, Path.Direction.CCW)
            dots++
            s += spacing
        }
        return CachedStroke.DottedPath(ox, oy, widthScale, flow, LineStyle.DOTTED, brush, w, out, band, pAlpha)
    }

    private fun compileMarkerPasses(
        ox: Double,
        oy: Double,
        widthScale: Float,
        flow: Float,
        samples: PackedSamples,
        w: Float,
    ): CachedStroke.MarkerPasses {
        val n = samples.size
        ensureCap(1)
        ribX[0] = 0f; ribY[0] = 0f; ribR[0] = 0f
        var m = 1
        val minStep = minOf(0.8f, w * 0.12f).coerceAtLeast(0.02f)
        for (i in 1 until n) {
            val sx = (samples.x(i) - ox).toFloat()
            val sy = (samples.y(i) - oy).toFloat()
            val dx = sx - ribX[m - 1]
            val dy = sy - ribY[m - 1]
            val d = sqrt(dx * dx + dy * dy)
            if (i < n - 1 && d < minStep) continue
            ensureCap(m + 1)
            ribX[m] = sx; ribY[m] = sy; ribR[m] = ribR[m - 1] + d
            m++
        }

        val passes = ArrayList<CachedStroke.MarkerPass>(4)
        splitMarkerPasses(
            xs = ribX,
            ys = ribY,
            arcs = ribR,
            m = m,
            w = w,
            minTurnFloor = 0.15f,
            minCrossFloor = 0.6f,
            minSeg = minOf(0.5f, w * 0.08f).coerceAtLeast(0.01f),
        ) { startIdx, endIdx ->
            if (endIdx <= startIdx) {
                passes.add(CachedStroke.MarkerPass(null, ribX[startIdx], ribY[startIdx]))
            } else {
                val p = Path()
                p.moveTo(ribX[startIdx], ribY[startIdx])
                for (k in startIdx + 1..endIdx) p.lineTo(ribX[k], ribY[k])
                passes.add(CachedStroke.MarkerPass(p, ribX[startIdx], ribY[startIdx]))
            }
        }
        return CachedStroke.MarkerPasses(ox, oy, widthScale, flow, LineStyle.SOLID, w, passes)
    }

    private fun compileOpaqueRibbon(
        ox: Double,
        oy: Double,
        widthScale: Float,
        flow: Float,
        brush: ProductBrush,
        samples: PackedSamples,
    ): CachedStroke.RibbonPath {
        val out = Path()
        val n = samples.size
        var fx = 0f; var fy = 0f
        var fw = brush.widthAt(samples.pressure(0), widthScale, samples.tiltRad(0)).coerceAtLeast(0.02f)
        if (n == 1) {
            out.addCircle(fx, fy, fw * 0.5f, Path.Direction.CCW)
            return CachedStroke.RibbonPath(ox, oy, widthScale, flow, LineStyle.SOLID, out)
        }

        var ribN = 0
        fun push(x: Float, y: Float, r: Float) {
            ensureCap(ribN + 1)
            ribX[ribN] = x; ribY[ribN] = y; ribR[ribN] = r; ribN++
        }
        push(fx, fy, fw * 0.5f)
        for (i in 1 until n) {
            val tx = (samples.x(i) - ox).toFloat()
            val ty = (samples.y(i) - oy).toFloat()
            val tw = brush.widthAt(samples.pressure(i), widthScale, samples.tiltRad(i)).coerceAtLeast(0.02f)
            val minStep = minOf(0.5f, fw * 0.22f).coerceAtLeast(0.01f)
            val minDw = minOf(0.35f, fw * 0.12f).coerceAtLeast(0.005f)
            if (i < n - 1 && abs(tx - fx) < minStep && abs(ty - fy) < minStep && abs(tw - fw) < minDw) continue
            if (tx == fx && ty == fy) continue
            push(tx, ty, tw * 0.5f)
            fx = tx; fy = ty; fw = tw
        }
        if (brush.profile.blendKind == BlendKind.CHISEL_NIB && ribN >= 2) {
            // 40-degree calligraphy chisel axis unit vector.
            val cx = 0.7660444f
            val cy = -0.6427876f
            var smoothFactor = 1f
            var initialized = false
            for (k in 1 until ribN) {
                val dx = ribX[k] - ribX[k - 1]
                val dy = ribY[k] - ribY[k - 1]
                val len = sqrt(dx * dx + dy * dy)
                if (len > 1e-4f) {
                    val ux = dx / len
                    val uy = dy / len
                    val cross = abs(ux * cy - uy * cx)
                    val chiselFactor = 0.24f + 0.76f * cross
                    if (!initialized) {
                        smoothFactor = chiselFactor
                        ribR[0] = (ribR[0] * smoothFactor).coerceAtLeast(0.01f)
                        initialized = true
                    } else {
                        smoothFactor = smoothFactor * 0.35f + chiselFactor * 0.65f
                    }
                }
                ribR[k] = (ribR[k] * smoothFactor).coerceAtLeast(0.01f)
            }
        }
        out.addCircle(ribX[0], ribY[0], ribR[0], Path.Direction.CCW)
        appendRibbonToPath(out, ribX, ribY, ribR, ribLx, ribLy, ribRx, ribRy, ribN, addJointCaps = true)
        if (ribN >= 2 && ribR[ribN - 1] >= 0.02f) {
            out.addCircle(ribX[ribN - 1], ribY[ribN - 1], ribR[ribN - 1], Path.Direction.CCW)
        }
        return CachedStroke.RibbonPath(ox, oy, widthScale, flow, LineStyle.SOLID, out)
    }

    private fun compilePencilRuns(
        ox: Double,
        oy: Double,
        widthScale: Float,
        flow: Float,
        samples: PackedSamples,
    ): CachedStroke.PencilRuns {
        val runs = ArrayList<CachedStroke.PencilRun>(4)
        val n = samples.size
        val p0 = samples.pressure(0); val t0 = samples.tiltRad(0)
        var fx = 0f; var fy = 0f
        var fw = ProductBrush.PENCIL.widthAt(p0, widthScale, t0).coerceAtLeast(0.02f)
        var runBand = grainBand(p0)
        var runAlpha = quantizeAlpha(StylusCalibration.pencilAlpha(p0, t0, flow))

        var curPath = Path().apply { addCircle(fx, fy, fw * 0.5f, Path.Direction.CCW) }
        if (n == 1) {
            runs.add(CachedStroke.PencilRun(curPath, runBand, runAlpha))
            return CachedStroke.PencilRuns(ox, oy, widthScale, flow, LineStyle.SOLID, runs)
        }

        var ribN = 0
        fun push(x: Float, y: Float, r: Float) {
            ensureCap(ribN + 1)
            ribX[ribN] = x; ribY[ribN] = y; ribR[ribN] = r; ribN++
        }
        push(fx, fy, fw * 0.5f)
        var hasHeading = false
        var refDx = 0f
        var refDy = 0f
        var passArc = 0f
        for (i in 1 until n) {
            val sp = samples.pressure(i); val st = samples.tiltRad(i)
            val tx = (samples.x(i) - ox).toFloat()
            val ty = (samples.y(i) - oy).toFloat()
            val tw = ProductBrush.PENCIL.widthAt(sp, widthScale, st).coerceAtLeast(0.02f)
            val nextBand = grainBandWithHysteresis(sp, runBand)
            val nextAlpha = quantizeAlphaWithHysteresis(StylusCalibration.pencilAlpha(sp, st, flow), runAlpha)
            val minStep = minOf(0.5f, fw * 0.22f).coerceAtLeast(0.01f)
            val minDw = minOf(0.35f, fw * 0.12f).coerceAtLeast(0.005f)
            if (i < n - 1 && abs(tx - fx) < minStep && abs(ty - fy) < minStep && abs(tw - fw) < minDw &&
                nextBand == runBand && nextAlpha == runAlpha) continue
            if (tx == fx && ty == fy) continue

            // Split into a new PencilRun on back-and-forth direction reversals so scribble shading
            // within a single continuous stroke builds up charcoal density via BlendMode.MULTIPLY
            // + phase-shifted paper tooth just like BOOX's live STROKE_STYLE_CHARCOAL.
            val segDx = tx - fx
            val segDy = ty - fy
            val segLen = sqrt(segDx * segDx + segDy * segDy)
            passArc += segLen
            var reversed = false
            val minSeg = minOf(0.5f, fw * 0.08f).coerceAtLeast(0.01f)
            if (segLen >= minSeg) {
                val ux = segDx / segLen
                val uy = segDy / segLen
                if (!hasHeading) {
                    refDx = ux; refDy = uy; hasHeading = true
                } else {
                    val minTurnArc = (fw * 0.65f).coerceAtLeast(0.25f)
                    if (passArc >= minTurnArc && (refDx * ux + refDy * uy) < -0.20f) {
                        reversed = true
                        refDx = ux; refDy = uy; passArc = 0f
                    } else {
                        val bx = refDx * 0.72f + ux * 0.28f
                        val by = refDy * 0.72f + uy * 0.28f
                        val bl = sqrt(bx * bx + by * by)
                        if (bl > 1e-4f) {
                            refDx = bx / bl; refDy = by / bl
                        }
                    }
                }
            }

            if (nextBand != runBand || nextAlpha != runAlpha || reversed) {
                appendRibbonToPath(curPath, ribX, ribY, ribR, ribLx, ribLy, ribRx, ribRy, ribN, addJointCaps = true)
                runs.add(CachedStroke.PencilRun(curPath, runBand, runAlpha))
                ribN = 0
                curPath = Path()
                runBand = nextBand
                runAlpha = nextAlpha
                push(fx, fy, fw * 0.5f)
            }
            push(tx, ty, tw * 0.5f)
            fx = tx; fy = ty; fw = tw
        }
        appendRibbonToPath(curPath, ribX, ribY, ribR, ribLx, ribLy, ribRx, ribRy, ribN, addJointCaps = true)
        if (ribN >= 2 && ribR[ribN - 1] >= 0.02f) {
            curPath.addCircle(ribX[ribN - 1], ribY[ribN - 1], ribR[ribN - 1], Path.Direction.CCW)
        }
        runs.add(CachedStroke.PencilRun(curPath, runBand, runAlpha))
        return CachedStroke.PencilRuns(ox, oy, widthScale, flow, LineStyle.SOLID, runs)
    }

    companion object {
        fun appendRibbonToPath(
            target: Path,
            xs: FloatArray,
            ys: FloatArray,
            rs: FloatArray,
            lx: FloatArray,
            ly: FloatArray,
            rx: FloatArray,
            ry: FloatArray,
            ribN: Int,
            addJointCaps: Boolean,
        ) {
            if (ribN < 2) return
            var prevNx = 0f; var prevNy = 0f; var hasPrev = false
            for (k in 0 until ribN) {
                val nx: Float; val ny: Float
                if (k < ribN - 1) {
                    val dx = xs[k + 1] - xs[k]; val dy = ys[k + 1] - ys[k]
                    val len = sqrt(dx * dx + dy * dy)
                    if (len > 1e-4f) {
                        val snx = -dy / len; val sny = dx / len
                        if (hasPrev) {
                            val ax = prevNx + snx; val ay = prevNy + sny
                            val alenSq = ax * ax + ay * ay
                            if (alenSq > 0.1225f) {
                                val inv = 1f / sqrt(alenSq)
                                nx = ax * inv; ny = ay * inv
                            } else {
                                nx = snx; ny = sny
                                if (addJointCaps && rs[k] >= 0.02f) {
                                    target.addCircle(xs[k], ys[k], rs[k], Path.Direction.CCW)
                                }
                            }
                        } else {
                            nx = snx; ny = sny
                        }
                        prevNx = snx; prevNy = sny; hasPrev = true
                    } else if (hasPrev) {
                        nx = prevNx; ny = prevNy
                    } else {
                        nx = 0f; ny = 1f
                    }
                } else {
                    nx = if (hasPrev) prevNx else 0f
                    ny = if (hasPrev) prevNy else 1f
                }
                val r = rs[k]
                lx[k] = xs[k] + nx * r; ly[k] = ys[k] + ny * r
                rx[k] = xs[k] - nx * r; ry[k] = ys[k] - ny * r
            }
            target.moveTo(lx[0], ly[0])
            for (k in 1 until ribN) target.lineTo(lx[k], ly[k])
            for (k in ribN - 1 downTo 0) target.lineTo(rx[k], ry[k])
            target.close()
        }
        fun grainBand(p: Float): Int = when {
            p < 0.30f -> 0
            p < 0.60f -> 1
            p < 0.85f -> 2
            else -> 3
        }

        fun grainBandWithHysteresis(p: Float, currentBand: Int): Int {
            val raw = grainBand(p)
            if (raw == currentBand) return currentBand
            val margin = 0.04f
            return when (currentBand) {
                0 -> if (p >= 0.30f + margin) raw else 0
                1 -> if (p < 0.30f - margin || p >= 0.60f + margin) raw else 1
                2 -> if (p < 0.60f - margin || p >= 0.85f + margin) raw else 2
                else -> if (p < 0.85f - margin) raw else 3
            }
        }

        fun quantizeAlpha(a: Int): Int = ((a + 10) / 20 * 20).coerceIn(80, 240)

        fun quantizeAlphaWithHysteresis(rawAlpha: Int, currentAlpha: Int): Int {
            if (abs(rawAlpha - currentAlpha) < 14) return currentAlpha
            return quantizeAlpha(rawAlpha)
        }

        /** Explicit [MarkerPassState] splitter shared by world-space compilation and live screen drawing. */
        fun splitMarkerPasses(
            xs: FloatArray,
            ys: FloatArray,
            arcs: FloatArray,
            m: Int,
            w: Float,
            minTurnFloor: Float,
            minCrossFloor: Float,
            minSeg: Float,
            emitPass: (startIdx: Int, endIdx: Int) -> Unit,
        ) {
            if (m <= 1) {
                emitPass(0, 0)
                return
            }
            val minTurnArc = (w * 0.50f).coerceAtLeast(minTurnFloor)
            val minCrossArc = (w * 2.0f).coerceAtLeast(minCrossFloor)
            val crossRadSq = (w * 0.58f) * (w * 0.58f)
            var passState: MarkerPassState = MarkerPassState.AwaitingHeading(passStart = 0)

            for (i in 1 until m) {
                val dx = xs[i] - xs[i - 1]; val dy = ys[i] - ys[i - 1]
                val segLen = sqrt(dx * dx + dy * dy)
                if (segLen < minSeg) continue
                val ux = dx / segLen; val uy = dy / segLen
                when (val st = passState) {
                    is MarkerPassState.AwaitingHeading -> {
                        passState = MarkerPassState.Tracking(st.passStart, ux, uy)
                    }
                    is MarkerPassState.Tracking -> {
                        val passArc = arcs[i] - arcs[st.passStart]
                        var shouldSplit = false
                        if (passArc >= minTurnArc && (st.refDx * ux + st.refDy * uy) < -0.20f) {
                            shouldSplit = true
                        } else if (passArc >= minCrossArc && i - st.passStart >= 6) {
                            val curX = xs[i]; val curY = ys[i]; val curArc = arcs[i]
                            var checks = 0; var j = i - 4
                            while (j >= st.passStart && checks < 64) {
                                if (curArc - arcs[j] >= minCrossArc) {
                                    val ex = curX - xs[j]; val ey = curY - ys[j]
                                    if (ex * ex + ey * ey < crossRadSq) {
                                        shouldSplit = true
                                        break
                                    }
                                    checks++
                                }
                                j -= 2
                            }
                        }
                        if (shouldSplit && i - 1 > st.passStart) {
                            emitPass(st.passStart, i - 1)
                            st.passStart = i - 1
                            st.refDx = ux; st.refDy = uy
                        } else {
                            val bx = st.refDx * 0.72f + ux * 0.28f; val by = st.refDy * 0.72f + uy * 0.28f
                            val bl = sqrt(bx * bx + by * by)
                            if (bl > 1e-4f) {
                                st.refDx = bx / bl; st.refDy = by / bl
                            }
                        }
                    }
                }
            }
            val finalStart = when (val st = passState) {
                is MarkerPassState.AwaitingHeading -> st.passStart
                is MarkerPassState.Tracking -> st.passStart
            }
            emitPass(finalStart, m - 1)
        }
    }
}
