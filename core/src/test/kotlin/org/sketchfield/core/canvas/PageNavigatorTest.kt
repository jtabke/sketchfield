package org.sketchfield.core.canvas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.sketchfield.core.document.ImageAsset
import org.sketchfield.core.document.ImageBounds
import org.sketchfield.core.document.StrokeDocument

class PageNavigatorTest {
    private val samplePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)

    @Test fun prefersPageFramesWhenAtLeastTwoExist() {
        val frames = listOf(
            PageFrame(1L, "Page 1", 0.0, 0.0, 1000.0, 1400.0),
            PageFrame(2L, "Page 2", 1100.0, 0.0, 2100.0, 1400.0),
        )
        val targets = PageNavigator.targets(frames, null)
        assertEquals(2, targets.size)
        assertEquals("Page 1", targets[0].label)
        assertEquals("Page 2", targets[1].label)
        assertEquals(0, PageNavigator.currentIndex(targets, 400.0, 700.0))
        assertEquals(1, PageNavigator.currentIndex(targets, 1600.0, 700.0))
        assertEquals(1, PageNavigator.stepIndex(0, +1, targets.size))
        assertEquals(1, PageNavigator.stepIndex(1, +1, targets.size))
        assertEquals(0, PageNavigator.stepIndex(1, -1, targets.size))
    }

    @Test fun fallsBackToVisiblePdfLayerImagesInReadingOrder() {
        val doc = StrokeDocument()
        doc.addLayer("PDF")
        val pdfLayer = doc.activeLayerId
        val asset = ImageAsset(600, 800, samplePng)
        // Add out of vertical order to verify sorting
        doc.addImage(pdfLayer, asset, ImageBounds(0.0, 900.0, 600.0, 1700.0))
        doc.addImage(pdfLayer, asset, ImageBounds(0.0, 0.0, 600.0, 800.0))

        val targets = PageNavigator.targets(emptyList(), doc)
        assertEquals(2, targets.size)
        assertEquals(0.0, targets[0].top, 1e-6)
        assertEquals(900.0, targets[1].top, 1e-6)
        assertEquals(0, PageNavigator.currentIndex(targets, 300.0, 350.0))
        assertEquals(1, PageNavigator.currentIndex(targets, 300.0, 1200.0))

        // Hiding the PDF layer hides page jump targets
        doc.setLayerVisible(pdfLayer, false)
        assertTrue(PageNavigator.targets(emptyList(), doc).isEmpty())
    }

    @Test fun returnsEmptyWhenFewerThanTwoPages() {
        val singleFrame = listOf(PageFrame(1L, "Page 1", 0.0, 0.0, 1000.0, 1400.0))
        assertTrue(PageNavigator.targets(singleFrame, StrokeDocument()).isEmpty())
    }
}
