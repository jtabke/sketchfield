package org.sketchfield.core.canvas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PaperGridTest {
    @Test fun adaptiveSpacingKeepsScreenStepReadableAcrossZoomLimits() {
        for (scale in listOf(0.125, 0.25, 0.5, 1.0, 2.0, 4.0, 8.0, 16.0)) {
            val spacing = PaperGrid.effectiveSpacing(scale)
            val px = spacing * scale
            assertTrue("Expected readable step at scale=$scale, got $px px", px >= PaperGrid.MIN_STEP_PX)
        }
        assertEquals(PaperGrid.BASE_SPACING, PaperGrid.effectiveSpacing(1.0), 0.0)
    }

    @Test fun indexRangeWorksAtFarWorldOriginsAndCapsRunawayQueries() {
        val far = 1e9
        val range = PaperGrid.indexRange(far - 100.0, far + 100.0, 36.0)
        assertNotNull(range)
        assertTrue(range!!.first * 36.0 <= far - 100.0)
        assertTrue(range.last * 36.0 >= far + 100.0)
        assertNull(PaperGrid.indexRange(-1e9, 1e9, 36.0, maxCount = 512))
    }

    @Test fun wireDecodeFallsBackToNone() {
        for (grid in PaperGrid.entries) assertEquals(grid, PaperGrid.decode(grid.wire))
        assertEquals(PaperGrid.NONE, PaperGrid.decode(99))
    }
}
