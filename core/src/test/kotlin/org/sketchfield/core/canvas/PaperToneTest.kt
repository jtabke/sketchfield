package org.sketchfield.core.canvas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PaperToneTest {
    @Test fun roundTripsWireAndDarkInversionFlag() {
        for (tone in PaperTone.entries) {
            assertEquals(tone, PaperTone.decode(tone.wire))
        }
        assertEquals(PaperTone.WHITE, PaperTone.decode(99))
        assertFalse(PaperTone.WHITE.invertBlackInk)
        assertFalse(PaperTone.WARM_CREAM.invertBlackInk)
        assertTrue(PaperTone.DARK_SLATE.invertBlackInk)
    }
}
