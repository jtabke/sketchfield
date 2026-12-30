package org.sketchfield.v2.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.sketchfield.v2.canvas.Camera
import org.sketchfield.v2.document.SceneDocument
import org.sketchfield.v2.document.StrokeObject
import org.sketchfield.v2.ink.InputPoint
import org.sketchfield.v2.ink.PackedSamples
import org.sketchfield.v2.ink.PaletteColor
import org.sketchfield.v2.ink.ProductBrush

class StrokeSplitterTest {
    private fun horizontalLine(x0: Double, x1: Double, y: Double = 0.0, steps: Int = 10): PackedSamples {
        val pts = (0..steps).map { i ->
            val t = i.toDouble() / steps
            InputPoint(x0 + (x1 - x0) * t, y, i * 10L, 0.2f + 0.6f * t.toFloat(), 0f)
        }
        return PackedSamples.from(pts)
    }

    @Test fun untouchedStrokeReturnsNull() {
        val line = horizontalLine(0.0, 100.0, y = 0.0)
        assertNull(StrokeSplitter.eraseCircle(line, cx = 50.0, cy = 40.0, radius = 10.0))
    }

    @Test fun erasingCenterSplitsStrokeIntoTwoInterpolatedPieces() {
        val line = horizontalLine(0.0, 100.0, y = 0.0, steps = 2)
        val pieces = StrokeSplitter.eraseCircle(line, cx = 50.0, cy = 0.0, radius = 10.0)
        assertNotNull(pieces)
        assertEquals(2, pieces!!.size)
        assertEquals(0.0, pieces[0].x(0), 1e-4)
        assertEquals(40.0, pieces[0].x(pieces[0].size - 1), 1e-4)
        assertEquals(60.0, pieces[1].x(0), 1e-4)
        assertEquals(100.0, pieces[1].x(pieces[1].size - 1), 1e-4)
    }

    @Test fun erasingEndTrimsStrokeToSinglePiece() {
        val line = horizontalLine(0.0, 100.0, y = 0.0)
        val pieces = StrokeSplitter.eraseCircle(line, cx = 100.0, cy = 0.0, radius = 25.0)
        assertNotNull(pieces)
        assertEquals(1, pieces!!.size)
        assertEquals(0.0, pieces[0].x(0), 1e-4)
        assertEquals(75.0, pieces[0].x(pieces[0].size - 1), 1e-4)
    }

    @Test fun erasingWholeStrokeReturnsEmptyList() {
        val line = horizontalLine(0.0, 20.0, y = 0.0)
        val pieces = StrokeSplitter.eraseCircle(line, cx = 10.0, cy = 0.0, radius = 30.0)
        assertNotNull(pieces)
        assertTrue(pieces!!.isEmpty())
    }

    @Test fun partialEraserToolSplitsPreservesZOrderAndSupportsSingleStepUndoAndSymmetry() {
        val doc = SceneDocument()
        val s1 = doc.addStroke(ProductBrush.PENCIL, PaletteColor.BLACK, 1f, horizontalLine(0.0, 200.0, y = 50.0))!!
        val s2 = doc.addStroke(ProductBrush.FINELINER, PaletteColor.RED, 1f, horizontalLine(0.0, 200.0, y = -50.0))!!
        val cam = Camera()
        val sym = SymmetryGuide().apply {
            mode = SymmetryGuide.Mode.HORIZONTAL
            axisX = 100.0
            axisY = 0.0
        }
        val state = ToolState(eraserMode = true, eraserStyle = EraserStyle.PARTIAL, eraserRadiusPx = 15f)
        val eraser = EraserTool()

        // Sweep across y=+50 at x=100; horizontal symmetry mirrors to y=-50 too!
        eraser.onDown(InputPoint(100.0, 50.0, 10L, 0.5f), state, cam, doc, sym)
        assertEquals(2, eraser.pendingRemovedIds.size)
        assertEquals(4, eraser.partialPreviewStrokes.size)
        assertNotNull(eraser.onUp(InputPoint(100.0, 50.0, 20L, 0.5f), state, cam, doc, sym))

        // Both strokes split into 2 pieces each (4 total), preserving exact z-order (black pieces before red pieces)
        assertEquals(4, doc.objects.size)
        val strokes = doc.objects.filterIsInstance<StrokeObject>()
        assertEquals(PaletteColor.BLACK, strokes[0].color)
        assertEquals(PaletteColor.BLACK, strokes[1].color)
        assertEquals(PaletteColor.RED, strokes[2].color)
        assertEquals(PaletteColor.RED, strokes[3].color)

        // Single-step undo restores the original 2 unsplit strokes with their exact IDs
        assertTrue(doc.undo())
        assertEquals(2, doc.objects.size)
        assertEquals(s1.id, doc.objects[0].id)
        assertEquals(s2.id, doc.objects[1].id)
    }

