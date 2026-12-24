package org.sketchfield.core.ink

import org.junit.Assert.assertEquals
import org.junit.Test

class InkColorMapperTest {
    @Test fun exactPaletteColorsMapToThemselves() {
        for (c in InkColor.entries) {
            assertEquals(c, InkColorMapper.nearest(0xFF000000.toInt() or c.rgb))
        }
    }

    @Test fun sampledArbitraryRgbMapsToPerceptuallyNearestSwatch() {
        assertEquals(InkColor.BLACK, InkColorMapper.nearest(0x111111))
        assertEquals(InkColor.BLUE, InkColorMapper.nearest(0x1045A0))
        assertEquals(InkColor.RED, InkColorMapper.nearest(0xCC2222))
        assertEquals(InkColor.YELLOW, InkColorMapper.nearest(0xF0C010))
        assertEquals(InkColor.GREEN, InkColorMapper.nearest(0x188044))
        assertEquals(InkColor.LIGHT_GRAY, InkColorMapper.nearest(0xCCCCCC))
        assertEquals(InkColor.WHITE, InkColorMapper.nearest(0xF8F8F8))
    }

    @Test fun toneGroupsCoverAllPaletteEntries() {
        val all = InkColorMapper.neutrals + InkColorMapper.cool + InkColorMapper.warm
        assertEquals(InkColor.entries.toSet(), all.toSet())
    }
}
