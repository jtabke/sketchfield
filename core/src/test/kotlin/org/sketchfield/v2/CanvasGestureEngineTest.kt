package org.sketchfield.v2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.sketchfield.v2.canvas.Camera
import org.sketchfield.v2.tools.CanvasGestureEngine
import org.sketchfield.v2.tools.PointerAction
import org.sketchfield.v2.tools.PointerSample
import org.sketchfield.v2.tools.PointerTool
import org.sketchfield.v2.tools.RulerGuide
import org.sketchfield.v2.tools.SymmetryControlTargets
import org.sketchfield.v2.tools.SymmetryGuide

class CanvasGestureEngineTest {
    private val d = 2.0f

    @Test
    fun stylusSymmetryDragMovesAxesAndIgnoresStrayPalm() {
        val engine = CanvasGestureEngine()
        val cam = Camera()
        val sym = SymmetryGuide().apply { mode = SymmetryGuide.Mode.QUADRANT; axisX = 200.0; axisY = 300.0 }
        val targets = { SymmetryControlTargets.OnAxis(200.0, 300.0, 292.0, 300.0) }

        val penDown = PointerSample(id = 10, x = 205.0, y = 302.0, tool = PointerTool.STYLUS)
        val eDown = engine.onSymmetryEvent(PointerAction.DOWN, 0, listOf(penDown), sym, targets, cam, d)
        assertTrue(eDown.consumed)
        assertEquals(true, eDown.wysiwygContactChanged)
        assertTrue(engine.isSymmetryDragging)

        // Resting palm lands while stylus drags — must NOT drop the drag.
        val palm = PointerSample(id = 11, x = 600.0, y = 800.0, tool = PointerTool.FINGER, touchMajorPx = 120.0)
        val ePalm = engine.onSymmetryEvent(PointerAction.POINTER_DOWN, 1, listOf(penDown, palm), sym, targets, cam, d)
        assertTrue(ePalm.consumed)
        assertTrue(engine.isSymmetryDragging)

        // Stylus moves +50, -30 -> symmetry axes follow cleanly.
        val penMove = penDown.copy(x = 255.0, y = 272.0)
        val eMove = engine.onSymmetryEvent(PointerAction.MOVE, 0, listOf(penMove, palm), sym, targets, cam, d)
        assertTrue(eMove.interactiveRedraw)
        assertEquals(250.0, sym.axisX, 1e-6)
        assertEquals(270.0, sym.axisY, 1e-6)

        // Palm lifts -> drag stays alive!
        val ePalmUp = engine.onSymmetryEvent(PointerAction.POINTER_UP, 1, listOf(penMove, palm), sym, targets, cam, d)
        assertTrue(ePalmUp.consumed)
        assertTrue(engine.isSymmetryDragging)

        // Stylus lifts -> settles cleanly.
        val eUp = engine.onSymmetryEvent(PointerAction.UP, 0, listOf(penMove), sym, targets, cam, d)
        assertEquals(false, eUp.wysiwygContactChanged)
        assertTrue(eUp.commitSettleRedraw)
        assertTrue(engine.isIdle)
    }

    @Test
    fun rulerDragWorksWithRestingPalmAndDoesNotDropWhenPalmLifts() {
        val engine = CanvasGestureEngine()
        val ruler = RulerGuide().apply { visible = true; reset(1200, 1600, d) }
        val startX = ruler.centerX
        val startY = ruler.centerY

        // Palm is pointer 0; real finger lands on ruler body as pointer 1 (POINTER_DOWN).
        val palm = PointerSample(id = 0, x = 50.0, y = 50.0, tool = PointerTool.FINGER, touchMajorPx = 120.0)
        val finger = PointerSample(id = 1, x = startX, y = startY, tool = PointerTool.FINGER, touchMajorPx = 20.0)
        val eDown = engine.onRulerEvent(PointerAction.POINTER_DOWN, 1, listOf(palm, finger), ruler, angleSnap = false, density = d)
        assertTrue(eDown.consumed)
        assertTrue(engine.isRulerActive)

        // Palm lifts (POINTER_UP on pointer 0) -> ruler drag MUST continue!
        val ePalmUp = engine.onRulerEvent(PointerAction.POINTER_UP, 0, listOf(palm, finger), ruler, angleSnap = false, density = d)
        assertTrue(ePalmUp.consumed)
        assertTrue(engine.isRulerActive)

        // Finger drags ruler by (+40, +25).
        val moved = finger.copy(x = startX + 40.0, y = startY + 25.0)
        val eMove = engine.onRulerEvent(PointerAction.MOVE, 0, listOf(moved), ruler, angleSnap = false, density = d)
        assertTrue(eMove.interactiveRedraw)
        assertEquals(startX + 40.0, ruler.centerX, 1e-6)
        assertEquals(startY + 25.0, ruler.centerY, 1e-6)

        // Finger lifts -> settles.
        val eUp = engine.onRulerEvent(PointerAction.UP, 0, listOf(moved), ruler, angleSnap = false, density = d)
        assertTrue(eUp.commitSettleRedraw)
        assertTrue(engine.isIdle)
    }

