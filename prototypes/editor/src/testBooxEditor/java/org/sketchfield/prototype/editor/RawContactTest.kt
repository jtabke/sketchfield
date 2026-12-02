package org.sketchfield.prototype.editor

import org.junit.Assert.*
import org.junit.Test
import org.sketchfield.core.canvas.TwoFingerNavigation
import org.sketchfield.core.canvas.Viewport
import org.sketchfield.core.ink.StrokeSample

class RawContactTest {
    private val camera = Viewport(1e9, -1e9)
    private val ended = mutableListOf<List<StrokeSample>>()
    private val input = RawContact(camera, 4000f, { x, y -> x in 0f..100f && y in 0f..100f },
        {}) { points, _, _ -> ended.add(points) }
    private val a = PenPoint(10f, 0f, 100f, 15)
    private val b = PenPoint(12f, 2f, 2000f, 15)
    private val c = PenPoint(14f, 4f, 4100f, 17)
    private fun samples(vararg points: PenPoint) = points.map {
        StrokeSample(1e9 + it.x, -1e9 + it.y, it.timeMs, it.force / 4000f)
    }

    @Test fun cumulativeListReplacesMovesWithEndpointsAndPinnedTransform() {
        input.arm()
        input.begin(false, a); input.move(false, b.copy(y = 79f))
        // Even a bad host which moves the camera mid-contact cannot bend this stroke.
        TwoFingerNavigation(camera).apply {
            startContact(); update(1, 0f, 0f, 2, 8f, 0f); update(1, 40f, 8f, 2, 56f, 8f)
        }
        val list = mutableListOf(b)
        input.list(false, list); list.clear()
        assertTrue(ended.isEmpty())
        input.end(false, c); input.end(false, c)
        assertEquals(samples(a, b, c), ended.single())
    }

    @Test fun streamOnlyDotEqualTimePressureAndRetirement() {
        input.begin(false, a); input.end(false, c) // partial attach cannot commit
        input.arm()
        input.begin(false, a); input.begin(false, a); input.end(false, a)
        input.begin(false, a); input.move(false, a.copy(force = 300f)); input.list(false, emptyList())
        input.end(false, null)
        input.contactDown(); input.begin(true, a); input.contactUp(); input.contactDown()
        input.retire() // Even the retained A can no longer finish.
        input.list(true, listOf(c)); input.end(true, c)
        input.begin(false, b); input.end(false, b)
        assertEquals(listOf(1, 2), ended.map { it.size })
        assertEquals(listOf(0.025f, 0.075f), ended.last().map { it.pressure })
    }

    @Test fun repeatedSdkBeginWithoutConfirmedRecontactKeepsEarlierMoves() {
        input.arm()
        input.begin(false, a); input.move(false, b) // SDK first, including when Android lags
        input.contactDown(); input.begin(false, b)
        input.contactUp(); input.begin(false, c) // could still be a queued repeat
        assertTrue(ended.isEmpty())
        input.end(false, c)
        assertEquals(samples(a, b, c), ended.single())
    }

    @Test fun earlySdkBeginKeepsItsOwnToolAndMovesNotTheAbandonedList() {
        input.arm()
        input.contactDown(); input.begin(true, a); input.list(true, listOf(a)); input.contactUp()
        input.begin(false, b); input.move(false, c)
        input.contactDown(); input.end(false, null)
        assertFalse(input.holdsPost) // B's own END need not wait for its delayed Android UP.
        input.contactUp()
        assertEquals(samples(b, c), ended.single())
    }

    @Test fun earlySdkListAloneCanSupplyTheNewDot() {
        input.arm()
        input.contactDown(); input.begin(false, a); input.contactUp()
        input.begin(true, null); input.list(true, listOf(b))
        input.contactDown(); input.contactUp(); input.end(true, null)
        assertEquals(samples(b), ended.single())
    }

    @Test fun androidRecontactOnEitherSideOfEachReaderCallbackPreservesSdkBoundaries() {
        val (x, y, z) = listOf(a, b, c).map { it.copy(x = it.x + 50, timeMs = it.timeMs + 20) }
        input.arm()
        // The nine ordered histories from the standalone reference (48f009c). Only DOWN(B)
        // moves through the SDK stream; the middle point of each stroke comes only from LIST.
        for (endA in listOf(true, false)) for (edge in listOf("A list", "A end", "B begin", "B list", "B end")) {
            if (!endA && edge == "A end") continue
            fun downBefore(callback: String) { if (edge == callback) input.contactDown() }
            ended.clear()
            input.contactDown(); input.begin(false, a); input.contactUp()
            downBefore("A list"); input.list(false, listOf(a, b))
            assertTrue(ended.isEmpty())
            if (endA) { downBefore("A end"); input.end(false, c) }
            downBefore("B begin"); input.begin(false, x)
            downBefore("B list"); input.list(false, listOf(x, y))
            downBefore("B end"); input.contactUp(); input.end(false, z)
            val expected = if (endA) listOf(samples(a, b, c), samples(x, y, z)) else listOf(samples(x, y, z))
            assertEquals("END(A)=$endA, DOWN(B) before $edge", expected, ended)
        }
    }

    @Test fun crossedLimitMalformedOrMixedToolCannotEdit() {
        input.arm()
        input.begin(false, a); input.end(false, c, outside = true)
        input.begin(true, a); input.list(true, listOf(b.copy(force = Float.NaN))); input.end(true, c)
        input.begin(true, a.copy(x = -3f)); input.end(true, c)
        input.begin(false, a); input.move(true, b); input.end(true, c)
        assertEquals(4, ended.size)
        assertTrue(ended.all { it.isEmpty() })
    }
}
