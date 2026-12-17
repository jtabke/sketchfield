package org.sketchfield.core.ink

import java.io.StringWriter
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.sketchfield.core.document.StrokeDocument

class SvgExportTest {
    private fun p(x: Double, y: Double, pressure: Float = 0.5f) = StrokeSample(x, y, 0, pressure)

    @Test fun exportsPressureHighlighterBreaksLayersAndFarOrigins() {
        val doc = StrokeDocument()
        doc.renameLayer(doc.activeLayerId, "Ink & <Notes>")
        val origin = 1e9
        doc.addStroke(listOf(p(origin, origin, 0f), p(origin + 50, origin + 20, 1f)), PenSize.MEDIUM, InkStyle.PEN, InkColor.BLUE)
        doc.addStroke(listOf(p(origin + 10, origin + 40), p(origin + 60, origin + 40)), PenSize.MEDIUM, InkStyle.HIGHLIGHTER, InkColor.YELLOW)
        doc.addLayer("Hidden")
        doc.addStroke(listOf(p(origin + 5, origin + 5)), PenSize.THIN, InkStyle.FINELINER, InkColor.RED)
        doc.setLayerVisible(doc.activeLayerId, false)

        val out = StringWriter()
        SvgExport.write(doc.snapshot(), out)
        val svg = out.toString()
        assertTrue(svg.startsWith("<?xml version=\"1.0\""))
        assertTrue("Expected escaped layer name", svg.contains("data-name=\"Ink &amp; &lt;Notes&gt;\""))
        assertFalse("Hidden layer must not be exported", svg.contains("data-name=\"Hidden\""))
        assertFalse("Hidden stroke color must not be exported", svg.contains("#be2431"))
        assertTrue("Expected pressure blue stroke", svg.contains("stroke=\"#1757af\""))
        assertTrue("Expected highlighter path with opacity", svg.contains("stroke=\"#e4ae00\"") && svg.contains("opacity=\"0.39\""))
        assertFalse("Far origin should be shifted to local coordinates", svg.contains("1000000"))
    }

    @Test fun emptyDocumentProducesValidSvg() {
        val out = StringWriter()
        SvgExport.write(StrokeDocument().snapshot(), out)
        val svg = out.toString()
        assertTrue(svg.contains("viewBox=\"0 0 400 300\""))
        assertTrue(svg.trim().endsWith("</svg>"))
    }

    @Test fun exportsZoomScaledStrokeWidth() {
        val doc = StrokeDocument()
        doc.addStroke(listOf(p(0.0, 0.0), p(10.0, 0.0)), PenSize.MEDIUM, InkStyle.FINELINER, InkColor.BLACK, widthScale = 0.25f)
        val out = StringWriter()
        SvgExport.write(doc.snapshot(), out)
        val svg = out.toString()
        // 2.6 * 0.25 = 0.65
        assertTrue("Expected scaled stroke-width=\"0.65\" in $svg", svg.contains("stroke-width=\"0.65\""))
    }

    @Test fun exportsLayerOpacityOnlyWhenBelowOne() {
        val doc = StrokeDocument()
        val baseId = doc.activeLayerId
        doc.addStroke(listOf(p(0.0, 0.0), p(20.0, 0.0)))
        doc.addLayer("Faded")
        val fadedId = doc.activeLayerId
        doc.setLayerOpacity(fadedId, 0.45f)
        doc.addStroke(listOf(p(0.0, 10.0), p(20.0, 10.0)))

        val out = StringWriter()
        SvgExport.write(doc.snapshot(), out)
        val svg = out.toString()
        assertTrue("Expected opaque layer without opacity attr in $svg",
            svg.contains("<g id=\"layer-$baseId\" data-name=\"Layer 1\">"))
        assertTrue("Expected translucent layer with opacity=\"0.45\" in $svg",
            svg.contains("<g id=\"layer-$fadedId\" data-name=\"Faded\" opacity=\"0.45\">"))
    }

