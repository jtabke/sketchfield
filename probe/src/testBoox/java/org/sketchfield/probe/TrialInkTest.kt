package org.sketchfield.probe

import org.junit.Assert.*
import org.junit.Test

class TrialInkTest {
    private val a = Nib(2f, 4f, 7f, 10)
    private val b = Nib(5f, 6f, 1800f, 11)
    private val c = Nib(8f, 2f, 3600f, 12)

    @Test fun previewSwitchChangesPostsNotTheFinalStroke() {
        fun write(hardware: Boolean): TrialStroke {
            val ink = TrialInk(); val g = ink.newSession(); ink.takeFrame(hardware)
            ink.begin(g, a, !hardware); ink.move(g, b, !hardware)
            val live = ink.takeFrame(hardware)
            if (hardware) assertNull(live) else assertEquals(2, live!!.strokes.single().points.size)
            ink.list(g, listOf(a, b, c)); assertTrue(ink.end(g, c, !hardware))
            val frame = ink.takeFrame(hardware)!!
            assertNotNull(frame.damage)
            assertNull(ink.takeFrame(hardware))
            return frame.strokes.single()
        }
        val on = write(true); assertEquals(write(false).points, on.points)
        assertEquals(listOf(7f, 1800f, 3600f), on.points.map { it.pressure }) // keep raw units
    }

    @Test fun listReplacesRatherThanConcatenatesAndPreservesMissingEndpoints() {
        val ink = TrialInk(); val g = ink.newSession()
        ink.begin(g, a, false); ink.begin(g, a, false); ink.move(g, b.copy(x = 99f), false)
        ink.list(g, listOf(b)); ink.list(g, listOf(b)); ink.end(g, c, false)
        assertFalse(ink.end(g, c, false))
        assertEquals(listOf(2.0, 5.0, 8.0), ink.takeFrame(true)!!.strokes.single().points.map { it.x })
    }

    @Test fun missingListFallsBackToMovesAndKeepsChangesAtEqualTimes() {
        val ink = TrialInk(); val g = ink.newSession()
        ink.begin(g, a, false); ink.move(g, a, false); ink.move(g, b.copy(timeMs = a.timeMs), false)
        ink.list(g, emptyList()); ink.end(g, c, false)
        assertEquals(listOf(2.0, 5.0, 8.0), ink.takeFrame(true)!!.strokes.single().points.map { it.x })
        ink.begin(g, a, false); ink.end(g, a, false)
        assertEquals(1, ink.takeFrame(true)!!.strokes.last().points.size)
    }

    @Test fun rapidRecontactDefersHandoffWithoutLosingEitherStroke() {
        val ink = TrialInk(); val g = ink.newSession(); ink.takeFrame(true)
        ink.begin(g, a, false); ink.end(g, a, false)
        ink.begin(g, b, false); assertNull(ink.takeFrame(true))
        ink.end(g, b, false)
        val frame = ink.takeFrame(true)!!
        assertEquals(2, frame.strokes.size); assertEquals(Box(2.0, 4.0, 5.0, 6.0), frame.damage)
    }

    @Test fun cancellationAndLateSdkCallbacksNeverCommitIntoAnotherSession() {
        val ink = TrialInk(); val old = ink.newSession()
        ink.begin(old, a, true); ink.takeFrame(false); val current = ink.newSession()
        assertFalse(ink.begin(old, a, false)); ink.begin(current, b, false)
        ink.move(old, a, false); ink.list(old, listOf(c)); assertFalse(ink.end(old, a, false))
        assertTrue(ink.end(current, b, false))
        val frame = ink.takeFrame(true)!!
        assertNull(frame.damage); assertEquals(listOf(5.0), frame.strokes.single().points.map { it.x })
    }

    @Test fun redrawAfterZoomAndPanUsesWorldSamplesNotAnOldScreenTrack() {
        val ink = TrialInk()
        ink.navigate(0.0, 0.0, 10.0, 20.0, 2.0)
        val g = ink.newSession(); ink.begin(g, a, false); ink.end(g, b, false)
        val atLift = ink.takeFrame(true)!!
        val points = atLift.strokes.single().points
        assertEquals(a.x, atLift.pose.x(points[0].x), 0f)
        assertEquals(a.y, atLift.pose.y(points[0].y), 0f)
        assertEquals(8.0, PEN_WIDTH * atLift.pose.scale, 0.0)
        ink.navigate(10.0, 20.0, 310.0, 420.0, 0.5)
        ink.navigate(310.0, 420.0, 10.0, 20.0, 2.0)
        val returned = ink.takeFrame(true)!!
        assertNull(returned.damage); assertEquals(atLift.pose, returned.pose)
        assertEquals(points, returned.strokes.single().points)
    }

    @Test fun finalDamageCoversEitherLiveTrackOutsideTheAuthoritativeList() {
        for (hardware in listOf(false, true)) {
            val ink = TrialInk(); val g = ink.newSession()
            ink.takeFrame(hardware); ink.begin(g, a, !hardware); ink.move(g, b.copy(x = 100f), !hardware)
            ink.takeFrame(hardware); ink.list(g, listOf(a, c)); ink.end(g, c, !hardware)
            val frame = ink.takeFrame(hardware)!!
            assertEquals(100.0, frame.damage!!.right, 0.0)
            assertEquals(8.0, frame.strokes.single().bounds.right, 0.0)
            assertEquals(1, ink.listCount); assertEquals(2L, ink.sampleCount)
        }
    }
}
