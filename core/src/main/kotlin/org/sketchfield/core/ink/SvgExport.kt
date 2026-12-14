package org.sketchfield.core.ink

import java.io.Writer
import java.util.Base64
import java.util.Locale
import kotlin.math.pow
import kotlin.math.roundToInt
import org.sketchfield.core.document.DocumentImage
import org.sketchfield.core.document.DocumentText
import org.sketchfield.core.document.Stroke
import org.sketchfield.core.document.StrokeDocument

/**
 * Pure-Kotlin vector SVG exporter. Subtracts the export origin in double precision before emitting
 * SVG coordinates so sketches at ±10^9 world units produce clean, compact vector files.
 */
object SvgExport {
    const val MIME = "image/svg+xml"
    private const val MARGIN = 16.0
    private const val HIGHLIGHTER_OPACITY = 100.0 / 255.0

    fun write(snapshot: StrokeDocument.Snapshot, out: Writer, customBounds: InkBounds? = null) {
        val visibleLayers = snapshot.layers.filter { it.visible }
        val visibleStrokes = snapshot.visibleStrokes()
        val visibleImages = snapshot.images.filter { img -> visibleLayers.any { it.id == img.layerId } }
        val visibleTexts = snapshot.texts.filter { txt -> visibleLayers.any { it.id == txt.layerId } }

        val contentBounds = customBounds ?: computeBounds(visibleStrokes, visibleImages, visibleTexts)
        val originX = if (contentBounds != null) contentBounds.left - MARGIN else 0.0
        val originY = if (contentBounds != null) contentBounds.top - MARGIN else 0.0
        val width = if (contentBounds != null) (contentBounds.right - contentBounds.left + 2 * MARGIN).coerceAtLeast(1.0) else 400.0
        val height = if (contentBounds != null) (contentBounds.bottom - contentBounds.top + 2 * MARGIN).coerceAtLeast(1.0) else 300.0

        out.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        out.append("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"${fmt(width)}\" height=\"${fmt(height)}\" viewBox=\"0 0 ${fmt(width)} ${fmt(height)}\">\n")
        out.append("  <rect width=\"100%\" height=\"100%\" fill=\"#ffffff\"/>\n")

        var strokeIdx = 0
        for (layer in visibleLayers) {
            val opacityAttr = if (layer.opacity < 1f) " opacity=\"${fmt(layer.opacity.toDouble())}\"" else ""
            out.append("  <g id=\"layer-${layer.id}\" data-name=\"${escapeXml(layer.name)}\"$opacityAttr>\n")
            for (img in visibleImages) {
                if (img.layerId == layer.id) writeImage(out, img, originX, originY)
            }
            while (strokeIdx < visibleStrokes.size && visibleStrokes[strokeIdx].layerId == layer.id) {
                writeStroke(out, visibleStrokes[strokeIdx++], originX, originY)
            }
            for (txt in visibleTexts) {
                if (txt.layerId == layer.id) writeText(out, txt, originX, originY)
            }
            out.append("  </g>\n")
        }
        out.append("</svg>\n")
    }

    private fun computeBounds(
        strokes: List<Stroke>,
        images: List<DocumentImage>,
        texts: List<DocumentText>,
    ): InkBounds? {
        var acc: InkBounds? = null
        for (s in strokes) acc = acc?.union(s.inkBounds) ?: s.inkBounds
        for (img in images) acc = acc?.union(img.bounds.extent()) ?: img.bounds.extent()
        for (txt in texts) acc = acc?.union(txt.inkBounds) ?: txt.inkBounds
        return acc
    }

    private fun writeText(out: Writer, item: DocumentText, ox: Double, oy: Double) {
        val color = String.format(Locale.ROOT, "#%06x", item.color.rgb)
        val x = fmt(item.x - ox)
        val firstBaselineY = fmt(item.y - oy + item.fontSize.toDouble())
        val fontSize = fmt(item.fontSize.toDouble())
        val lines = item.text.lines()
        if (lines.size == 1) {
            out.append("    <text x=\"$x\" y=\"$firstBaselineY\" font-family=\"sans-serif\" font-size=\"$fontSize\" fill=\"$color\">${escapeXml(lines[0])}</text>\n")
        } else {
            val lineHeight = fmt(item.fontSize.toDouble() * DocumentText.LINE_HEIGHT_FACTOR)
            out.append("    <text x=\"$x\" y=\"$firstBaselineY\" font-family=\"sans-serif\" font-size=\"$fontSize\" fill=\"$color\">\n")
            for (i in lines.indices) {
                val dy = if (i == 0) "0" else lineHeight
                out.append("      <tspan x=\"$x\" dy=\"$dy\">${escapeXml(lines[i])}</tspan>\n")
            }
            out.append("    </text>\n")
        }
    }

    private fun writeImage(out: Writer, image: DocumentImage, ox: Double, oy: Double) {
        val x = image.bounds.left - ox
        val y = image.bounds.top - oy
        val w = image.bounds.right - image.bounds.left
        val h = image.bounds.bottom - image.bounds.top
        val b64 = Base64.getEncoder().encodeToString(image.asset.copyBytes())
        out.append("    <image x=\"${fmt(x)}\" y=\"${fmt(y)}\" width=\"${fmt(w)}\" height=\"${fmt(h)}\" preserveAspectRatio=\"none\" href=\"data:image/png;base64,$b64\"/>\n")
    }

