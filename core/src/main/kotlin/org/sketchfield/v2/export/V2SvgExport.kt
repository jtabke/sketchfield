package org.sketchfield.v2.export

import java.io.Writer
import java.util.Locale
import org.sketchfield.v2.canvas.PaperTone
import org.sketchfield.v2.document.FillObject
import org.sketchfield.v2.document.SceneDocument
import org.sketchfield.v2.document.StrokeObject
import org.sketchfield.v2.document.TextObject
import org.sketchfield.v2.ink.LineStyle
import org.sketchfield.v2.ink.PaletteColor
import org.sketchfield.v2.ink.ProductBrush
import org.sketchfield.v2.ink.StylusCalibration

/** Pure-Kotlin vector SVG exporter for v2 SceneDocument snapshots. */
object V2SvgExport {
    private const val MARGIN = 24.0

    fun write(snapshot: SceneDocument.Snapshot, tone: PaperTone, out: Writer) {
        val visible = snapshot.visibleObjectsInOrder()
        val bounds = snapshot.totalBounds()
        val ox = (bounds?.left ?: 0.0) - MARGIN
        val oy = (bounds?.top ?: 0.0) - MARGIN
        val w = ((bounds?.width ?: 400.0) + 2.0 * MARGIN).coerceAtLeast(16.0)
        val h = ((bounds?.height ?: 300.0) + 2.0 * MARGIN).coerceAtLeast(16.0)

        out.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        out.append("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"${f(w)}\" height=\"${f(h)}\" viewBox=\"0 0 ${f(w)} ${f(h)}\">\n")
        out.append("  <rect width=\"100%\" height=\"100%\" fill=\"${hex(tone.bgArgb)}\"/>\n")

        val byLayer = visible.groupBy { it.layerId }
        for (layer in snapshot.layers) {
            if (!layer.visible) continue
            val items = byLayer[layer.id] ?: continue
            val op = if (layer.opacity < 0.995f) " opacity=\"${f(layer.opacity.toDouble())}\"" else ""
            out.append("  <g id=\"layer-${layer.id}\" data-name=\"${esc(layer.name)}\"$op>\n")
            for (obj in items) {
                when (obj) {
                    is StrokeObject -> emitStroke(out, obj, ox, oy, tone)
                    is FillObject -> emitFill(out, obj, ox, oy, tone)
                    is TextObject -> {
                        val col = if (tone.invertBlackInk && obj.color == PaletteColor.BLACK) "#f2f2f2" else hex(obj.color.rgb)
                        out.append("    <text x=\"${f(obj.x - ox)}\" y=\"${f(obj.y - oy + obj.fontSize)}\" font-family=\"sans-serif\" font-size=\"${f(obj.fontSize.toDouble())}\" fill=\"$col\">${esc(obj.text)}</text>\n")
                    }
                    else -> Unit
                }
            }
            out.append("  </g>\n")
        }
        out.append("</svg>\n")
    }

    private fun emitFill(out: Writer, fill: FillObject, ox: Double, oy: Double, tone: PaperTone) {
        val alpha = fill.mask.decodeAlpha()
        val mw = fill.mask.width
        val mh = fill.mask.height
        val lb = fill.localBounds
        val sx = lb.width / mw
        val sy = lb.height / mh
        val bx = lb.left - ox
        val by = lb.top - oy
        val d = StringBuilder()
        for (ry in 0 until mh) {
            val rowOff = ry * mw
            var rx = 0
            while (rx < mw) {
                if ((alpha[rowOff + rx].toInt() and 0xFF) < 128) {
                    rx++
                    continue
                }
                val start = rx
                while (rx < mw && (alpha[rowOff + rx].toInt() and 0xFF) >= 128) rx++
                val px = bx + start * sx
                val py = by + ry * sy
                val pw = (rx - start) * sx
                d.append("M${f(px)},${f(py)}h${f(pw)}v${f(sy)}h${f(-pw)}Z")
            }
        }
        if (d.isEmpty()) return
        val col = if (tone.invertBlackInk && fill.color == PaletteColor.BLACK) "#f2f2f2" else hex(fill.color.rgb)
        val rot = if (kotlin.math.abs(fill.angleRad) > 1e-4) {
            val deg = Math.toDegrees(fill.angleRad)
            val cx = bx + lb.width * 0.5
            val cy = by + lb.height * 0.5
            " transform=\"rotate(${f(deg)} ${f(cx)} ${f(cy)})\""
        } else ""
        out.append("    <path d=\"$d\" fill=\"$col\"$rot/>\n")
    }

    private fun emitStroke(out: Writer, s: StrokeObject, ox: Double, oy: Double, tone: PaperTone) {
        val pts = s.samples
        if (pts.size == 0) return
        val col = if (tone.invertBlackInk && s.color == PaletteColor.BLACK) "#f2f2f2" else hex(s.color.rgb)
        val opAttr = when {
            s.brush == ProductBrush.MARKER && s.color == PaletteColor.WHITE -> " opacity=\"${f(StylusCalibration.WHITE_MARKER_ALPHA / 255.0)}\""
            s.brush == ProductBrush.MARKER -> " opacity=\"${f(StylusCalibration.MARKER_ALPHA / 255.0)}\" style=\"mix-blend-mode:multiply\""
            s.brush == ProductBrush.PENCIL -> " opacity=\"0.82\""
            else -> ""
        }
        val avgP = (0 until pts.size).sumOf { pts.pressure(it).toDouble() } / pts.size
        val avgT = (0 until pts.size).sumOf { pts.tiltRad(it).toDouble() } / pts.size
        val sw = s.brush.widthAt(avgP.toFloat(), s.widthScale, avgT.toFloat()).toDouble()
        if (pts.size == 1) {
            out.append("    <circle cx=\"${f(pts.x(0) - ox)}\" cy=\"${f(pts.y(0) - oy)}\" r=\"${f(sw * 0.5)}\" fill=\"$col\"$opAttr/>\n")
            return
        }
        val d = StringBuilder("M${f(pts.x(0) - ox)},${f(pts.y(0) - oy)}")
        for (i in 1 until pts.size) {
            d.append(" L${f(pts.x(i) - ox)},${f(pts.y(i) - oy)}")
        }
        val dashAttr = when (s.lineStyle) {
            LineStyle.SOLID -> ""
            LineStyle.DASHED -> " stroke-dasharray=\"${f(sw * 3.5)} ${f(sw * 2.5)}\""
            LineStyle.DOTTED -> " stroke-dasharray=\"0.1 ${f(sw * 2.4)}\""
        }
        out.append("    <path d=\"$d\" fill=\"none\" stroke=\"$col\" stroke-width=\"${f(sw)}\" stroke-linecap=\"round\" stroke-linejoin=\"round\"$dashAttr$opAttr/>\n")
    }

    private fun hex(rgb: Int): String = String.format(Locale.US, "#%06x", rgb and 0xFFFFFF)
    private fun f(v: Double): String = String.format(Locale.US, "%.2f", v).trimEnd('0').trimEnd('.')
    private fun esc(s: String): String = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}
