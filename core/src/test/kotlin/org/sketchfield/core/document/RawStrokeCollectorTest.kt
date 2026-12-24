package org.sketchfield.prototype.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.sketchfield.core.canvas.Viewport
import org.sketchfield.core.ink.InkColor
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.PressureCurve

class RawStrokeCollectorTest {
    @Test fun freezesRotatedViewportAndBrushAcrossMidStrokeChanges() {
        val camera = Viewport(100.0, 200.0, 2.0, Math.PI / 2)
        var currentBrush = RawBrush(PenSize.THICK, InkStyle.HIGHLIGHTER, InkColor.YELLOW)
        val completed = ArrayList<CompletedRawStroke>()
        val collector = RawStrokeCollector(
            camera = camera,
            brushProvider = { currentBrush },
            pressureMax = 4096f,
            inside = { x, y -> x in 0f..500f && y in 0f..500f },
            began = {},
            lifted = { completed.add(it) },
        )
        collector.arm()
        collector.begin(false, RawSample(20f, 10f, 2048f, 10L))
        // Mutating brush mid-stroke must not change the in-flight stroke's metadata.
        currentBrush = RawBrush(PenSize.THIN, InkStyle.PEN, InkColor.BLACK)
        collector.list(false, listOf(RawSample(20f, 10f, 2048f, 10L), RawSample(40f, 10f, 4096f, 20L)))
        collector.end(false, RawSample(40f, 10f, 4096f, 20L))

        val stroke = completed.single()
        assertEquals(RawBrush(PenSize.THICK, InkStyle.HIGHLIGHTER, InkColor.YELLOW), stroke.brush)
        assertNull(stroke.eraserRadius)
        assertTrue(stroke.fromList)
        assertEquals(2, stroke.samples.size)
        // Verify rotated world projection matches camera.worldX/worldY at angle = PI/2.
        assertEquals(camera.worldX(20.0, 10.0), stroke.samples[0].x, 1e-9)
        assertEquals(camera.worldY(10.0, 20.0), stroke.samples[0].y, 1e-9)
        assertEquals(camera.worldX(40.0, 10.0), stroke.samples[1].x, 1e-9)
        assertEquals(camera.worldY(10.0, 40.0), stroke.samples[1].y, 1e-9)
        assertEquals(PressureCurve.LINEAR.shape(0.5f), stroke.samples[0].pressure, 1e-6f)
        assertEquals(PressureCurve.LINEAR.shape(1.0f), stroke.samples[1].pressure, 1e-6f)
    }

    @Test fun preservesStrokeBoundariesAcrossMissedEndAndHardwareEraser() {
        val camera = Viewport(0.0, 0.0, 2.0, 0.0)
        val completed = ArrayList<CompletedRawStroke>()
        val collector = RawStrokeCollector(
            camera = camera,
            brushProvider = { RawBrush(PenSize.MEDIUM, InkStyle.PEN, InkColor.BLACK) },
            pressureMax = 4000f,
            inside = { x, y -> x in 0f..500f && y in 0f..500f },
            began = {},
            lifted = { completed.add(it) },
        )
        collector.arm()
        // Stroke A misses END; Stroke B starts cleanly without joining A's points.
        collector.contactDown()
        collector.begin(false, RawSample(10f, 10f, 2000f, 1L))
        collector.move(false, RawSample(20f, 10f, 2000f, 2L))
        collector.contactUp()
        collector.contactDown()
        collector.begin(false, RawSample(100f, 50f, 2000f, 10L))
        collector.list(false, listOf(RawSample(100f, 50f, 2000f, 10L), RawSample(120f, 50f, 2000f, 11L)))
        collector.contactUp()
        collector.end(false, RawSample(120f, 50f, 2000f, 11L))

        assertEquals(1, completed.size)
        assertEquals(listOf(50.0, 60.0), completed[0].samples.map { it.x })

        // Hardware eraser callback produces scaled world radius (8 / 2.0 = 4.0).
        collector.contactDown()
        collector.begin(true, RawSample(30f, 40f, 1000f, 20L))
        collector.contactUp()
        collector.end(true, RawSample(30f, 40f, 1000f, 20L))
        assertEquals(2, completed.size)
        assertNotNull(completed[1].eraserRadius)
        assertEquals(4.0, completed[1].eraserRadius!!, 1e-9)

        // Late END after retire cannot commit.
        collector.begin(false, RawSample(5f, 5f, 1000f, 30L))
        collector.retire()
        assertFalse(collector.down)
        collector.end(false, RawSample(15f, 15f, 1000f, 31L))
        assertEquals(2, completed.size)
    }

