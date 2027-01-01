package org.sketchfield.v2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.sketchfield.v2.canvas.Camera
import org.sketchfield.v2.document.Layer
import org.sketchfield.v2.document.SceneDocument
import org.sketchfield.v2.document.StrokeObject
import org.sketchfield.v2.document.WorldBounds
import org.sketchfield.v2.ink.InputPoint
import org.sketchfield.v2.ink.LineStyle
import org.sketchfield.v2.ink.PackedSamples
import org.sketchfield.v2.ink.PaletteColor
import org.sketchfield.v2.ink.PressureFeel
import org.sketchfield.v2.ink.ProductBrush
import org.sketchfield.v2.ink.StylusCalibration
import org.sketchfield.v2.tools.EraserStyle
import org.sketchfield.v2.tools.EraserTool
import org.sketchfield.v2.tools.FreehandTool
import org.sketchfield.v2.tools.ShapeKind
import org.sketchfield.v2.tools.StylusToolController
import org.sketchfield.v2.tools.StylusToolMode
import org.sketchfield.v2.tools.SymmetryGuide
import org.sketchfield.v2.tools.ToolState

class V2CoreEngineTest {

    @Test fun wacomEmrCalibrationMapsComfortableRangeAndPreservesEndpoints() {
        for (feel in PressureFeel.entries) {
            assertEquals(0f, feel.calibrate(0f), 1e-5f)
            assertEquals(1f, feel.calibrate(1f), 1e-5f)
            // Soft feather touch stays clearly above zero (no low-end cutout), and heavy press
            // keeps growing smoothly all the way to 1.0 (no top-end flat clip).
            assertTrue(feel.calibrate(0.02f) > 0.03f)
            assertTrue(feel.calibrate(0.75f) < 0.96f)
            assertTrue(feel.calibrate(0.90f) > feel.calibrate(0.75f))
        }
        assertTrue(PressureFeel.SOFT.calibrate(0.18f) > PressureFeel.BALANCED.calibrate(0.18f))
        assertTrue(PressureFeel.BALANCED.calibrate(0.18f) > PressureFeel.FIRM.calibrate(0.18f))
        assertTrue(PressureFeel.BALANCED.calibrate(0.18f) in 0.44f..0.56f)
        assertTrue(PressureFeel.BALANCED.calibrate(0.55f) in 0.78f..0.88f)

        // Fit custom StylusProfile from a light-handed user's single sweep (0.01..0.50).
        val sweep = FloatArray(40) { i -> 0.01f + (i / 39f) * 0.49f }
        val fitted = org.sketchfield.v2.ink.StylusProfile.fitFromSamples(sweep)
        assertNotNull(fitted)
        assertTrue(fitted!!.midForce in 0.20f..0.30f)
        assertTrue(fitted.maxForce in 0.44f..0.52f)
        assertTrue(PressureFeel.BALANCED.calibrate(0.25f, fitted) > 0.55f)
        assertTrue(PressureFeel.BALANCED.calibrate(0.95f, fitted) > PressureFeel.BALANCED.calibrate(0.50f, fitted))
    }

