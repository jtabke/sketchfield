package org.sketchfield.core.ink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class StrokeStabilizerTest {
    @Test
    fun pressureCurvesPreserveEndpointsAndOrderMidpoint() {
        for (c in PressureCurve.entries) {
            assertEquals(0f, c.shape(0f), 1e-5f)
            assertEquals(1f, c.shape(1f), 1e-5f)
        }
        val midSoft = PressureCurve.SOFT.shape(0.5f)
        val midLin = PressureCurve.LINEAR.shape(0.5f)
        val midFirm = PressureCurve.FIRM.shape(0.5f)
        assertTrue(midSoft > midLin && midLin > midFirm)
    }

    @Test
    fun stabilizerReducesJitterWhileAnchoringEndpoints() {
        val raw = (0..20).map { i ->
            val jitter = if (i == 0 || i == 20) 0.0 else if (i % 2 == 0) 6.0 else -6.0
            StrokeSample(i * 10.0, jitter, i * 8L, 0.6f)
        }
        val smoothed = StrokeStabilizer.smooth(raw, 0.8f)
        assertEquals(raw.size, smoothed.size)
        assertEquals(raw.first(), smoothed.first())
        assertEquals(raw.last(), smoothed.last())
        val rawDeviation = raw.subList(2, 19).maxOf { abs(it.y) }
        val smoothDeviation = smoothed.subList(2, 19).maxOf { abs(it.y) }
        assertTrue("Expected smoother trajectory: $smoothDeviation < $rawDeviation", smoothDeviation < rawDeviation * 0.4)
    }

    @Test
    fun pencilTiltMultiplierStaysUnityWhenUprightAndBoostsWhenTilted() {
        assertEquals(1f, StrokeStabilizer.pencilTiltMultiplier(0f), 1e-5f)
        assertEquals(1f, StrokeStabilizer.pencilTiltMultiplier(0.35f), 1e-5f)
        val angled = StrokeStabilizer.pencilTiltMultiplier(0.85f)
        val flat = StrokeStabilizer.pencilTiltMultiplier(1.2f)
        assertTrue(angled > 1.2f && flat > angled)
        assertEquals(2.2f, flat, 1e-4f)
    }

    @Test
    fun calligraphyNibDifferentiatesDownstrokeFromHairlineDiagonal() {
        // Horizontal/diagonal along nib (~40°) should be thin; perpendicular (~130° downstroke) should be bold.
        val alongNib = (0..6).map { i -> StrokeSample(i * 10.0, i * 8.4, i * 8L, 0.7f) }
        val crossNib = (0..6).map { i -> StrokeSample(i * -8.4, i * 10.0, i * 8L, 0.7f) }
        val thinMod = StrokeStabilizer.applyCalligraphyNib(alongNib)
        val boldMod = StrokeStabilizer.applyCalligraphyNib(crossNib)
        assertTrue("Expected cross-nib downstroke (${boldMod[3].pressure}) > along-nib hairline (${thinMod[3].pressure})",
            boldMod[3].pressure > thinMod[3].pressure * 2.0f)
    }
}
