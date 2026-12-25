package org.sketchfield.v2

import org.sketchfield.v2.tools.ShapeInk
import org.sketchfield.v2.tools.StrokeSample

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class ShapeInkTest {
    private fun p(x: Double, y: Double) = StrokeSample(x, y, 0, .5f)

    @Test fun fitsLineAndClosedShapesButNotOpenCurve() {
        val line = List(9) { p(it * 10.0, it % 2 * 1.0) }
        assertEquals(listOf(line.first(), line.last()), ShapeInk.recognize(line, 24.0))
        val box = listOf(p(0.0, 0.0), p(40.0, 1.0), p(80.0, 0.0), p(79.0, 35.0),
            p(80.0, 70.0), p(40.0, 69.0), p(0.0, 70.0), p(1.0, 35.0), p(0.0, 0.0))
        assertEquals(5, ShapeInk.recognize(box, 24.0)?.size)
        val ellipse = List(33) { p(40 * cos(it * PI / 16), 30 * sin(it * PI / 16)) }
        assertEquals(49, ShapeInk.recognize(ellipse, 24.0)?.size)
        assertNull(ShapeInk.recognize(ellipse.take(23), 24.0))
    }

    @Test fun recognizesHandDrawnSquareTiltedRectangleTriangleAndOvershotCircle() {
        // Slightly wobbly hand-drawn square with small closing overshoot.
        val handSquare = listOf(
            p(0.0, 2.0), p(25.0, -1.0), p(50.0, 1.0), p(76.0, 0.0), p(98.0, 3.0),
            p(101.0, 30.0), p(99.0, 65.0), p(100.0, 99.0),
            p(72.0, 102.0), p(40.0, 98.0), p(3.0, 100.0),
            p(-2.0, 70.0), p(1.0, 35.0), p(0.0, 5.0), p(10.0, 2.0),
        )
        val sq = ShapeInk.recognize(handSquare, 24.0)
        assertNotNull("Hand-drawn square should be recognized", sq)
        assertEquals(5, sq!!.size)
        assertEquals(sq.first().x, sq.last().x, 1e-6)
        assertEquals(sq.first().y, sq.last().y, 1e-6)

        // Tilted 30-degree rectangle.
        val rad = Math.toRadians(30.0)
        val cosA = cos(rad); val sinA = sin(rad)
        fun rot(u: Double, v: Double) = p(200.0 + u * cosA - v * sinA, 200.0 + u * sinA + v * cosA)
        val tiltedRect = listOf(
            rot(0.0, 0.0), rot(60.0, 1.0), rot(120.0, 0.0),
            rot(120.0, 40.0), rot(119.0, 80.0),
            rot(60.0, 81.0), rot(0.0, 80.0),
            rot(1.0, 40.0), rot(2.0, 2.0),
        )
        val tr = ShapeInk.recognize(tiltedRect, 24.0)
        assertNotNull("Tilted rectangle should be recognized", tr)
        assertEquals(5, tr!!.size)

        // Hand-drawn triangle.
        val tri = listOf(
            p(50.0, 0.0), p(75.0, 45.0), p(100.0, 90.0),
            p(50.0, 92.0), p(0.0, 90.0),
            p(25.0, 44.0), p(48.0, 3.0),
        )
        val fitTri = ShapeInk.recognize(tri, 24.0)
        assertNotNull("Hand-drawn triangle should be recognized", fitTri)
        assertEquals(4, fitTri!!.size)

        // Slightly wobbly circle with a small gap.
        val wobblyCircle = List(30) { i ->
            val a = 2 * PI * i / 32.0
            val jitter = 1.0 + (if (i % 3 == 0) 0.07 else -0.05)
            p(100.0 + 50.0 * jitter * cos(a), 100.0 + 50.0 * jitter * sin(a))
        }
        val fitCircle = ShapeInk.recognize(wobblyCircle, 24.0)
        assertNotNull("Wobbly hand-drawn circle should be recognized", fitCircle)
        assertEquals(49, fitCircle!!.size)
    }

    @Test fun snapLineSnapsTo45DegreeIncrementsAndPreservesLengthAndMetadata() {
        val a = StrokeSample(10.0, 20.0, 100L, 0.25f)
        val len = 100.0
        for (deg in listOf(0.0, 45.0, 90.0, 135.0, 180.0, -135.0, -90.0, -45.0)) {
            val rad = Math.toRadians(deg + 2.5)
            val b = StrokeSample(a.x + len * cos(rad), a.y + len * sin(rad), 250L, 0.85f)
            val snapped = ShapeInk.snapLine(a, b)
            assertEquals(2, snapped.size)
            assertEquals(a, snapped[0])
            assertEquals(250L, snapped[1].timeMs)
            assertEquals(0.85f, snapped[1].pressure, 0f)
            val dx = snapped[1].x - a.x
            val dy = snapped[1].y - a.y
            assertEquals(len, kotlin.math.hypot(dx, dy), 1e-9)
            val targetRad = Math.toRadians(deg)
            assertEquals(a.x + len * cos(targetRad), snapped[1].x, 1e-9)
            assertEquals(a.y + len * sin(targetRad), snapped[1].y, 1e-9)
        }

        val offRad = Math.toRadians(22.5)
        val offB = StrokeSample(a.x + len * cos(offRad), a.y + len * sin(offRad), 300L, 0.7f)
        assertEquals(listOf(a, offB), ShapeInk.snapLine(a, offB))

        assertEquals(listOf(a), ShapeInk.snapLine(a, a.copy(timeMs = 200L)))
        val tinyB = a.copy(x = a.x + 1e-8, y = a.y + 1e-8, timeMs = 200L)
        assertEquals(listOf(a, tinyB), ShapeInk.snapLine(a, tinyB))
    }

    @Test fun recognizesSmallHandDrawnShapesAndTiltedEllipsesWithoutFalsePositives() {
        // Small 28 px hand-drawn circle with realistic ~2.5 px wobble & small gap.
        val smallCircle = List(22) { i ->
            val a = 2 * PI * i / 24.0
            val w = 14.0 + (if (i % 3 == 0) 2.2 else -1.6)
            p(100.0 + w * cos(a), 100.0 + w * sin(a))
        }
        assertEquals("Small 28px circle should snap", 49, ShapeInk.recognize(smallCircle, 18.0)?.size)

        // Small 30 px hand-drawn checkbox square with slight wobble & closing gap.
        val smallSquare = listOf(
            p(0.0, 1.5), p(15.0, -1.0), p(31.0, 1.0),
            p(30.0, 16.0), p(31.5, 30.0),
            p(15.0, 31.5), p(-1.0, 29.5),
            p(1.0, 15.0), p(2.0, 4.0),
        )
        assertEquals("Small 30px square should snap", 5, ShapeInk.recognize(smallSquare, 18.0)?.size)

        // Small 32 px triangle.
        val smallTri = listOf(
            p(16.0, 0.0), p(25.0, 15.0), p(33.0, 31.0),
            p(16.0, 32.5), p(-1.0, 30.0),
            p(8.0, 14.0), p(15.0, 2.5),
        )
        assertEquals("Small 32px triangle should snap", 4, ShapeInk.recognize(smallTri, 18.0)?.size)

        // Small 24 px short line with slight hand wobble.
        val smallLine = listOf(p(0.0, 0.0), p(6.0, 1.2), p(12.0, -1.0), p(18.0, 1.1), p(24.0, 0.0))
        assertEquals("Small 24px line should snap", 2, ShapeInk.recognize(smallLine, 18.0)?.size)

        // Tilted 35-degree isometric ellipse (e.g. product-sketch wheel/cylinder).
        val tilt = Math.toRadians(35.0)
        val ct = cos(tilt); val st = sin(tilt)
        val tiltedEllipse = List(36) { i ->
            val a = 2 * PI * i / 36.0
            val u = 70.0 * cos(a); val v = 28.0 * sin(a)
            p(300.0 + u * ct - v * st, 300.0 + u * st + v * ct)
        }
        assertEquals("Tilted 35deg ellipse should snap", 49, ShapeInk.recognize(tiltedEllipse, 18.0)?.size)

        // Negative checks: tiny 8 px dot and S-curve must NOT snap.
        val tinyDot = List(12) { i ->
            val a = 2 * PI * i / 12.0
            p(50.0 + 4.0 * cos(a), 50.0 + 4.0 * sin(a))
        }
        assertNull("Tiny dot must not snap", ShapeInk.recognize(tinyDot, 18.0))
        val sCurve = List(20) { i -> p(i * 6.0, 25.0 * sin(i * PI / 6.0)) }
        assertNull("S-curve must not snap", ShapeInk.recognize(sCurve, 18.0))
    }
}
