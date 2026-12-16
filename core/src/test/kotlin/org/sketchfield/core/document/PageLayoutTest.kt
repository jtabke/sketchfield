package org.sketchfield.core.document

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PageLayoutTest {
    @Test
    fun arrangesHorizontalSpreadWithConsistentGutter() {
        val first = ImageBounds(0.0, 0.0, 200.0, 300.0)
        val arranged = PageLayout.arrange(
            firstBounds = first,
            pageSizes = listOf(800 to 1200, 800 to 1200, 1200 to 800),
            horizontal = true,
            gapFraction = 0.1,
        )
        assertEquals(3, arranged.size)
        assertEquals(first, arranged[0])
        assertEquals(220.0, arranged[1].left, 1e-6)
        assertEquals(420.0, arranged[1].right, 1e-6)
        assertEquals(0.0, arranged[1].top, 1e-6)
        assertEquals(300.0, arranged[1].bottom, 1e-6)
        // Landscape 3rd page preserves aspect ratio and centers vertically against first page.
        assertEquals(440.0, arranged[2].left, 1e-6)
        assertEquals(740.0, arranged[2].right, 1e-6)
        assertEquals(50.0, arranged[2].top, 1e-6)
        assertEquals(250.0, arranged[2].bottom, 1e-6)
    }

    @Test
    fun arrangesVerticalStackCenteredHorizontally() {
        val first = ImageBounds(100.0, 50.0, 300.0, 350.0)
        val arranged = PageLayout.arrange(
            firstBounds = first,
            pageSizes = listOf(800 to 1200, 400 to 800),
            horizontal = false,
            gapFraction = 0.1,
        )
        assertEquals(2, arranged.size)
        assertEquals(150.0, arranged[1].left, 1e-6)
        assertEquals(250.0, arranged[1].right, 1e-6)
        assertEquals(380.0, arranged[1].top, 1e-6)
        assertEquals(580.0, arranged[1].bottom, 1e-6)
    }

    @Test
    fun singlePageReturnsFirstBoundsUnchanged() {
        val first = ImageBounds(-50.0, -50.0, 50.0, 75.0)
        val arranged = PageLayout.arrange(first, listOf(400 to 600), horizontal = false)
        assertEquals(listOf(first), arranged)
        assertTrue(PageLayout.arrange(first, emptyList(), horizontal = true).isEmpty())
    }
}
