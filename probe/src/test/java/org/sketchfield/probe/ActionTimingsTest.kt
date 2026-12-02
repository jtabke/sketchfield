package org.sketchfield.probe

import java.io.PrintWriter
import java.io.StringWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionTimingsTest {
    private fun ActionTimings.lines(): List<String> {
        val text = StringWriter()
        PrintWriter(text).use { dump(it) }
        return text.toString().trimEnd().lines()
    }

    @Test fun coalescedEventsShareADrawAndPendingEventsHaveNoEndTime() {
        val t = ActionTimings("test")
        t.drawn(8, 9) // idle draw is counted but isn't attached to a future event
        t.record(ProbeAction.PEN_DOWN, 10, 12, 13)
        t.record(ProbeAction.PEN_MOVE, 14, 15, 16)
        t.drawn(20, 22)
        t.record(ProbeAction.PEN_UP, 25, 27, 27)
        val rows = t.lines()
        assertEquals("SF_LATENCY_V1 BEGIN test 3 0 2 0", rows.first())
        assertEquals(listOf("pen_down,10,12,13,2,20,22", "pen_move,14,15,16,2,20,22",
            "pen_up,25,27,27,0,0,0"), rows.subList(2, 5))
        assertEquals("SF_LATENCY_V1 END test", rows.last())
    }

    @Test fun cancelOnlyAffectsUnrenderedRowsOfTheCurrentPen() {
        val t = ActionTimings("test")
        t.record(ProbeAction.PEN_DOWN, 1, 1, 1)
        t.record(ProbeAction.PEN_UP, 2, 2, 2)
        t.record(ProbeAction.NAV_UPDATE, 3, 3, 3)
        t.record(ProbeAction.PEN_DOWN, 4, 4, 4)
        t.cancelLivePen()
        t.drawn(5, 6)
        t.record(ProbeAction.PEN_DOWN, 7, 7, 7)
        t.drawn(8, 9)
        t.record(ProbeAction.PEN_MOVE, 10, 10, 10)
        t.cancelLivePen()
        assertEquals("SF_LATENCY_V1 BEGIN test 6 0 2 2", t.lines().first())
        val frames = t.lines().drop(2).dropLast(1).map { it.split(',')[4].toInt() }
        assertEquals(listOf(1, 1, 1, -1, 2, -1), frames)
    }

    @Test fun overflowIsCountedAndDoesNotReplaceEarlierRows() {
        val t = ActionTimings("test", capacity = 1)
        t.record(ProbeAction.PEN_DOWN, 100, 101, 102)
        t.record(ProbeAction.PEN_MOVE, 103, 104, 105)
        t.drawn(106, 107)
        val rows = t.lines()
        assertEquals(1, t.dropped)
        assertEquals(1, t.size)
        assertTrue(rows.contains("pen_down,100,101,102,1,106,107"))
    }
}
