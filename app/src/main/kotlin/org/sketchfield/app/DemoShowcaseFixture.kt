package org.sketchfield.app

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.sketchfield.v2.document.SceneDocument
import org.sketchfield.v2.ink.InputPoint
import org.sketchfield.v2.ink.PackedSamples
import org.sketchfield.v2.ink.PaletteColor
import org.sketchfield.v2.ink.ProductBrush

/**
 * Deterministic in-memory product-sketch showcase for `scripts/capture-screenshots`.
 * Never persisted to SQLite; only activated in debuggable builds via `sketchfield.demo_showcase`.
 *
 * Keeps user notebooks completely untouched while producing crisp, reproducible documentation
 * screenshots (industrial-design rangefinder camera study with graphite construction lines,
 * Copic Marker shading accents, Fineliner/Contour ink, and dimension callouts).
 */
internal object DemoShowcaseFixture {

    fun buildDocument(): SceneDocument {
        val doc = SceneDocument()
        val constructionLayer = doc.activeLayerId
        val inkLayer = doc.addLayer("Ink")?.id ?: constructionLayer

        fun line(
            x0: Double, y0: Double, x1: Double, y1: Double,
            brush: ProductBrush, color: PaletteColor, width: Float, layerId: Long,
            steps: Int = 18, pressure: Float = 0.65f,
        ) {
            val pts = ArrayList<InputPoint>(steps + 1)
            for (i in 0..steps) {
                val t = i.toDouble() / steps
                // Subtle natural pressure taper at ends
                val p = pressure * (0.85f + 0.15f * sin(t * PI).toFloat())
                pts.add(InputPoint(x0 + (x1 - x0) * t, y0 + (y1 - y0) * t, i * 8L, p, 0.15f))
            }
            doc.addStroke(brush, color, width, PackedSamples.from(pts), layerId = layerId)
        }

        fun roundedRect(
            l: Double, t: Double, r: Double, b: Double, rad: Double,
            brush: ProductBrush, color: PaletteColor, width: Float, layerId: Long,
            pressure: Float = 0.68f,
        ) {
            val pts = ArrayList<InputPoint>()
            var ts = 0L
            fun arc(cx: Double, cy: Double, a0: Double, a1: Double, segs: Int = 8) {
                for (i in 0..segs) {
                    val a = a0 + (a1 - a0) * (i.toDouble() / segs)
                    pts.add(InputPoint(cx + cos(a) * rad, cy + sin(a) * rad, ts, pressure, 0.1f))
                    ts += 8L
                }
            }
            arc(r - rad, t + rad, -PI / 2, 0.0)
            arc(r - rad, b - rad, 0.0, PI / 2)
            arc(l + rad, b - rad, PI / 2, PI)
            arc(l + rad, t + rad, PI, 3 * PI / 2)
            pts.add(pts.first().copy(timeMs = ts))
            doc.addStroke(brush, color, width, PackedSamples.from(pts), layerId = layerId)
        }

        fun circle(
            cx: Double, cy: Double, rad: Double,
            brush: ProductBrush, color: PaletteColor, width: Float, layerId: Long,
            segs: Int = 56, pressure: Float = 0.68f,
            startAngle: Double = 0.0, sweep: Double = 2 * PI,
        ) {
            val pts = ArrayList<InputPoint>(segs + 1)
            for (i in 0..segs) {
                val a = startAngle + sweep * (i.toDouble() / segs)
                pts.add(InputPoint(cx + cos(a) * rad, cy + sin(a) * rad, i * 6L, pressure, 0.1f))
            }
            doc.addStroke(brush, color, width, PackedSamples.from(pts), layerId = layerId)
        }

        // ── Layer 1: Graphite construction guides & Copic Marker shading ────────────────
        doc.selectLayer(constructionLayer)

        // Subtle Copic Marker backdrop accents cleanly inside the camera body
        for (i in 0..4) {
            val y = -95.0 + i * 34.0
            line(-315.0, y, 315.0, y, ProductBrush.MARKER, PaletteColor.TEAL, 2.4f, constructionLayer, steps = 14, pressure = 0.45f)
        }
        // Subtle marker accent behind top plate
        line(-320.0, -180.0, 320.0, -180.0, ProductBrush.MARKER, PaletteColor.YELLOW, 2.0f, constructionLayer, steps = 12, pressure = 0.4f)

        // Horizontal & vertical drafting centerlines (Pencil, Light Gray)
        line(-500.0, 30.0, 500.0, 30.0, ProductBrush.PENCIL, PaletteColor.GRAY_LIGHT, 1.3f, constructionLayer, pressure = 0.45f)
        line(40.0, -370.0, 40.0, 340.0, ProductBrush.PENCIL, PaletteColor.GRAY_LIGHT, 1.3f, constructionLayer, pressure = 0.45f)
        // Diagonal construction lines through lens center
        line(-240.0, -250.0, 320.0, 310.0, ProductBrush.PENCIL, PaletteColor.GRAY_LIGHT, 1.1f, constructionLayer, pressure = 0.35f)
        line(-240.0, 310.0, 320.0, -250.0, ProductBrush.PENCIL, PaletteColor.GRAY_LIGHT, 1.1f, constructionLayer, pressure = 0.35f)

        // Dimension extension lines
        line(-360.0, 260.0, -360.0, 340.0, ProductBrush.PENCIL, PaletteColor.GRAY_DARK, 1.2f, constructionLayer, pressure = 0.5f)
        line(360.0, 260.0, 360.0, 340.0, ProductBrush.PENCIL, PaletteColor.GRAY_DARK, 1.2f, constructionLayer, pressure = 0.5f)
        line(-360.0, 320.0, 360.0, 320.0, ProductBrush.PENCIL, PaletteColor.GRAY_DARK, 1.3f, constructionLayer, pressure = 0.55f)
        // Dimension end ticks
        line(-370.0, 330.0, -350.0, 310.0, ProductBrush.FINELINER, PaletteColor.GRAY_DARK, 1.5f, constructionLayer)
        line(350.0, 330.0, 370.0, 310.0, ProductBrush.FINELINER, PaletteColor.GRAY_DARK, 1.5f, constructionLayer)

        // ── Layer 2: Crisp Ink linework (Rangefinder Camera Front Elevation) ────────────
        doc.selectLayer(inkLayer)

        // Main camera body silhouette
        roundedRect(-360.0, -220.0, 360.0, 240.0, 34.0, ProductBrush.CONTOUR, PaletteColor.BLACK, 2.2f, inkLayer, pressure = 0.78f)
        // Top plate seam line
        line(-360.0, -142.0, 360.0, -142.0, ProductBrush.FINELINER, PaletteColor.BLACK, 1.6f, inkLayer)
        // Leatherette grip band (subtle inner framing)
        roundedRect(-342.0, -124.0, -170.0, 218.0, 18.0, ProductBrush.FINELINER, PaletteColor.GRAY_DARK, 1.3f, inkLayer)
        // Vertical grip hatching
        for (i in 0..7) {
            val gx = -326.0 + i * 20.0
            line(gx, -108.0, gx, 202.0, ProductBrush.PENCIL, PaletteColor.GRAY_DARK, 1.1f, inkLayer, steps = 10, pressure = 0.45f)
        }

        // Top shutter dial + hot shoe + rewind knob
        roundedRect(-295.0, -256.0, -195.0, -220.0, 8.0, ProductBrush.CONTOUR, PaletteColor.BLACK, 1.8f, inkLayer)
        for (i in 0..4) {
            val kx = -280.0 + i * 17.5
            line(kx, -254.0, kx, -222.0, ProductBrush.FINELINER, PaletteColor.GRAY_DARK, 1.1f, inkLayer, steps = 4)
        }
        // Signature vermilion red shutter release button
        roundedRect(-262.0, -274.0, -228.0, -256.0, 5.0, ProductBrush.CONTOUR, PaletteColor.RED, 2.0f, inkLayer, pressure = 0.78f)
        line(-254.0, -265.0, -236.0, -265.0, ProductBrush.BRUSH, PaletteColor.RED, 1.3f, inkLayer, steps = 4, pressure = 0.75f)
        // Hot shoe bracket centered above lens
        roundedRect(-35.0, -244.0, 115.0, -220.0, 5.0, ProductBrush.CONTOUR, PaletteColor.BLACK, 1.7f, inkLayer)
        // Rewind crank on right top
        roundedRect(215.0, -252.0, 305.0, -220.0, 8.0, ProductBrush.CONTOUR, PaletteColor.BLACK, 1.8f, inkLayer)

        // Rangefinder optical windows (top right)
        roundedRect(145.0, -200.0, 235.0, -156.0, 8.0, ProductBrush.CONTOUR, PaletteColor.BLACK, 1.8f, inkLayer)
        roundedRect(255.0, -194.0, 295.0, -162.0, 6.0, ProductBrush.FINELINER, PaletteColor.BLACK, 1.5f, inkLayer)
        // Subtle blue glass reflection diagonal in viewfinder
        line(160.0, -166.0, 185.0, -190.0, ProductBrush.FINELINER, PaletteColor.BLUE, 1.8f, inkLayer, steps = 6)
        line(174.0, -164.0, 200.0, -189.0, ProductBrush.FINELINER, PaletteColor.BLUE, 1.2f, inkLayer, steps = 6)

        // Red Leica-style brand dot accent (cleanly centered inside top plate)
        circle(-115.0, -182.0, 11.0, ProductBrush.CONTOUR, PaletteColor.RED, 2.2f, inkLayer, segs = 24, pressure = 0.85f)
        circle(-115.0, -182.0, 5.0, ProductBrush.CONTOUR, PaletteColor.RED, 2.2f, inkLayer, segs = 16, pressure = 0.85f)

        // Concentric 50mm f/1.4 Lens Assembly centered at (40, 30)
        val lx = 40.0
        val ly = 30.0
        circle(lx, ly, 168.0, ProductBrush.CONTOUR, PaletteColor.BLACK, 2.3f, inkLayer, pressure = 0.8f)
        circle(lx, ly, 148.0, ProductBrush.FINELINER, PaletteColor.GRAY_DARK, 1.4f, inkLayer)
        circle(lx, ly, 118.0, ProductBrush.CONTOUR, PaletteColor.BLACK, 1.9f, inkLayer)
        circle(lx, ly, 86.0, ProductBrush.FINELINER, PaletteColor.BLACK, 1.5f, inkLayer)
        circle(lx, ly, 56.0, ProductBrush.FINELINER, PaletteColor.BLUE, 1.6f, inkLayer)

        // Lens glass specular reflection arcs
        circle(lx, ly, 72.0, ProductBrush.BRUSH, PaletteColor.TEAL, 2.0f, inkLayer, segs = 18, startAngle = -2.45, sweep = 0.85)
        circle(lx, ly, 42.0, ProductBrush.FINELINER, PaletteColor.BLUE, 1.5f, inkLayer, segs = 14, startAngle = 0.55, sweep = 0.75)

        // Aperture ring knurl ticks around outer barrel
        for (i in 0 until 24) {
            val a = i * (2 * PI / 24)
            line(
                lx + cos(a) * 150.0, ly + sin(a) * 150.0,
                lx + cos(a) * 165.0, ly + sin(a) * 165.0,
                ProductBrush.FINELINER, PaletteColor.GRAY_DARK, 1.1f, inkLayer, steps = 3,
            )
        }

        // Clean technical callout leader & annotations in open whitespace
        line(180.0, -90.0, 315.0, -295.0, ProductBrush.FINELINER, PaletteColor.GRAY_DARK, 1.3f, inkLayer, steps = 10)
        line(315.0, -295.0, 445.0, -295.0, ProductBrush.FINELINER, PaletteColor.GRAY_DARK, 1.3f, inkLayer, steps = 8)

        doc.addText(-356.0, -345.0, "RANGEFINDER STUDY · REV 02", 26f, PaletteColor.BLACK, inkLayer)
        doc.addText(320.0, -308.0, "50mm f/1.4", 22f, PaletteColor.GRAY_DARK, inkLayer)
        doc.addText(-46.0, 356.0, "138 mm", 22f, PaletteColor.GRAY_DARK, inkLayer)

        return doc
    }
}
