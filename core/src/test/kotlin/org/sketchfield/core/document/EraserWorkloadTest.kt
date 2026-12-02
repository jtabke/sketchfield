package org.sketchfield.core.document

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.sketchfield.core.geometry.eraserSweepHitsSegment
import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.ink.StrokeSample
import org.sketchfield.fixtures.populateReplayScene
import java.util.Locale
import kotlin.math.ceil

private const val RADIUS = 8.0 // EditorSheet at 1 world unit/px.

private data class Sweep(val x0: Double, val y0: Double, val x1: Double, val y1: Double) {
    /** Oracle: test every stroke with its actual brush widths. No bounds or preview state. */
    fun fullHits(document: StrokeDocument): List<Long> {
        fun hit(stroke: Stroke): Boolean {
            fun overlaps(a: StrokeSample, b: StrokeSample, width: Float) = eraserSweepHitsSegment(
                x0, y0, x1, y1, RADIUS, a.x, a.y, b.x, b.y, width * 0.5,
            )
            BasicPen.replay(stroke.samples, dot = { p, w -> if (overlaps(p, p, w)) return true },
                segment = { a, b, w -> if (overlaps(a, b, w)) return true })
            return false
        }
        return (0 until document.strokeCount).map(document::get).filter(::hit).map { it.id }
    }
}

private data class Pass(val name: String, val x: Double, val expected: List<Long> = emptyList()) {
    val sweep = Sweep(x, 320.0, x, 24.0) // Two positions, both clear of ink. Cross the rows in reverse order.
}

private data class Visits(var dots: Int = 0, var segments: Int = 0, var offscreenSegments: Int = 0) {
    fun record(a: StrokeSample, b: StrokeSample) {
        // W1/W2 have 64 distinct samples/stroke. Only the initial dot repeats its endpoint.
        if (a === b) dots++ else {
            segments++
            if (a.x >= 512.0) offscreenSegments++ // Fixture strokes are wholly inside or wholly outside.
        }
    }
}

private class Scene(val size: Int) {
    val document = StrokeDocument()
    val eraser = StrokeEraser(document, RADIUS)
    init { populateReplayScene(document, size) }

    fun audit(pass: Pass): Visits {
        val s = pass.sweep
        assertEquals(emptyList<Long>(), Sweep(s.x0, s.y0, s.x0, s.y0).fullHits(document))
        assertEquals(emptyList<Long>(), Sweep(s.x1, s.y1, s.x1, s.y1).fullHits(document))
        val exact = s.fullHits(document)
        assertEquals(pass.expected, exact)

        val down = Visits()
        val move = Visits()
        assertFalse(eraser.moveTo(s.x0, s.y0, down::record))
        assertEquals(Visits(), down)
        assertEquals(exact.isNotEmpty(), eraser.moveTo(s.x1, s.y1, move::record))
        fun order() = (0 until document.strokeCount).map(document::get)
        val before = order()
        val selected = before.filter(eraser::hides).map { it.id }
        assertEquals(exact, selected)
        assertEquals(exact.isNotEmpty(), eraser.commit())
        if (exact.isNotEmpty()) {
            assertEquals(before.filterNot { it.id in exact }, order())
            document.undo()
            assertEquals(before, order()) // The same objects and painter order, with one Undo.
        }
        println("${pass.name} W=$size DOWN=$down MOVE=$move selected=$selected")
        return move
    }

    fun timeMove(pass: Pass): Long {
        val s = pass.sweep
        assertFalse(eraser.moveTo(s.x0, s.y0))
        val start = System.nanoTime()
        val hit = eraser.moveTo(s.x1, s.y1) // The normal overload. No counters, commit or draw.
        val elapsed = System.nanoTime() - start
        assertEquals(pass.expected.isNotEmpty(), hit)
        eraser.cancel()
        return elapsed
    }
}