    @Test fun pencilTiltBroadensWidthAndSoftensAlpha() {
        val upright = ProductBrush.PENCIL.widthAt(0.5f, scale = 1f, tiltRad = 0.1f)
        val angled = ProductBrush.PENCIL.widthAt(0.5f, scale = 1f, tiltRad = 1.0f)
        assertTrue("Expected angled pencil ($angled) > upright ($upright)", angled > upright * 1.6f)
        assertTrue(StylusCalibration.pencilAlpha(0.5f, 1.0f) < StylusCalibration.pencilAlpha(0.5f, 0.0f))
        // Marker (multi-pass GPU MULTIPLY wash) and White never claim BOOX raw ink; opaque dark brushes do.
        assertFalse(ProductBrush.MARKER.supportsHardwareRawInk(PaletteColor.GRAY_LIGHT))
        assertFalse(ProductBrush.MARKER.supportsHardwareRawInk(PaletteColor.WHITE))
        assertFalse(ProductBrush.BRUSH.supportsHardwareRawInk(PaletteColor.WHITE))
        assertFalse(ProductBrush.CHISEL.supportsHardwareRawInk(PaletteColor.WHITE))
        assertTrue(ProductBrush.CONTOUR.supportsHardwareRawInk(PaletteColor.BLACK))
        assertTrue(ProductBrush.CHISEL.supportsHardwareRawInk(PaletteColor.BLACK))

        // Wire IDs remain stable across saved notebooks, and CHISEL decodes from wire 5.
        assertEquals(ProductBrush.PENCIL, ProductBrush.decode(0))
        assertEquals(ProductBrush.FINELINER, ProductBrush.decode(1))
        assertEquals(ProductBrush.CONTOUR, ProductBrush.decode(2))
        assertEquals(ProductBrush.MARKER, ProductBrush.decode(3))
        assertEquals(ProductBrush.BRUSH, ProductBrush.decode(4))
        assertEquals(ProductBrush.CHISEL, ProductBrush.decode(5))
        assertEquals(
            listOf(
                ProductBrush.PENCIL,
                ProductBrush.FINELINER,
                ProductBrush.CONTOUR,
                ProductBrush.CHISEL,
                ProductBrush.BRUSH,
                ProductBrush.MARKER,
            ),
            ProductBrush.entries,
        )
    }

    @Test fun packedSamplesRoundTripPreservesCoordinatesPressureAndTilt() {
        val pts = listOf(
            InputPoint(-1e8 + 0.25, 1e8 - 0.5, 100L, 0.12f, 0.0f),
            InputPoint(-1e8 + 12.75, 1e8 + 4.25, 104L, 0.64f, 0.85f),
            InputPoint(-1e8 + 25.0, 1e8 + 10.0, 108L, 1.0f, 1.25f),
        )
        val encoded = PackedSamples.from(pts).encode()
        val decoded = PackedSamples.decode(encoded)
        assertEquals(3, decoded.size)
        for (i in pts.indices) {
            assertEquals(pts[i].x, decoded.x(i), 1e-12)
            assertEquals(pts[i].y, decoded.y(i), 1e-12)
            assertEquals(pts[i].timeMs, decoded.timeMs(i))
            assertEquals(pts[i].pressure, decoded.pressure(i), 1e-4f)
            assertEquals(pts[i].tiltRad, decoded.tiltRad(i), 1e-4f)
        }
    }

    @Test fun unifiedSceneDocumentHandlesLayersClearDuplicateMergeAndUndoRedo() {
        val doc = SceneDocument()
        val s1 = doc.addStroke(
            ProductBrush.CONTOUR, PaletteColor.BLACK, 1f,
            PackedSamples.from(listOf(InputPoint(0.0, 0.0, 1L, 0.5f), InputPoint(40.0, 0.0, 2L, 0.6f))),
        )
        assertNotNull(s1)
        assertEquals(1, doc.objects.size)

        val l2 = doc.addLayer("Shading")
        assertNotNull(l2)
        val s2 = doc.addStroke(
            ProductBrush.MARKER, PaletteColor.GRAY_LIGHT, 1f,
            PackedSamples.from(listOf(InputPoint(5.0, 5.0, 3L, 0.5f), InputPoint(30.0, 5.0, 4L, 0.5f))),
        )
        assertNotNull(s2)
        assertEquals(2, doc.objects.size)

        assertTrue(doc.clearLayer(l2!!.id))
        assertEquals(1, doc.objects.size)
        assertTrue(doc.undo())
        assertEquals(2, doc.objects.size)

        val dup = doc.duplicateLayer(l2.id)
        assertNotNull(dup)
        assertEquals(3, doc.layers.size)
        assertEquals(3, doc.objects.size)

        assertTrue(doc.mergeLayerDown(dup!!.id))
        assertEquals(2, doc.layers.size)
        assertEquals(3, doc.objects.size)

        assertTrue(doc.setLayerOpacity(l2.id, 0.5f))
        assertEquals(0.5f, doc.activeLayer.opacity, 1e-4f)
    }

