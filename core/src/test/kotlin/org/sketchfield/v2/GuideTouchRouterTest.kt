package org.sketchfield.v2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.sketchfield.v2.tools.GuideTouchRouter
import org.sketchfield.v2.tools.PointerSample
import org.sketchfield.v2.tools.PointerTool
import org.sketchfield.v2.tools.RulerGuide
import org.sketchfield.v2.tools.RulerHit
import org.sketchfield.v2.tools.SymmetryControlTargets
import org.sketchfield.v2.tools.SymmetryHit

class GuideTouchRouterTest {
    private val d = 2.0f
    private val onAxis = SymmetryControlTargets.OnAxis(
        hx = 200.0,
        hy = 300.0,
        closeX = 200.0 + 46.0 * d, // 292.0
        closeY = 300.0,
    )

    @Test
    fun stylusCanGrabSymmetryHandleWithoutFallingThroughToDraw() {
        val pen = PointerSample(id = 1, x = 210.0, y = 305.0, tool = PointerTool.STYLUS)
        val hit = GuideTouchRouter.hitTestSymmetry(pen, onAxis, locked = false, density = d)
        assertEquals(SymmetryHit.GrabHandle(isStylus = true), hit)
    }

    @Test
    fun eraserDoesNotGrabSymmetryHandle() {
        val eraser = PointerSample(id = 1, x = 200.0, y = 300.0, tool = PointerTool.ERASER)
        val hit = GuideTouchRouter.hitTestSymmetry(eraser, onAxis, locked = false, density = d)
        assertEquals(SymmetryHit.None, hit)
    }

    @Test
    fun lockedSymmetryBlocksHandleGrabButAllowsClose() {
        val penOnHandle = PointerSample(id = 1, x = 200.0, y = 300.0, tool = PointerTool.STYLUS)
        assertEquals(SymmetryHit.None, GuideTouchRouter.hitTestSymmetry(penOnHandle, onAxis, locked = true, density = d))

        val penOnClose = PointerSample(id = 2, x = onAxis.closeX, y = onAxis.closeY, tool = PointerTool.STYLUS)
        assertEquals(SymmetryHit.Close, GuideTouchRouter.hitTestSymmetry(penOnClose, onAxis, locked = true, density = d))
    }

    @Test
    fun touchingRightSideOfHandlePrefersHandleOverClose() {
        // 22dp right of handle center (44px at 2x density) is inside finger grab radius (34dp)
        // and closer to handle (44px) than close (48px), so it must grab, never accidentally close.
        val finger = PointerSample(id = 1, x = 244.0, y = 300.0, tool = PointerTool.FINGER, touchMajorPx = 20.0)
        val hit = GuideTouchRouter.hitTestSymmetry(finger, onAxis, locked = false, density = d)
        assertEquals(SymmetryHit.GrabHandle(isStylus = false), hit)
    }

    @Test
    fun palmOnHandleOrCloseIsRejected() {
        val palm = PointerSample(id = 1, x = 200.0, y = 300.0, tool = PointerTool.FINGER, touchMajorPx = 110.0)
        assertTrue(GuideTouchRouter.isPalm(palm, d))
        assertEquals(SymmetryHit.None, GuideTouchRouter.hitTestSymmetry(palm, onAxis, locked = false, density = d))

        val palmOnClose = PointerSample(id = 2, x = onAxis.closeX, y = onAxis.closeY, tool = PointerTool.FINGER, touchMajorPx = 110.0)
        assertEquals(SymmetryHit.None, GuideTouchRouter.hitTestSymmetry(palmOnClose, onAxis, locked = false, density = d))
    }

    @Test
    fun symmetryDragYieldRulesIgnorePalmsAndNeverDropStylus() {
        val palm = PointerSample(id = 2, x = 500.0, y = 500.0, tool = PointerTool.FINGER, touchMajorPx = 120.0)
        val finger = PointerSample(id = 3, x = 500.0, y = 500.0, tool = PointerTool.FINGER, touchMajorPx = 20.0)

        // Stylus drag never yields to palm or finger.
        assertFalse(GuideTouchRouter.shouldYieldSymmetryDrag(activeIsStylus = true, newPointer = palm, pointerCount = 2, density = d))
        assertFalse(GuideTouchRouter.shouldYieldSymmetryDrag(activeIsStylus = true, newPointer = finger, pointerCount = 2, density = d))

        // Finger drag ignores palm, yields only to a real second finger.
        assertFalse(GuideTouchRouter.shouldYieldSymmetryDrag(activeIsStylus = false, newPointer = palm, pointerCount = 2, density = d))
        assertTrue(GuideTouchRouter.shouldYieldSymmetryDrag(activeIsStylus = false, newPointer = finger, pointerCount = 2, density = d))
    }

    @Test
    fun offScreenPillRecenterAndCloseWorkForPenAndFinger() {
        val pill = SymmetryControlTargets.OffScreenPill(
            recenterLeft = 500.0, recenterTop = 100.0, recenterRight = 708.0, recenterBottom = 164.0,
            closeLeft = 720.0, closeTop = 100.0, closeRight = 784.0, closeBottom = 164.0,
        )
        val penRecenter = PointerSample(id = 1, x = 600.0, y = 130.0, tool = PointerTool.STYLUS)
        assertEquals(SymmetryHit.Recenter, GuideTouchRouter.hitTestSymmetry(penRecenter, pill, locked = false, density = d))

        val fingerClose = PointerSample(id = 2, x = 750.0, y = 130.0, tool = PointerTool.FINGER, touchMajorPx = 18.0)
        assertEquals(SymmetryHit.Close, GuideTouchRouter.hitTestSymmetry(fingerClose, pill, locked = false, density = d))
    }

    @Test
    fun rulerHitTestRejectsPalmAndStylusBody() {
        val ruler = RulerGuide().apply {
            visible = true
            reset(1200, 1600, d)
        }
        val finger = PointerSample(id = 1, x = ruler.centerX, y = ruler.centerY, tool = PointerTool.FINGER, touchMajorPx = 20.0)
        assertEquals(RulerHit.GrabBody, GuideTouchRouter.hitTestRuler(finger, ruler, d))

        val stylus = PointerSample(id = 2, x = ruler.centerX, y = ruler.centerY, tool = PointerTool.STYLUS)
        assertEquals(RulerHit.None, GuideTouchRouter.hitTestRuler(stylus, ruler, d))

        val palm = PointerSample(id = 3, x = ruler.centerX, y = ruler.centerY, tool = PointerTool.FINGER, touchMajorPx = 120.0)
        assertEquals(RulerHit.None, GuideTouchRouter.hitTestRuler(palm, ruler, d))

        val (cx, cy) = ruler.closeButtonCenter()
        val stylusClose = PointerSample(id = 4, x = cx, y = cy, tool = PointerTool.STYLUS)
        assertEquals(RulerHit.Close, GuideTouchRouter.hitTestRuler(stylusClose, ruler, d))
    }
}