    @Test fun shapesPressureCurveAndFreezesSmoothingAtBegin() {
        val camera = Viewport(0.0, 0.0, 1.0, 0.0)
        var currentBrush = RawBrush(
            size = PenSize.MEDIUM,
            style = InkStyle.BRUSH,
            color = InkColor.BLACK,
            widthScale = 1f,
            pressureCurve = PressureCurve.SOFT,
            smoothing = 0.5f,
        )
        val completed = ArrayList<CompletedRawStroke>()
        val collector = RawStrokeCollector(
            camera = camera,
            brushProvider = { currentBrush },
            pressureMax = 4096f,
            inside = { x, y -> x in 0f..500f && y in 0f..500f },
            began = {},
            lifted = { completed.add(it) },
        )
        collector.arm()
        collector.begin(false, RawSample(10f, 10f, 1024f, 1L))
        currentBrush = RawBrush(PenSize.THIN, InkStyle.PEN, InkColor.RED, 1f, PressureCurve.FIRM, 0f)
        collector.list(false, listOf(
            RawSample(10f, 10f, 1024f, 1L),
            RawSample(30f, 10f, 2048f, 2L),
        ))
        collector.end(false, RawSample(30f, 10f, 2048f, 2L))

        val stroke = completed.single()
        assertEquals(PressureCurve.SOFT, stroke.brush.pressureCurve)
        assertEquals(0.5f, stroke.brush.smoothing, 1e-6f)
        assertEquals(PressureCurve.SOFT.shape(0.25f), stroke.samples[0].pressure, 1e-6f)
        assertEquals(PressureCurve.SOFT.shape(0.5f), stroke.samples[1].pressure, 1e-6f)
    }

    @Test fun coalescesHighRateSubPixelPointsWhileKeepingEndpointsAndPressureRamps() {
        val camera = Viewport(0.0, 0.0, 1.0, 0.0)
        val completed = ArrayList<CompletedRawStroke>()
        val collector = RawStrokeCollector(
            camera = camera,
            brushProvider = { RawBrush(PenSize.MEDIUM, InkStyle.PENCIL, InkColor.BLACK) },
            pressureMax = 4096f,
            inside = { x, y -> x in 0f..500f && y in 0f..500f },
            began = {},
            lifted = { completed.add(it) },
        )
        collector.arm()
        // Simulate 540 Hz sub-pixel jitter (0.15 px steps) plus a real pressure ramp and final endpoint.
        val dense = listOf(
            RawSample(10.00f, 10f, 2048f, 1L),
            RawSample(10.15f, 10f, 2048f, 3L),
            RawSample(10.30f, 10f, 2050f, 5L),
            RawSample(10.45f, 10f, 2050f, 7L),
            RawSample(10.60f, 10f, 2600f, 9L), // meaningful pressure jump -> kept
            RawSample(10.75f, 10f, 2600f, 11L),
            RawSample(12.00f, 10f, 2600f, 13L), // > 0.75 px move -> kept
            RawSample(12.10f, 10f, 2600f, 15L), // final endpoint -> always kept
        )
        collector.begin(false, dense.first())
        collector.list(false, dense)
        collector.end(false, dense.last())

        val pts = completed.single().samples
        assertEquals(4, pts.size)
        assertEquals(10.0, pts.first().x, 1e-6)
        assertEquals(12.1, pts.last().x, 1e-5)
    }
}