    @Test fun infiniteCameraPreservesPrecisionAndFitsBounds() {
        val cam = Camera(left = 100_000.0, top = -50_000.0, scale = 1.0, angleRad = Math.toRadians(30.0))
        val wx = 100_250.5; val wy = -49_820.25
        val sx = cam.screenX(wx, wy).toDouble()
        val sy = cam.screenY(wx, wy).toDouble()
        assertEquals(wx, cam.worldX(sx, sy), 1e-3)
        assertEquals(wy, cam.worldY(sx, sy), 1e-3)
        val target = WorldBounds(100_100.0, -49_900.0, 100_400.0, -49_600.0)
        cam.fitBounds(target, 1024, 512)
        val vis = cam.visibleWorldBounds(1024, 512)
        assertTrue(vis.left <= target.left && vis.right >= target.right)
        assertTrue(vis.top <= target.top && vis.bottom >= target.bottom)
    }

    @Test fun freehandAndEraserToolsCommitAndEraseCleanly() {
        val doc = SceneDocument()
        val cam = Camera()
        val state = ToolState(brush = ProductBrush.PENCIL, color = PaletteColor.GRAY_DARK, smoothing = 0.2f)
        val draw = FreehandTool()
        assertNotNull(draw.onDown(InputPoint(10.0, 10.0, 1L, 0.4f, 0.6f), state, cam, doc))
        draw.onMove(InputPoint(50.0, 10.0, 5L, 0.5f, 0.7f), state, cam, doc)
        draw.onMove(InputPoint(90.0, 10.0, 9L, 0.6f, 0.8f), state, cam, doc)
        assertNotNull(draw.onUp(InputPoint(120.0, 10.0, 13L, 0.4f, 0.6f), state, cam, doc))
        assertEquals(1, doc.objects.size)

        val eraser = EraserTool()
        eraser.onDown(InputPoint(50.0, 0.0, 20L, 0.5f), state.copy(eraserMode = true), cam, doc)
        eraser.onMove(InputPoint(50.0, 20.0, 25L, 0.5f), state.copy(eraserMode = true), cam, doc)
        assertNotNull(eraser.onUp(InputPoint(50.0, 25.0, 30L, 0.5f), state.copy(eraserMode = true), cam, doc))
        assertEquals(0, doc.objects.size)
        assertTrue(doc.undo())
        assertEquals(1, doc.objects.size)
    }

    @Test fun symmetryRulerShapesLassoTransformAndSvgExportWorkEndToEnd() {
        val doc = SceneDocument()
        val sym = org.sketchfield.v2.tools.SymmetryGuide().apply {
            mode = org.sketchfield.v2.tools.SymmetryGuide.Mode.VERTICAL
            axisX = 100.0
        }
        val shapePts = org.sketchfield.v2.tools.ShapeGenerator.build(
            org.sketchfield.v2.tools.ShapeKind.ELLIPSE,
            InputPoint(20.0, 20.0, 1L, 0.5f),
            InputPoint(80.0, 60.0, 2L, 0.5f),
            angleSnap = false,
        )
        val mirrored = sym.mirrorBatches(PackedSamples.from(shapePts))
        assertEquals(2, mirrored.size)
        val batch = doc.addStrokeBatch(ProductBrush.CONTOUR, PaletteColor.BLACK, 1f, mirrored)
        assertEquals(2, batch.size)

        val picked = org.sketchfield.v2.tools.LassoSelector.select(
            doc,
            listOf(
                InputPoint(0.0, 0.0, 1L, 0.5f), InputPoint(95.0, 0.0, 2L, 0.5f),
                InputPoint(95.0, 95.0, 3L, 0.5f), InputPoint(0.0, 95.0, 4L, 0.5f),
            ),
            tapTolerance = 8.0,
        )
        assertEquals(setOf(batch[0].id), picked)
        assertTrue(doc.transformObjects(picked, dx = 10.0, dy = 5.0, pivotX = 50.0, pivotY = 40.0, scale = 1.1, angleRad = 0.0))
        assertTrue(doc.recolorObjects(picked, PaletteColor.BLUE))
        assertNotNull(doc.addText(10.0, 10.0, "Chamfer R3", 20f, PaletteColor.BLACK))

        val svg = java.io.StringWriter().also {
            org.sketchfield.v2.export.V2SvgExport.write(doc.snapshot(), org.sketchfield.v2.canvas.PaperTone.WHITE, it)
        }.toString()
        val blueHex = String.format("#%06x", PaletteColor.BLUE.rgb)
        assertTrue(svg.contains("<svg") && svg.contains("Chamfer R3") && svg.contains(blueHex))
    }