    @Test
    fun twoFingerPanAndLiftJitterStabilization() {
        val engine = CanvasGestureEngine()
        val cam = Camera(left = 0.0, top = 0.0, scale = 1.0, angleRad = 0.0)
        val f0 = PointerSample(id = 1, x = 300.0, y = 400.0, tool = PointerTool.FINGER, touchMajorPx = 18.0)
        val f1 = PointerSample(id = 2, x = 500.0, y = 400.0, tool = PointerTool.FINGER, touchMajorPx = 18.0)

        engine.onFingerEvent(PointerAction.DOWN, 0, 1000L, 0L, listOf(f0), cam, false, 1200, 1600, d)
        engine.onFingerEvent(PointerAction.POINTER_DOWN, 1, 1010L, 0L, listOf(f0, f1), cam, false, 1200, 1600, d)

        // Move > 9dp to enter navigation.
        val f0m = f0.copy(x = 340.0, y = 420.0)
        val f1m = f1.copy(x = 540.0, y = 420.0)
        val eNav = engine.onFingerEvent(PointerAction.MOVE, 0, 1030L, 0L, listOf(f0m, f1m), cam, false, 1200, 1600, d)
        assertEquals(true, eNav.navChanged)
        assertTrue(engine.isNavigating)
        engine.markNavFrameRendered(cam)
        val renderedLeft = cam.left
        val renderedTop = cam.top

        // Tiny 3px pad-roll jitter right before finger lift -> finishNav locks back to rendered camera!
        val f0j = f0m.copy(x = f0m.x + 3.0, y = f0m.y + 2.0)
        val f1j = f1m.copy(x = f1m.x + 3.0, y = f1m.y + 2.0)
        engine.onFingerEvent(PointerAction.MOVE, 0, 1040L, 0L, listOf(f0j, f1j), cam, false, 1200, 1600, d)
        val eEnd = engine.onFingerEvent(PointerAction.POINTER_UP, 1, 1045L, 0L, listOf(f0j, f1j), cam, false, 1200, 1600, d)
        assertEquals(false, eEnd.navChanged)
        assertTrue(eEnd.commitSettleRedraw)
        assertFalse(engine.isNavigating)
        assertEquals(renderedLeft, cam.left, 1e-6)
        assertEquals(renderedTop, cam.top, 1e-6)
    }

    @Test
    fun twoFingerTapTriggersUndoAndRespectsStylusCooldown() {
        val engine = CanvasGestureEngine()
        val cam = Camera()
        val f0 = PointerSample(id = 1, x = 300.0, y = 400.0, tool = PointerTool.FINGER, touchMajorPx = 18.0)
        val f1 = PointerSample(id = 2, x = 450.0, y = 400.0, tool = PointerTool.FINGER, touchMajorPx = 18.0)

        engine.onFingerEvent(PointerAction.DOWN, 0, 1000L, 0L, listOf(f0), cam, false, 1200, 1600, d)
        engine.onFingerEvent(PointerAction.POINTER_DOWN, 1, 1020L, 0L, listOf(f0, f1), cam, false, 1200, 1600, d)
        val eUndo = engine.onFingerEvent(PointerAction.UP, 0, 1120L, 0L, listOf(f0), cam, false, 1200, 1600, d)
        assertTrue(eUndo.twoFingerUndo)

        // Immediately after stylus lift (<250ms) -> suppressed!
        engine.onFingerEvent(PointerAction.DOWN, 0, 2000L, 1950L, listOf(f0), cam, false, 1200, 1600, d)
        engine.onFingerEvent(PointerAction.POINTER_DOWN, 1, 2020L, 1950L, listOf(f0, f1), cam, false, 1200, 1600, d)
        val eSuppressed = engine.onFingerEvent(PointerAction.UP, 0, 2100L, 1950L, listOf(f0), cam, false, 1200, 1600, d)
        assertFalse(eSuppressed.twoFingerUndo)
    }
}
