package org.sketchfield.core.ink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StrokePredictorTest {
    @Test fun predictsSmoothLinearContinuationAndClampsMaxJump() {
        val live = listOf(
            StrokeSample(0.0, 0.0, 0L, 0.5f),
            StrokeSample(10.0, 0.0, 10L, 0.6f),
            StrokeSample(20.0, 0.0, 20L, 0.7f),
        )
        val pred = StrokePredictor.predictNext(live, maxLookaheadWorld = 50.0, horizonMs = 14L)
        assertNotNull(pred)
        assertTrue("Predicted X should advance ahead of 20.0", pred!!.x > 25.0 && pred.x <= 34.0)
        assertEquals(0.0, pred.y, 1e-6)
        assertEquals(0.7f, pred.pressure, 1e-6f)

        val clamped = StrokePredictor.predictNext(live, maxLookaheadWorld = 5.0, horizonMs = 14L)
        assertNotNull(clamped)
        assertEquals(25.0, clamped!!.x, 1e-6)
    }

    @Test fun suppressesPredictionOnSharpCornersAndStaleSamples() {
        // 90-degree corner should suppress prediction completely so corners never overshoot
        val corner = listOf(
            StrokeSample(0.0, 0.0, 0L, 0.5f),
            StrokeSample(20.0, 0.0, 10L, 0.5f),
            StrokeSample(20.0, 20.0, 20L, 0.5f),
        )
        assertNull(StrokePredictor.predictNext(corner, maxLookaheadWorld = 40.0))

        // Stale gap (>45ms) suppresses prediction
        val stale = listOf(
            StrokeSample(0.0, 0.0, 0L, 0.5f),
            StrokeSample(10.0, 0.0, 10L, 0.5f),
            StrokeSample(20.0, 0.0, 100L, 0.5f),
        )
        assertNull(StrokePredictor.predictNext(stale, maxLookaheadWorld = 40.0))
    }
}
