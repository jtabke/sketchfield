package org.sketchfield.core.canvas

import org.junit.Assert.assertEquals
import org.junit.Test

class CanvasScaleTest {
    @Test fun convertsAndFormatsGridCalibratedUnits() {
        val oneSquare = PaperGrid.BASE_SPACING
        assertEquals("${oneSquare.toInt()} px", CanvasScale.PIXELS.formatDistance(oneSquare))
        assertEquals("10 mm", CanvasScale.MILLIMETERS.formatDistance(oneSquare))
        assertEquals("1.0 cm", CanvasScale.CENTIMETERS.formatDistance(oneSquare))
        assertEquals("1.0 in", CanvasScale.INCHES.formatDistance(oneSquare * 2.0))
        assertEquals("3.5 ft", CanvasScale.FEET.formatDistance(oneSquare * 3.5))
        assertEquals("2.0 m", CanvasScale.METERS.formatDistance(oneSquare * 4.0))
        assertEquals(CanvasScale.PIXELS, CanvasScale.decode(999))
    }
}
