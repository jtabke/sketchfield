package org.sketchfield.core.canvas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiFingerTapTest {
    @Test
    fun twoFingerQuickTapTriggersUndo() {
        val tap = MultiFingerTap(moveLimitPx = 16f)
        tap.begin(pointerId = 0, x = 100f, y = 100f, timeMs = 1000L, lastStylusUpMs = 500L, navigating = false)
        tap.join(pointerId = 1, x = 180f, y = 100f, timeMs = 1040L, pointerCount = 2)
        assertFalse(tap.checkMove(0, 105f, 104f))
        assertFalse(tap.checkMove(1, 178f, 102f))
        assertEquals(MultiFingerTap.Action.UNDO, tap.end(timeMs = 1150L, navigating = false))
    }

    @Test
    fun threeFingerQuickTapTriggersRedo() {
        val tap = MultiFingerTap(moveLimitPx = 16f)
        tap.begin(0, 100f, 100f, 1000L, lastStylusUpMs = 0L, navigating = false)
        tap.join(1, 160f, 100f, 1030L, pointerCount = 2)
        tap.join(2, 220f, 100f, 1060L, pointerCount = 3)
        assertEquals(MultiFingerTap.Action.REDO, tap.end(1180L, navigating = false))
    }

    @Test
    fun singleFingerTapDoesNothing() {
        val tap = MultiFingerTap(moveLimitPx = 16f)
        tap.begin(0, 100f, 100f, 1000L, lastStylusUpMs = 0L, navigating = false)
        assertNull(tap.end(1100L, navigating = false))
    }

    @Test
    fun movementBeyondSlopCancelsTap() {
        val tap = MultiFingerTap(moveLimitPx = 16f)
        tap.begin(0, 100f, 100f, 1000L, lastStylusUpMs = 0L, navigating = false)
        tap.join(1, 180f, 100f, 1020L, pointerCount = 2)
        assertTrue(tap.checkMove(0, 130f, 100f))
        assertTrue(tap.moved)
        assertFalse(tap.active)
        assertNull(tap.end(1120L, navigating = false))
    }

    @Test
    fun slowJoinOrSlowReleaseIsRejected() {
        val tap = MultiFingerTap(moveLimitPx = 16f)
        tap.begin(0, 100f, 100f, 1000L, lastStylusUpMs = 0L, navigating = false)
        tap.join(1, 180f, 100f, 1250L, pointerCount = 2) // > 200ms join window
        assertNull(tap.end(1300L, navigating = false))

        tap.begin(0, 100f, 100f, 2000L, lastStylusUpMs = 0L, navigating = false)
        tap.join(1, 180f, 100f, 2040L, pointerCount = 2)
        assertNull(tap.end(2400L, navigating = false)) // > 320ms total duration
    }

    @Test
    fun stylusCooldownAndFourthFingerAreRejected() {
        val tap = MultiFingerTap(moveLimitPx = 16f)
        tap.begin(0, 100f, 100f, 1000L, lastStylusUpMs = 900L, navigating = false) // within 220ms cooldown
        tap.join(1, 180f, 100f, 1020L, pointerCount = 2)
        assertNull(tap.end(1080L, navigating = false))

        tap.begin(0, 100f, 100f, 2000L, lastStylusUpMs = 900L, navigating = false)
        tap.join(1, 160f, 100f, 2020L, pointerCount = 2)
        tap.join(2, 220f, 100f, 2040L, pointerCount = 3)
        tap.join(3, 280f, 100f, 2060L, pointerCount = 4) // 4th finger cancels
        assertNull(tap.end(2100L, navigating = false))
    }
}
