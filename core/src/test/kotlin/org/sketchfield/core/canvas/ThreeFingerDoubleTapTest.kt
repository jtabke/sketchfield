package org.sketchfield.core.canvas

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThreeFingerDoubleTapTest {
    private fun tripleTap(
        tap: ThreeFingerDoubleTap,
        time: Long,
        x: Float = 100f,
        y: Float = 100f,
        join2Offset: Long = 15L,
        join3Offset: Long = 30L,
        movedOutside: Boolean = false,
        leave1Offset: Long = 60L,
        leave2Offset: Long = 70L,
        endOffset: Long = 80L,
    ): Boolean {
        tap.begin(time, x, y)
        tap.join(time + join2Offset)
        tap.join(time + join3Offset)
        tap.move(!movedOutside)
        tap.leave(time + leave1Offset)
        tap.leave(time + leave2Offset)
        return tap.end(time + endOffset)
    }

    @Test fun twoCleanThreeFingerTapsTriggerRedoAndConsumeState() {
        val tap = ThreeFingerDoubleTap(slop = 8f, doubleSlop = 50f, gap = 300)
        assertTrue(tap.inside(105f, 105f, 100f, 100f))
        assertFalse(tap.inside(109f, 100f, 100f, 100f))

        assertFalse(tripleTap(tap, 100L))
        assertTrue(tripleTap(tap, 250L, x = 120f, y = 110f))
        // Consumed: a 3rd tap starts a fresh sequence rather than firing immediately.
        assertFalse(tripleTap(tap, 400L, x = 120f, y = 110f))
        assertTrue(tripleTap(tap, 550L, x = 125f, y = 115f))
    }

    @Test fun rejectsTwoFingerAndFourFingerTaps() {
        val tap = ThreeFingerDoubleTap(slop = 8f, doubleSlop = 50f, gap = 300)
        fun twoFingerTap(time: Long): Boolean {
            tap.begin(time, 100f, 100f)
            tap.join(time + 15L)
            tap.leave(time + 50L)
            return tap.end(time + 70L)
        }
        assertFalse(twoFingerTap(100L))
        assertFalse(twoFingerTap(240L))

        // Intervening 2-finger tap cancels a prior valid 3-finger tap.
        assertFalse(tripleTap(tap, 500L))
        assertFalse(twoFingerTap(640L))
        assertFalse(tripleTap(tap, 780L))

        // 4th finger joining cancels the tap.
        tap.begin(1000L, 100f, 100f)
        tap.join(1010L)
        tap.join(1020L)
        tap.join(1030L)
        assertFalse(tap.pending)
        assertFalse(tap.end(1060L))
    }

    @Test fun driftOutsideSlopCancelsTapAndClearsPriorFirstTap() {
        val tap = ThreeFingerDoubleTap(slop = 8f, doubleSlop = 50f, gap = 300)
        assertFalse(tripleTap(tap, 100L))
        assertFalse(tripleTap(tap, 250L, movedOutside = true))
        // First tap was cleared by the canceled second tap.
        assertFalse(tripleTap(tap, 400L))
    }

    @Test fun slowJoinOrSlowReleaseIsRejected() {
        val tap = ThreeFingerDoubleTap(slop = 8f, doubleSlop = 50f, gap = 300)
        // Third finger joins after 150ms limit.
        assertFalse(tripleTap(tap, 100L))
        assertFalse(tripleTap(tap, 250L, join3Offset = 151L, leave1Offset = 180L, leave2Offset = 190L, endOffset = 200L))

        // Release exceeds 260ms limit.
        assertFalse(tripleTap(tap, 600L))
        assertFalse(tripleTap(tap, 750L, leave1Offset = 200L, leave2Offset = 240L, endOffset = 261L))

        // Exact boundary (join at 150ms, end at 260ms) is accepted.
        assertFalse(tripleTap(tap, 1200L, join3Offset = 150L, leave1Offset = 220L, leave2Offset = 240L, endOffset = 260L))
        assertTrue(tripleTap(tap, 1550L, join3Offset = 150L, leave1Offset = 220L, leave2Offset = 240L, endOffset = 260L))
    }

    @Test fun gapExpirationTooFastGapAndDoubleSlopDistanceRejectSecondTap() {
        val tap = ThreeFingerDoubleTap(slop = 8f, doubleSlop = 50f, gap = 300)
        // Gap > 300ms expires first tap (100 + 80 = 180 -> 481 is 301ms later).
        assertFalse(tripleTap(tap, 100L))
        assertFalse(tripleTap(tap, 481L))
        // That expired second tap became the new first tap.
        assertTrue(tripleTap(tap, 650L))

        // Gap < 40ms rejected (1000 + 80 = 1080 -> 1110 is 30ms later).
        assertFalse(tripleTap(tap, 1000L))
        assertFalse(tripleTap(tap, 1110L))

        // Outside doubleSlop rejected.
        assertFalse(tripleTap(tap, 1500L, x = 100f, y = 100f))
        assertFalse(tripleTap(tap, 1650L, x = 200f, y = 100f))

        // Explicit cancel clears armed state.
        assertFalse(tripleTap(tap, 2000L))
        tap.cancel()
        assertFalse(tripleTap(tap, 2150L))
    }
}