    @Test fun exportsBrushAndPressureWidthPencil() {
        val doc = StrokeDocument()
        doc.addStroke(listOf(p(0.0, 0.0, 0f), p(20.0, 0.0, 1f)), PenSize.MEDIUM, InkStyle.BRUSH, InkColor.BLACK)
        doc.addStroke(listOf(p(0.0, 10.0, 0f), p(20.0, 10.0, 1f)), PenSize.MEDIUM, InkStyle.PENCIL, InkColor.GRAY)

        val out = StringWriter()
        SvgExport.write(doc.snapshot(), out)
        val svg = out.toString()
        // Brush at p=1 is 13.0; Pencil at p=1 is 4.4.
        assertTrue("Expected bold Brush stroke-width=\"13\" in $svg", svg.contains("stroke-width=\"13\""))
        assertTrue("Expected pressure Pencil stroke-width=\"4.4\" in $svg", svg.contains("stroke-width=\"4.4\""))
    }

    @Test fun exportsSingleAndMultilineTextsWithEscapingFarOriginsAndVisibility() {
        val doc = StrokeDocument()
        val origin = 1e9
        doc.addText(origin, origin, "A & <B> \"quoted\"", fontSize = 20f, color = InkColor.RED)
        doc.addText(origin + 10.0, origin + 60.0, "Line 1\nLine 2 & more", fontSize = 24f, color = InkColor.BLUE)
        doc.addLayer("Hidden Text")
        doc.addText(origin + 5.0, origin + 5.0, "Secret", fontSize = 18f, color = InkColor.GREEN)
        doc.setLayerVisible(doc.activeLayerId, false)

        val out = StringWriter()
        SvgExport.write(doc.snapshot(), out)
        val svg = out.toString()
        assertTrue("Expected escaped single-line <text> in $svg",
            svg.contains("font-family=\"sans-serif\" font-size=\"20\" fill=\"#be2431\">A &amp; &lt;B&gt; &quot;quoted&quot;</text>"))
        assertTrue("Expected multiline <tspan> elements in $svg",
            svg.contains("font-family=\"sans-serif\" font-size=\"24\" fill=\"#1757af\">") &&
                svg.contains("<tspan ") &&
                svg.contains("dy=\"0\">Line 1</tspan>") &&
                svg.contains("dy=\"31.2\">Line 2 &amp; more</tspan>"))
        assertFalse("Hidden layer text must not be exported", svg.contains("Secret"))
        assertFalse("Far origin should be shifted to local coordinates", svg.contains("1000000"))
        assertFalse("Text-only document should compute bounds instead of empty 400x300 fallback",
            svg.contains("viewBox=\"0 0 400 300\""))
    }

    @Test fun exportsTransparentBackgroundAndOptionalPaperGrid() {
        val doc = StrokeDocument()
        doc.addStroke(listOf(p(0.0, 0.0), p(120.0, 80.0)), PenSize.MEDIUM, InkStyle.FINELINER, InkColor.BLACK)

        val transparent = StringWriter()
        SvgExport.write(doc.snapshot(), transparent, SvgExport.Options(transparentBackground = true))
        val transparentSvg = transparent.toString()
        assertFalse("Transparent SVG must omit white paper rect", transparentSvg.contains("fill=\"#ffffff\""))
        assertFalse("No paper grid requested", transparentSvg.contains("id=\"paper-grid\""))

        for (grid in listOf(
            org.sketchfield.core.canvas.PaperGrid.DOTS,
            org.sketchfield.core.canvas.PaperGrid.SQUARE,
            org.sketchfield.core.canvas.PaperGrid.LINED,
            org.sketchfield.core.canvas.PaperGrid.ISOMETRIC,
        )) {
            val withGrid = StringWriter()
            SvgExport.write(doc.snapshot(), withGrid, SvgExport.Options(transparentBackground = false, paperGrid = grid))
            val svg = withGrid.toString()
            assertTrue("Expected white background for $grid", svg.contains("fill=\"#ffffff\""))
            assertTrue("Expected paper-grid group for $grid", svg.contains("<g id=\"paper-grid\""))
        }
    }
}