    @Test fun multipleGapsInSingleSweepSplitsStrokeIntoThreePieces() {
        val doc = SceneDocument()
        doc.addStroke(ProductBrush.FINELINER, PaletteColor.BLACK, 1f, horizontalLine(0.0, 300.0, y = 0.0, steps = 30))!!
        val cam = Camera()
        val state = ToolState(eraserMode = true, eraserStyle = EraserStyle.PARTIAL, eraserRadiusPx = 15f)
        val eraser = EraserTool()

        // Sweep across x=80, then lift around y=40, then sweep across x=220 in ONE continuous gesture
        eraser.onDown(InputPoint(80.0, 0.0, 10L, 0.5f), state, cam, doc, symmetry = null)
        eraser.onMove(InputPoint(80.0, 50.0, 20L, 0.5f), state, cam, doc, symmetry = null)
        eraser.onMove(InputPoint(220.0, 50.0, 30L, 0.5f), state, cam, doc, symmetry = null)
        eraser.onMove(InputPoint(220.0, 0.0, 40L, 0.5f), state, cam, doc, symmetry = null)
        assertEquals(3, eraser.partialPreviewStrokes.size)
        assertNotNull(eraser.onUp(InputPoint(220.0, -20.0, 50L, 0.5f), state, cam, doc, symmetry = null))

        assertEquals(3, doc.objects.size)
        val pieces = doc.objects.filterIsInstance<StrokeObject>()
        assertEquals(0.0, pieces[0].samples.x(0), 1e-3)
        assertEquals(65.0, pieces[0].samples.x(pieces[0].samples.size - 1), 1.0)
        assertEquals(95.0, pieces[1].samples.x(0), 1.0)
        assertEquals(205.0, pieces[1].samples.x(pieces[1].samples.size - 1), 1.0)
        assertEquals(235.0, pieces[2].samples.x(0), 1.0)
        assertEquals(300.0, pieces[2].samples.x(pieces[2].samples.size - 1), 1e-3)
    }

    @Test fun eraserCancelRestoresStateWithoutMutatingDocument() {
        val doc = SceneDocument()
        val s1 = doc.addStroke(ProductBrush.PENCIL, PaletteColor.BLACK, 1f, horizontalLine(0.0, 200.0, y = 0.0))!!
        val revBefore = doc.revision
        val cam = Camera()
        val state = ToolState(eraserMode = true, eraserStyle = EraserStyle.PARTIAL, eraserRadiusPx = 15f)
        val eraser = EraserTool()

        eraser.onDown(InputPoint(100.0, 0.0, 10L, 0.5f), state, cam, doc, symmetry = null)
        assertEquals(1, eraser.pendingRemovedIds.size)
        assertEquals(2, eraser.partialPreviewStrokes.size)
        eraser.onCancel()

        assertEquals(EraserTool.State.Idle, eraser.state)
        assertTrue(eraser.pendingRemovedIds.isEmpty())
        assertTrue(eraser.partialPreviewStrokes.isEmpty())
        assertEquals(revBefore, doc.revision)
        assertEquals(1, doc.objects.size)
        assertEquals(s1.id, doc.objects[0].id)
    }

    @Test fun lockedLayerStrokesAreImmuneToPartialErasing() {
        val doc = SceneDocument()
        val lid = doc.activeLayerId
        val s1 = doc.addStroke(ProductBrush.PENCIL, PaletteColor.BLACK, 1f, horizontalLine(0.0, 200.0, y = 0.0), layerId = lid)!!
        doc.setLayerLocked(lid, true)
        val revBefore = doc.revision

        assertEquals(false, doc.replaceObjects(mapOf(s1.id to emptyList())))
        assertEquals(revBefore, doc.revision)
        assertEquals(1, doc.objects.size)
    }

    @Test fun singlePointDotAndStrokeVsPartialModeParity() {
        val dot = PackedSamples.from(listOf(InputPoint(10.0, 10.0, 0L, 0.5f, 0f)))
        assertNull(StrokeSplitter.eraseCircle(dot, cx = 40.0, cy = 40.0, radius = 5.0))
        val erasedDot = StrokeSplitter.eraseCircle(dot, cx = 12.0, cy = 10.0, radius = 5.0)
        assertNotNull(erasedDot)
        assertTrue(erasedDot!!.isEmpty())

        // Same sweep deletes whole stroke in STROKE mode, splits into 2 pieces in PARTIAL mode
        val cam = Camera()
        val docStroke = SceneDocument()
        docStroke.addStroke(ProductBrush.PENCIL, PaletteColor.BLACK, 1f, horizontalLine(0.0, 200.0, y = 0.0))
        val erStroke = EraserTool()
        val stStroke = ToolState(eraserMode = true, eraserStyle = EraserStyle.STROKE, eraserRadiusPx = 15f)
        erStroke.onDown(InputPoint(100.0, 0.0, 10L, 0.5f), stStroke, cam, docStroke, symmetry = null)
        erStroke.onUp(InputPoint(100.0, 0.0, 20L, 0.5f), stStroke, cam, docStroke, symmetry = null)
        assertTrue(docStroke.objects.isEmpty())

        val docPartial = SceneDocument()
        docPartial.addStroke(ProductBrush.PENCIL, PaletteColor.BLACK, 1f, horizontalLine(0.0, 200.0, y = 0.0))
        val erPartial = EraserTool()
        val stPartial = ToolState(eraserMode = true, eraserStyle = EraserStyle.PARTIAL, eraserRadiusPx = 15f)
        erPartial.onDown(InputPoint(100.0, 0.0, 10L, 0.5f), stPartial, cam, docPartial, symmetry = null)
        erPartial.onUp(InputPoint(100.0, 0.0, 20L, 0.5f), stPartial, cam, docPartial, symmetry = null)
        assertEquals(2, docPartial.objects.size)
    }
}
