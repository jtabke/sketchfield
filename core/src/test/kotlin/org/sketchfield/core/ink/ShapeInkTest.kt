package org.sketchfield.core.ink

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
}
