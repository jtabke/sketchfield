package org.sketchfield.core.geometry

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EraserSweepTest {
    @Test fun sparseEventsHitWhereTheCenterlinesCross() {
        fun hitsTo(x: Double, y: Double) = eraserSweepHitsSegment(
            -8.0, -4.0, x, y, 0.25,
            -3.0, 6.0, 3.0, -6.0, 0.5,
        )
        assertTrue(hitsTo(8.0, 4.0))
        assertFalse(hitsTo(-4.0, -2.0)) // Same direction, but stops short of the ink.
    }

    @Test fun parallelSweepTouchesAtSumOfRadiiButMissesNearbyInk() {
        // Both eraser centers are inside the ink's bounding box. The perpendicular offset
        // (-1, 0.75) has length 1.25, exactly the sum of the two radii.
        fun hits(dy: Double) = eraserSweepHitsSegment(
            2.0, 4.75 + dy, 8.0, 12.75 + dy, 0.75,
            0.0, 0.0, 12.0, 16.0, 0.5,
        )
        assertTrue(hits(0.0))
        assertFalse(hits(1.0 / 1024.0))
    }

    @Test fun roundCapsTouchBeyondTheCenterlineButNotInTheirBoundingBoxCorners() {
        fun hits(endX: Double) = eraserSweepHitsSegment(
            8.0, 1.0, endX, 1.0, 0.75,
            0.0, 0.0, 4.0, 0.0, 0.5,
        )
        assertTrue(hits(4.75)) // Endpoints are (0.75, 1) apart, distance 1.25.
        assertFalse(hits(4.75 + 1.0 / 1024.0))
    }

    @Test fun movingEraserCanHitOneInkSampleAndATapCanHitMidSegment() {
        assertTrue(eraserSweepHitsSegment(
            -5.0, 1.0, 5.0, 1.0, 0.75,
            0.0, 0.0, 0.0, 0.0, 0.25,
        ))
        assertTrue(eraserSweepHitsSegment(
            0.0, 1.0, 0.0, 1.0, 0.75,
            5.0, 0.0, -5.0, 0.0, 0.25,
        ))
    }

    @Test fun tapAgainstInkDotUsesCenterDistance() {
        fun hits(y: Double) = eraserSweepHitsSegment(
            3.0, y, 3.0, y, 3.0,
            0.0, 0.0, 0.0, 0.0, 2.0,
        )
        assertTrue(hits(4.0))
        assertFalse(hits(4.001))
    }

    @Test fun collinearZeroWidthSegmentsStillNeedToOverlap() {
        fun hits(endX: Double) = eraserSweepHitsSegment(
            9.0, 0.0, endX, 0.0, 0.0,
            0.0, 0.0, 4.0, 0.0, 0.0,
        )
        assertTrue(hits(3.0))
        assertTrue(hits(4.0))
        assertFalse(hits(4.001))
    }

    @Test fun localProjectionRetainsSmallDistancesAtFarOrigins() {
        for (origin in doubleArrayOf(-1e9, 1e9)) {
            val step = Math.ulp(origin)
            // The closest point is half a step along each axis: not representable in world
            // coordinates. The perpendicular distance is step / sqrt(2).
            fun hits(eraserRadius: Double) = eraserSweepHitsSegment(
                origin, -origin + step, origin, -origin + step, eraserRadius,
                origin, -origin, origin + 2 * step, -origin + 2 * step, 0.25 * step,
            )
            assertTrue(hits(0.5 * step))
            assertFalse(hits(0.25 * step))
        }
    }
}