    @Test fun dashedAndDottedLineStylesGenerateBoundedAtomicStrokes() {
        val a = InputPoint(0.0, 0.0, 1L, 0.6f)
        val b = InputPoint(200.0, 0.0, 2L, 0.6f)

        val solid = org.sketchfield.v2.tools.ShapeGenerator.buildStrokes(
            org.sketchfield.v2.tools.ShapeKind.LINE, a, b, angleSnap = false,
            lineStyle = org.sketchfield.v2.tools.LineStyle.SOLID, strokeWidthWorld = 4.0,
        )
        assertEquals(1, solid.size)
        assertEquals(2, solid[0].size)

        val dashed = org.sketchfield.v2.tools.ShapeGenerator.buildStrokes(
            org.sketchfield.v2.tools.ShapeKind.LINE, a, b, angleSnap = false,
            lineStyle = org.sketchfield.v2.tools.LineStyle.DASHED, strokeWidthWorld = 4.0,
        )
        assertTrue("Expected multiple dash segments, got ${dashed.size}", dashed.size in 4..12)
        assertTrue(dashed.all { it.size >= 2 })

        val dotted = org.sketchfield.v2.tools.ShapeGenerator.buildStrokes(
            org.sketchfield.v2.tools.ShapeKind.LINE, a, b, angleSnap = false,
            lineStyle = org.sketchfield.v2.tools.LineStyle.DOTTED, strokeWidthWorld = 4.0,
        )
        assertTrue("Expected multiple dot points, got ${dotted.size}", dotted.size in 10..25)
        assertTrue(dotted.all { it.size == 1 })

        // Arrow keeps arrowhead solid (3 points) while shaft is dashed.
        val dashedArrow = org.sketchfield.v2.tools.ShapeGenerator.buildStrokes(
            org.sketchfield.v2.tools.ShapeKind.ARROW, a, b, angleSnap = false,
            lineStyle = org.sketchfield.v2.tools.LineStyle.DASHED, strokeWidthWorld = 4.0,
        )
        assertTrue(dashedArrow.size >= 5)
        assertEquals(3, dashedArrow.last().size)

        // Giant zoomed-out line is capped safely so it never explodes object counts.
        val huge = org.sketchfield.v2.tools.ShapeGenerator.buildStrokes(
            org.sketchfield.v2.tools.ShapeKind.LINE,
            InputPoint(0.0, 0.0, 1L, 0.6f),
            InputPoint(100_000.0, 0.0, 2L, 0.6f),
            angleSnap = false,
            lineStyle = org.sketchfield.v2.tools.LineStyle.DOTTED,
            strokeWidthWorld = 4.0,
        )
        assertTrue("Segment count should be bounded, got ${huge.size}", huge.size <= 185)

        // Atomic commit + single-step undo in SceneDocument.
        val doc = SceneDocument()
        val batch = doc.addStrokeBatch(
            ProductBrush.FINELINER, PaletteColor.BLACK, 1f,
            dashed.map { PackedSamples.from(it) },
        )
        assertEquals(dashed.size, batch.size)
        assertEquals(dashed.size, doc.objects.size)
        assertTrue(doc.undo())
        assertEquals(0, doc.objects.size)
    }

