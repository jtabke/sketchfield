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
        assertTrue("Expected highlighter path with opacity", svg.contains("stroke=\"#e4ae00\"") && svg.contains("opacity=\"0.31\""))
        assertFalse("Far origin should be shifted to local coordinates", svg.contains("1000000"))
    }

    @Test fun emptyDocumentProducesValidSvg() {
        val out = StringWriter()
        SvgExport.write(StrokeDocument().snapshot(), out)
        val svg = out.toString()
        assertTrue(svg.contains("viewBox=\"0 0 400 300\""))
        assertTrue(svg.trim().endsWith("</svg>"))
    }
}