class EraserWorkloadTest {
    @Test fun sparseMovesAtMatchedVisibleInk() {
        val scenes = listOf(Scene(1000), Scene(10000))
        val passes = listOf(Pass("cross", 202.0, (191L..991L step 100).toList()), Pass("near", 214.75), Pass("away", 384.0))
        for (pass in passes) {
            val work = scenes.map { it.audit(pass) }
            assertEquals("Off-screen growth changed exact work", work[0], work[1])
            assertEquals(0, work[0].offscreenSegments)

            val warmups = 12
            val runs = 30
            val times = Array(scenes.size) { LongArray(runs) }
            repeat(warmups + runs) { i ->
                for (j in scenes.indices) {
                    val k = (i + j) % scenes.size // Alternate which size goes first.
                    val ns = scenes[k].timeMove(pass)
                    if (i >= warmups) times[k][i - warmups] = ns
                }
            }
            scenes.forEachIndexed { k, scene ->
                times[k].sort()
                fun ms(q: Double) = times[k][ceil(runs * q).toInt() - 1] / 1e6
                println(String.format(Locale.ROOT, "%s W=%d MOVE host elapsed ms p50/p95=%.3f/%.3f",
                    pass.name, scene.size, ms(0.5), ms(0.95)))
            }
        }
    }

    @Test fun splittingTheTwoRadiiMustNotRejectARoundedTangency() {
        fun compare(dotX: Double, halfLength: Double) {
            val doc = StrokeDocument()
            val stroke = doc.addStroke(listOf(StrokeSample(dotX, 0.0, 0, 1f)))
            val s = Sweep(-8.0, -halfLength, -8.0, halfLength)
            assertEquals(listOf(stroke.id), s.fullHits(doc))
            val eraser = StrokeEraser(doc, RADIUS)
            assertFalse(eraser.moveTo(s.x0, s.y0))
            eraser.moveTo(s.x1, s.y1)
            assertTrue(eraser.hides(stroke))
        }
        // ink.left > eraser.right = 0, but the local difference rounds to the combined reach.
        compare(Math.nextUp(3.0), 20.0)
        // The squared cross-product comparison can also round to equality in the sweep interior.
        compare(3.0 + 5 * Math.ulp(3.0), 0.265)
    }

    @Test fun tangenciesAndLongCrossingsMatchFullSweepAtFarOrigins() {
        for (origin in listOf(0.0, -1e9, 1e9)) {
            val document = StrokeDocument()
            fun p(x: Double, y: Double, pressure: Float = 1f) = StrokeSample(origin + x, -origin + y, 0, pressure)
            fun ink(vararg points: StrokeSample) = document.addStroke(points.asList())
            ink(p(60.0, -10000.0), p(60.0, 10000.0)) // Cross far from either ink endpoint.
            ink(p(30.0, 11.0)) // Dot tangent on the side.
            ink(p(-20.0, 11.0 + 1.0 / 1024)) // Just outside.
            ink(p(15.0, -10.0, 0f)) // Inside the maximum-width bounds, outside the actual thin ink.
            ink(p(0.0, -11.0, 0f), p(-45.0, -35.0, 1.5f)) // Only the thick arriving cap touches.
            ink(p(-131.0, 0.0)) // Tangent at the round end of the sweep.
            fun compare(from: Double, to: Double, expected: List<Long>) {
                val s = Sweep(origin + from, -origin, origin + to, -origin)
                assertEquals(expected, s.fullHits(document))
                val eraser = StrokeEraser(document, RADIUS)
                eraser.moveTo(s.x0, s.y0)
                eraser.moveTo(s.x1, s.y1)
                val selected = (0 until document.strokeCount).map(document::get).filter(eraser::hides)
                assertEquals(expected, selected.map { it.id })
            }
            compare(120.0, -120.0, listOf(1L, 2L, 5L, 6L))
            compare(-120.0, -120.0, listOf(6L)) // A stationary eraser still has a radius.
        }
    }
}