    @Test fun packedSamplesDecimatedCompressesRulerStrokesAndPreservesCornersAndPressureExtrema() {
        // 200-point collinear ruler stroke with linear pressure compresses to 2 exact endpoints.
        val rulerPts = (0 until 200).map { i ->
            val t = i / 199.0
            InputPoint(10.0 + 400.0 * t, 20.0 + 100.0 * t, 1000L + i * 4L, 0.2f + 0.5f * t.toFloat(), 0.3f)
        }
        val ruler = PackedSamples.from(rulerPts)
        val rulerDec = ruler.decimated(posEpsWorld = 0.35, checkPressure = true, checkTilt = true)
        assertEquals(2, rulerDec.size)
        assertEquals(10.0, rulerDec.x(0), 1e-12)
        assertEquals(20.0, rulerDec.y(0), 1e-12)
        assertEquals(1000L, rulerDec.timeMs(0))
        assertEquals(410.0, rulerDec.x(1), 1e-12)
        assertEquals(120.0, rulerDec.y(1), 1e-12)
        assertEquals(1000L + 199 * 4L, rulerDec.timeMs(1))

        // Sharp 90-degree corner with 100 points per leg compresses to the 3 defining vertices.
        val cornerPts = ArrayList<InputPoint>(199)
        for (i in 0..99) {
            cornerPts.add(InputPoint(i * 2.0, 0.0, i * 4L, 0.5f, 0f))
        }
        for (i in 1..99) {
            cornerPts.add(InputPoint(198.0, i * 2.0, (99 + i) * 4L, 0.5f, 0f))
        }
        val cornerDec = PackedSamples.from(cornerPts).decimated(posEpsWorld = 0.35, checkPressure = true)
        assertEquals(3, cornerDec.size)
        assertEquals(0.0, cornerDec.x(0), 1e-12)
        assertEquals(0.0, cornerDec.y(0), 1e-12)
        assertEquals(198.0, cornerDec.x(1), 1e-12)
        assertEquals(0.0, cornerDec.y(1), 1e-12)
        assertEquals(198.0, cornerDec.x(2), 1e-12)
        assertEquals(198.0, cornerDec.y(2), 1e-12)

        // Collinear stroke with a sharp pressure peak in the middle preserves the peak when checkPressure=true,
        // and collapses to 2 endpoints when checkPressure=false.
        val pressPts = (0..100).map { i ->
            val p = if (i <= 50) 0.1f + 0.8f * (i / 50f) else 0.9f - 0.8f * ((i - 50) / 50f)
            InputPoint(i * 3.0, 0.0, i * 4L, p, 0f)
        }
        val pressSamples = PackedSamples.from(pressPts)
        val withPressure = pressSamples.decimated(posEpsWorld = 0.35, pressureEps = 0.025f, checkPressure = true)
        assertEquals(3, withPressure.size)
        assertEquals(150.0, withPressure.x(1), 1e-12)
        assertEquals(0.9f, withPressure.pressure(1), 1e-5f)
        assertEquals(200L, withPressure.timeMs(1))
        val withoutPressure = pressSamples.decimated(posEpsWorld = 0.35, checkPressure = false)
        assertEquals(2, withoutPressure.size)

        // Collinear stroke with a tilt spike preserves tilt when checkTilt=true.
        val tiltPts = (0..40).map { i ->
            val tilt = if (i <= 20) 0.1f + 0.9f * (i / 20f) else 1.0f - 0.9f * ((i - 20) / 20f)
            InputPoint(i * 5.0, 0.0, i * 4L, 0.5f, tilt)
        }
        val tiltSamples = PackedSamples.from(tiltPts)
        val withTilt = tiltSamples.decimated(posEpsWorld = 0.35, tiltEpsRad = 0.06f, checkPressure = false, checkTilt = true)
        assertEquals(3, withTilt.size)
        assertEquals(1.0f, withTilt.tiltRad(1), 1e-5f)

        // No-allocation fast path when all points are kept or size <= 2.
        assertTrue(withPressure.decimated(posEpsWorld = 0.35, checkPressure = true) === withPressure)
        assertTrue(rulerDec.decimated(posEpsWorld = 0.35) === rulerDec)
    }

