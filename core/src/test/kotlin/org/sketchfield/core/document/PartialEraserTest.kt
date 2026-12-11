package org.sketchfield.core.document

import org.junit.Assert.*
import org.junit.Test
import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.StrokeSample

class PartialEraserTest {
    private fun sample(x: Double, y: Double = 0.0) = StrokeSample(x, y, 0, .5f)

    @Test fun cutsSparseWideInkWithoutConnectingTheGapAndUndoesWholeSweep() {
        val doc = StrokeDocument()
        val original = doc.addStroke(listOf(sample(-50.0), sample(50.0)), PenSize.THICK)
        val dot = doc.addStroke(listOf(sample(0.0, 15.0)))
        val after = doc.addStroke(listOf(sample(40.0, 40.0)))
        val erase = PartialEraser(doc, 8.0)
        assertFalse(erase.moveTo(0.0, -30.0))
        assertTrue(erase.moveTo(0.0, 30.0))
        assertSame(original, doc[0])
        assertNull(erase.preview(dot))
        val clipped = checkNotNull(erase.preview(original))
        assertEquals(setOf(2), clipped.breaks)
        assertEquals(-11.3, clipped.samples[1].x, .001)
        assertEquals(11.3, clipped.samples[2].x, .001)
        var segments = 0
        BasicPen.replay(clipped.samples, clipped.size, clipped.breaks, dot = { _, _ -> },
            segment = { a, b, _ -> assertTrue(a.x * b.x > 0); segments++ })
        assertEquals(2, segments)
        assertTrue(erase.commit())
        assertEquals(4L, doc.revision)
        assertEquals(listOf(original.id, after.id), doc.snapshot().strokes.map { it.id })
        doc.undo()
        assertEquals(listOf(original, dot, after), doc.snapshot().strokes)
        doc.redo()
        assertEquals(listOf(clipped, after), doc.snapshot().strokes)
    }

    @Test fun undoFullyErasedRowIsAnInsertNotASecondDelete() {
        val dot = Stroke(1, listOf(sample(0.0)))
        val doc = StrokeDocument.restoreOrdered(1, 2, listOf(PlacedStroke(0, dot)))
        val effects = ArrayList<StrokeDelta>()
        val erase = PartialEraser(doc, 8.0)
        erase.moveTo(0.0, 0.0)
        assertTrue(doc.recordEdits({ true }, { effects.add(it) }) { erase.commit() })
        assertTrue(doc.recordEdits({ true }, { effects.add(it) }) { it.undo() })
        assertEquals(emptyList<PlacedStroke>(), effects[0].touched)
        assertEquals(listOf(PlacedStroke(0, dot)), effects[0].removed)
        assertTrue(effects[1].inserts)
        assertTrue(effects[1].removed.isEmpty())
        assertEquals(listOf(PlacedStroke(0, dot)), effects[1].touched)
        assertSame(dot, doc[0])
    }

    @Test fun abandoningPreviewDoesNotChangeInkAndLaterSweepsRespectBreaks() {
        val doc = StrokeDocument()
        val original = doc.addStroke(listOf(sample(-50.0), sample(50.0)))
        PartialEraser(doc, 8.0).apply { assertTrue(moveTo(0.0, 0.0)) }
        assertSame(original, doc[0])
        assertEquals(1L, doc.revision)
        PartialEraser(doc, 8.0).apply { moveTo(0.0, 0.0); commit() }
        assertFalse(PartialEraser(doc, 3.0).apply { moveTo(0.0, 0.0) }.commit())
    }

    @Test fun analyticClippedIntervalMatchesNumericalOracleAcrossOrigins() {
        val eraser = PartialEraser(StrokeDocument(), 8.0)
        val rng = kotlin.random.Random(4207)
        fun dist(a: StrokeSample, b: StrokeSample, t: Double, ax: Double, ay: Double, bx: Double, by: Double): Double {
            val ex = bx - ax; val ey = by - ay
            val len = kotlin.math.hypot(ex, ey)
            val x = (a.x - ax) * (1 - t) + (b.x - ax) * t
            val y = (a.y - ay) * (1 - t) + (b.y - ay) * t
            if (len == 0.0) return kotlin.math.hypot(x, y)
            val dx = ex / len; val dy = ey / len
            val proj = (x * dx + y * dy).coerceIn(0.0, len)
            return kotlin.math.hypot(x - proj * dx, y - proj * dy)
        }
        for (origin in listOf(0.0, -1e9, 1e9)) {
            repeat(400) {
                val ax = origin + (rng.nextDouble() - 0.5) * 80.0
                val ay = origin + (rng.nextDouble() - 0.5) * 80.0
                val bx = if (it % 7 == 0) ax else origin + (rng.nextDouble() - 0.5) * 80.0
                val by = if (it % 7 == 0) ay else origin + (rng.nextDouble() - 0.5) * 80.0
                val a = StrokeSample(origin + (rng.nextDouble() - 0.5) * 80.0, origin + (rng.nextDouble() - 0.5) * 80.0, 0, 0.5f)
                val b = if (it % 11 == 0) a else StrokeSample(origin + (rng.nextDouble() - 0.5) * 80.0, origin + (rng.nextDouble() - 0.5) * 80.0, 0, 0.5f)
                val reach = 1.0 + rng.nextDouble() * 15.0
                val interval = eraser.clippedInterval(a, b, ax, ay, bx, by, reach)
                if (interval != null) {
                    val (lo, hi) = interval
                    assertTrue(lo in 0.0..1.0 && hi in lo..1.0)
                    assertTrue(dist(a, b, (lo + hi) * 0.5, ax, ay, bx, by) <= reach + 1e-6)
                    if (lo > 1e-4) assertTrue(dist(a, b, lo - 1e-4, ax, ay, bx, by) >= reach - 1e-6)
                    if (hi < 1.0 - 1e-4) assertTrue(dist(a, b, hi + 1e-4, ax, ay, bx, by) >= reach - 1e-6)
                } else {
                    for (k in 0..20) {
                        assertTrue(dist(a, b, k / 20.0, ax, ay, bx, by) > reach - 1e-6)
                    }
                }
            }
        }
    }
}
