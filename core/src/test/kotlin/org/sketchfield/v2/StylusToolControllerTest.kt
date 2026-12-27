package org.sketchfield.v2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.sketchfield.v2.canvas.Camera
import org.sketchfield.v2.document.SceneDocument
import org.sketchfield.v2.ink.InputPoint
import org.sketchfield.v2.tools.ShapeKind
import org.sketchfield.v2.tools.StylusToolController
import org.sketchfield.v2.tools.StylusToolMode
import org.sketchfield.v2.tools.SymmetryGuide
import org.sketchfield.v2.tools.ToolState

class StylusToolControllerTest {
    @Test
    fun fourWaySymmetryFreehandCommitsFourStrokesAndSymmetryEraserRemovesAllFour() {
        val ctrl = StylusToolController()
        val cam = Camera()
        val doc = SceneDocument()
        val st = ToolState()
        val sym = SymmetryGuide().apply {
            mode = SymmetryGuide.Mode.QUADRANT
            axisX = 500.0
            axisY = 500.0
        }

        // Draw one stroke in top-left quadrant under 4-way symmetry.
        val p0 = InputPoint(200.0, 200.0, 100L, 0.6f)
        val p1 = InputPoint(300.0, 260.0, 120L, 0.6f)
        val p2 = InputPoint(360.0, 310.0, 140L, 0.6f)
        ctrl.onDown(1, 200f, 200f, 200.0, 200.0, isStylus = true, isEraser = false, StylusToolMode.DRAW, false, st, cam, doc, sym) { p0 }
        ctrl.onMoveFreehand(300f, 260f, listOf(p1), false, st, cam, doc, sym)
        val eUp = ctrl.onUp(1, ShapeKind.LINE, false, false, st, cam, doc, sym) { p2 }

        assertTrue(eUp.documentMutated)
        assertEquals(4, doc.objects.size)

        // Sweep eraser across the primary stroke with 4-way symmetry active -> removes all 4 mirrored strokes!
        ctrl.onDown(2, 200f, 200f, 200.0, 200.0, isStylus = true, isEraser = true, StylusToolMode.ERASER, false, st, cam, doc, sym) { p0 }
        ctrl.onMoveEraser(listOf(p1), st, cam, doc, sym)
        val eErase = ctrl.onUp(2, ShapeKind.LINE, false, false, st, cam, doc, sym) { p2 }

        assertTrue(eErase.documentMutated)
        assertEquals(0, doc.objects.size)

        // Undo restores all 4 strokes atomically!
        assertTrue(doc.undo())
        assertEquals(4, doc.objects.size)
    }

    @Test
    fun lassoSelectAndSelectionDragTransformsObject() {
        val ctrl = StylusToolController()
        val cam = Camera()
        val doc = SceneDocument()
        val st = ToolState()
        val sym = SymmetryGuide()

        val p0 = InputPoint(100.0, 100.0, 10L, 0.6f)
        val p1 = InputPoint(180.0, 100.0, 20L, 0.6f)
        ctrl.onDown(1, 100f, 100f, 100.0, 100.0, true, false, StylusToolMode.DRAW, false, st, cam, doc, sym) { p0 }
        ctrl.onUp(1, ShapeKind.LINE, false, false, st, cam, doc, sym) { p1 }
        assertEquals(1, doc.objects.size)
        val origLeft = doc.objects[0].bounds.left

        // Tap-lasso directly on the stroke to select it.
        ctrl.onDown(2, 140f, 100f, 140.0, 100.0, true, false, StylusToolMode.LASSO, false, st, cam, doc, sym) {
            InputPoint(140.0, 100.0, 50L, 0.5f)
        }
        val eSel = ctrl.onUp(2, ShapeKind.LINE, false, false, st, cam, doc, sym) {
            InputPoint(140.0, 100.0, 60L, 0.5f)
        }
        assertTrue(eSel.selectionChanged)
        assertTrue(ctrl.hasSelection)

        // Drag selection by (+50, +30).
        ctrl.onDown(3, 140f, 100f, 140.0, 100.0, true, false, StylusToolMode.LASSO, false, st, cam, doc, sym) {
            InputPoint(140.0, 100.0, 80L, 0.5f)
        }
        ctrl.onMoveSelection(190.0, 130.0)
        val eDrag = ctrl.onUp(3, ShapeKind.LINE, false, false, st, cam, doc, sym) {
            InputPoint(190.0, 130.0, 100L, 0.5f)
        }
        assertTrue(eDrag.documentMutated)
        assertEquals(origLeft + 50.0, doc.objects[0].bounds.left, 1e-6)
    }
}