    @Test fun unifiedLineStyleCommitsErasesSplitsAndExportsSvg() {
        val cam = Camera()
        val sym = SymmetryGuide()
        val baseState = ToolState(brush = ProductBrush.FINELINER, color = PaletteColor.BLACK, eraserRadiusPx = 12f)

        for (style in listOf(LineStyle.DASHED, LineStyle.DOTTED)) {
            val doc = SceneDocument()
            val controller = StylusToolController()
            val start = InputPoint(0.0, 50.0, 1L, 0.6f)
            val end = InputPoint(200.0, 50.0, 10L, 0.6f)

            controller.onDown(
                pointerId = 1, sx = 0f, sy = 50f, wx = 0.0, wy = 50.0,
                isStylus = true, isEraser = false, mode = StylusToolMode.SHAPE,
                shapeRecognition = false, toolState = baseState, camera = cam,
                document = doc, symmetry = sym,
            ) { start }
            controller.onMoveShape(end)
            val effect = controller.onUp(
                liftedPointerId = 1, shapeKind = ShapeKind.LINE, angleSnap = false,
                shapeRecognition = false, toolState = baseState, camera = cam,
                document = doc, symmetry = sym, lineStyle = style,
            ) { end }

            assertTrue(effect.documentMutated)
            assertEquals("Expected 1 unified StrokeObject for $style LINE", 1, doc.objects.size)
            val committed = doc.objects[0] as StrokeObject
            assertEquals(style, committed.lineStyle)

            // SVG export emits stroke-dasharray matching the unified lineStyle.
            val svg = java.io.StringWriter().also {
                org.sketchfield.v2.export.V2SvgExport.write(doc.snapshot(), org.sketchfield.v2.canvas.PaperTone.WHITE, it)
            }.toString()
            assertTrue("Expected stroke-dasharray in SVG for $style: $svg", svg.contains("stroke-dasharray=\""))
            if (style == LineStyle.DOTTED) {
                assertTrue("Expected dotted dasharray prefix in SVG: $svg", svg.contains("stroke-dasharray=\"0.1 "))
            }

            // Whole-stroke eraser deletes the entire dashed/dotted line in 1 tap.
            val strokeEraser = EraserTool()
            val strokeEraseState = baseState.copy(eraserMode = true, eraserStyle = EraserStyle.STROKE)
            strokeEraser.onDown(InputPoint(100.0, 50.0, 20L, 0.5f), strokeEraseState, cam, doc)
            strokeEraser.onUp(InputPoint(100.0, 50.0, 21L, 0.5f), strokeEraseState, cam, doc)
            assertEquals("Expected 1-tap erase for $style LINE", 0, doc.objects.size)

            // Undo restores the unified stroke with its lineStyle intact.
            assertTrue(doc.undo())
            assertEquals(1, doc.objects.size)
            assertEquals(style, (doc.objects[0] as StrokeObject).lineStyle)

            // Partial eraser splits the stroke into 2 surviving segments, both preserving lineStyle.
            val partialEraser = EraserTool()
            val partialEraseState = baseState.copy(eraserMode = true, eraserStyle = EraserStyle.PARTIAL)
            partialEraser.onDown(InputPoint(100.0, 50.0, 30L, 0.5f), partialEraseState, cam, doc)
            partialEraser.onUp(InputPoint(100.0, 50.0, 31L, 0.5f), partialEraseState, cam, doc)
            assertEquals("Expected 2 surviving split pieces for $style LINE", 2, doc.objects.size)
            assertTrue(doc.objects.all { (it as StrokeObject).lineStyle == style })
        }

        // Dashed ARROW commits shaft (DASHED) + arrowhead (SOLID) in one atomic batch.
        val arrowDoc = SceneDocument()
        val arrowController = StylusToolController()
        val a0 = InputPoint(0.0, 0.0, 1L, 0.6f)
        val a1 = InputPoint(200.0, 0.0, 10L, 0.6f)
        arrowController.onDown(
            pointerId = 2, sx = 0f, sy = 0f, wx = 0.0, wy = 0.0,
            isStylus = true, isEraser = false, mode = StylusToolMode.SHAPE,
            shapeRecognition = false, toolState = baseState, camera = cam,
            document = arrowDoc, symmetry = sym,
        ) { a0 }
        arrowController.onMoveShape(a1)
        arrowController.onUp(
            liftedPointerId = 2, shapeKind = ShapeKind.ARROW, angleSnap = false,
            shapeRecognition = false, toolState = baseState, camera = cam,
            document = arrowDoc, symmetry = sym, lineStyle = LineStyle.DASHED,
        ) { a1 }
        assertEquals(2, arrowDoc.objects.size)
        assertEquals(LineStyle.DASHED, (arrowDoc.objects[0] as StrokeObject).lineStyle)
        assertEquals(LineStyle.SOLID, (arrowDoc.objects[1] as StrokeObject).lineStyle)
        assertTrue(arrowDoc.undo())
        assertEquals(0, arrowDoc.objects.size)
    }
}
