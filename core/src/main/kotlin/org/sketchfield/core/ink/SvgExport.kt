package org.sketchfield.core.ink

import java.io.Writer
import java.util.Base64
import java.util.Locale
import kotlin.math.pow
import kotlin.math.roundToInt
import org.sketchfield.core.canvas.PaperGrid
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

    data class Options(
        val transparentBackground: Boolean = false,
        val paperGrid: PaperGrid = PaperGrid.NONE,
        val customBounds: InkBounds? = null,
    )

    fun write(snapshot: StrokeDocument.Snapshot, out: Writer, customBounds: InkBounds? = null) =
        write(snapshot, out, Options(customBounds = customBounds))

    fun write(snapshot: StrokeDocument.Snapshot, out: Writer, options: Options) {
        val visibleLayers = snapshot.layers.filter { it.visible }
        val visibleStrokes = snapshot.visibleStrokes()
        val visibleImages = snapshot.images.filter { img -> visibleLayers.any { it.id == img.layerId } }
        val visibleTexts = snapshot.texts.filter { txt -> visibleLayers.any { it.id == txt.layerId } }

        val contentBounds = options.customBounds ?: computeBounds(visibleStrokes, visibleImages, visibleTexts)
        val originX = if (contentBounds != null) contentBounds.left - MARGIN else 0.0
        val originY = if (contentBounds != null) contentBounds.top - MARGIN else 0.0
        val width = if (contentBounds != null) (contentBounds.right - contentBounds.left + 2 * MARGIN).coerceAtLeast(1.0) else 400.0
        val height = if (contentBounds != null) (contentBounds.bottom - contentBounds.top + 2 * MARGIN).coerceAtLeast(1.0) else 300.0

        out.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        out.append("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"${fmt(width)}\" height=\"${fmt(height)}\" viewBox=\"0 0 ${fmt(width)} ${fmt(height)}\">\n")
        if (!options.transparentBackground) {
            out.append("  <rect width=\"100%\" height=\"100%\" fill=\"#ffffff\"/>\n")
        }
        if (options.paperGrid != PaperGrid.NONE) {
            writePaperGrid(out, options.paperGrid, originX, originY, width, height)
        }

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

    private fun writePaperGrid(out: Writer, grid: PaperGrid, ox: Double, oy: Double, width: Double, height: Double) {
        val l = ox
        val t = oy
        val r = ox + width
        val b = oy + height
        val step = PaperGrid.BASE_SPACING
        out.append("  <g id=\"paper-grid\" stroke=\"#b8b8b8\" stroke-width=\"1\" fill=\"none\">\n")
        when (grid) {
            PaperGrid.NONE -> Unit
            PaperGrid.LINED -> emitHorizontalGrid(out, t, b, width, oy, step)
            PaperGrid.SQUARE -> {
                emitHorizontalGrid(out, t, b, width, oy, step)
                emitVerticalGrid(out, l, r, height, ox, step)
            }
            PaperGrid.DOTS -> {
                val cols = PaperGrid.indexRange(l, r, step)
                val rows = PaperGrid.indexRange(t, b, step)
                if (cols != null && rows != null) {
                    val total = (cols.last - cols.first + 1) * (rows.last - rows.first + 1)
                    if (total in 1L..8192L) {
                        for (row in rows) {
                            val cy = fmt(row * step - oy)
                            for (col in cols) {
                                val cx = fmt(col * step - ox)
                                out.append("    <circle cx=\"$cx\" cy=\"$cy\" r=\"1.1\" fill=\"#8c8c8c\" stroke=\"none\"/>\n")
                            }
                        }
                    }
                }
            }
            PaperGrid.ISOMETRIC -> {
                val h = step * PaperGrid.SQRT3 * 0.5
                emitHorizontalGrid(out, t, b, width, oy, h)
                val diagStep = 2.0 * h
                emitDiagonalGrid(out, l, t, r, b, ox, oy, diagStep, +PaperGrid.SQRT3)
                emitDiagonalGrid(out, l, t, r, b, ox, oy, diagStep, -PaperGrid.SQRT3)
            }
        }
        out.append("  </g>\n")
    }

    private fun emitHorizontalGrid(out: Writer, t: Double, b: Double, width: Double, oy: Double, step: Double) {
        val rows = PaperGrid.indexRange(t, b, step) ?: return
        val wStr = fmt(width)
        for (row in rows) {
            val y = fmt(row * step - oy)
            out.append("    <line x1=\"0\" y1=\"$y\" x2=\"$wStr\" y2=\"$y\"/>\n")
        }
    }

    private fun emitVerticalGrid(out: Writer, l: Double, r: Double, height: Double, ox: Double, step: Double) {
        val cols = PaperGrid.indexRange(l, r, step) ?: return
        val hStr = fmt(height)
        for (col in cols) {
            val x = fmt(col * step - ox)
            out.append("    <line x1=\"$x\" y1=\"0\" x2=\"$x\" y2=\"$hStr\"/>\n")
        }
    }

    private fun emitDiagonalGrid(
        out: Writer, l: Double, t: Double, r: Double, b: Double,
        ox: Double, oy: Double, step: Double, slope: Double,
    ) {
        val c0 = t - slope * l; val c1 = t - slope * r
        val c2 = b - slope * l; val c3 = b - slope * r
        val cMin = minOf(minOf(c0, c1), minOf(c2, c3))
        val cMax = maxOf(maxOf(c0, c1), maxOf(c2, c3))
        val range = PaperGrid.indexRange(cMin, cMax, step) ?: return
        for (k in range) {
            val c = k * step
            val xAtT = (t - c) / slope
            val xAtB = (b - c) / slope
            val x0 = maxOf(l, minOf(xAtT, xAtB))
            val x1 = minOf(r, maxOf(xAtT, xAtB))
            if (x1 <= x0) continue
            val y0 = slope * x0 + c
            val y1 = slope * x1 + c
            out.append("    <line x1=\"${fmt(x0 - ox)}\" y1=\"${fmt(y0 - oy)}\" x2=\"${fmt(x1 - ox)}\" y2=\"${fmt(y1 - oy)}\"/>\n")
        }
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