    private fun writeStroke(out: Writer, stroke: Stroke, ox: Double, oy: Double) {
        val color = String.format(Locale.ROOT, "#%06x", stroke.color.rgb)
        when (stroke.style) {
            InkStyle.FINELINER, InkStyle.HIGHLIGHTER -> writeConstantWidth(out, stroke, ox, oy, color)
            InkStyle.PEN, InkStyle.BRUSH -> writePressurePen(out, stroke, ox, oy, color)
            InkStyle.PENCIL -> writePencil(out, stroke, ox, oy, color)
        }
    }

    private fun writeConstantWidth(out: Writer, stroke: Stroke, ox: Double, oy: Double, color: String) {
        val width = BasicPen.width(0.5f, stroke.size, stroke.style, stroke.widthScale).toDouble()
        val radius = width * 0.5
        val opacityAttr = if (stroke.style == InkStyle.HIGHLIGHTER) " opacity=\"${fmt(HIGHLIGHTER_OPACITY)}\"" else ""
        val path = StringBuilder()
        val dots = ArrayList<StrokeSample>()
        var contourStart: StrokeSample? = stroke.samples.first()
        var contourMoved = false

        fun flushContour() {
            val start = contourStart
            if (start != null && !contourMoved) dots.add(start)
        }

        val samples = stroke.samples
        for (i in 1 until samples.size) {
            val p = samples[i]
            if (i in stroke.breaks) {
                flushContour()
                contourStart = p
                contourMoved = false
            } else {
                val prev = samples[i - 1]
                if (p.x != prev.x || p.y != prev.y) {
                    if (!contourMoved) {
                        val s = contourStart!!
                        path.append("M").append(fmt(s.x - ox)).append(' ').append(fmt(s.y - oy))
                        contourMoved = true
                    }
                    path.append(" L").append(fmt(p.x - ox)).append(' ').append(fmt(p.y - oy))
                }
            }
        }
        flushContour()

        val needsGroup = opacityAttr.isNotEmpty() && (dots.size + (if (path.isNotEmpty()) 1 else 0) > 1)
        if (needsGroup) out.append("    <g$opacityAttr>\n")
        val itemOpacity = if (needsGroup) "" else opacityAttr
        val indent = if (needsGroup) "      " else "    "
        if (path.isNotEmpty()) {
            out.append("$indent<path d=\"$path\" fill=\"none\" stroke=\"$color\" stroke-width=\"${fmt(width)}\" stroke-linecap=\"round\" stroke-linejoin=\"round\"$itemOpacity/>\n")
        }
        for (dot in dots) {
            out.append("$indent<circle cx=\"${fmt(dot.x - ox)}\" cy=\"${fmt(dot.y - oy)}\" r=\"${fmt(radius)}\" fill=\"$color\"$itemOpacity/>\n")
        }
        if (needsGroup) out.append("    </g>\n")
    }

    private fun writePressurePen(out: Writer, stroke: Stroke, ox: Double, oy: Double, color: String) {
        out.append("    <g stroke=\"$color\" stroke-linecap=\"round\" fill=\"$color\">\n")
        BasicPen.replay(stroke.samples, stroke.size, stroke.breaks, stroke.style, widthScale = stroke.widthScale,
            dot = { p, w ->
                out.append("      <circle cx=\"${fmt(p.x - ox)}\" cy=\"${fmt(p.y - oy)}\" r=\"${fmt(w * 0.5)}\" stroke=\"none\"/>\n")
            },
            segment = { a, b, w ->
                out.append("      <line x1=\"${fmt(a.x - ox)}\" y1=\"${fmt(a.y - oy)}\" x2=\"${fmt(b.x - ox)}\" y2=\"${fmt(b.y - oy)}\" stroke-width=\"${fmt(w.toDouble())}\"/>\n")
            })
        out.append("    </g>\n")
    }

    private fun writePencil(out: Writer, stroke: Stroke, ox: Double, oy: Double, color: String) {
        out.append("    <g stroke=\"$color\" stroke-linecap=\"round\" fill=\"$color\">\n")
        BasicPen.replay(stroke.samples, stroke.size, stroke.breaks, stroke.style, widthScale = stroke.widthScale,
            dot = { p, w ->
                val op = pencilOpacity(p.pressure)
                out.append("      <circle cx=\"${fmt(p.x - ox)}\" cy=\"${fmt(p.y - oy)}\" r=\"${fmt(w * 0.5)}\" stroke=\"none\" fill-opacity=\"${fmt(op)}\"/>\n")
            },
            segment = { a, b, w ->
                val op = pencilOpacity(b.pressure)
                out.append("      <line x1=\"${fmt(a.x - ox)}\" y1=\"${fmt(a.y - oy)}\" x2=\"${fmt(b.x - ox)}\" y2=\"${fmt(b.y - oy)}\" stroke-width=\"${fmt(w.toDouble())}\" stroke-opacity=\"${fmt(op)}\"/>\n")
            })
        out.append("    </g>\n")
    }

    private fun pencilOpacity(pressure: Float): Double =
        (36.0 + 219.0 * pressure.coerceIn(0f, 1f).toDouble().pow(0.75)).roundToInt().coerceIn(36, 255) / 255.0

    private fun fmt(value: Double): String {
        val rounded = (value * 100.0).roundToInt() / 100.0
        val clean = if (rounded == -0.0) 0.0 else rounded
        val s = String.format(Locale.ROOT, "%.2f", clean)
        return when {
            s.endsWith(".00") -> s.substring(0, s.length - 3)
            s.endsWith("0") -> s.substring(0, s.length - 1)
            else -> s
        }
    }

    private fun escapeXml(text: String): String = buildString(text.length) {
        for (c in text) when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&apos;")
            else -> append(c)
        }
    }
}
