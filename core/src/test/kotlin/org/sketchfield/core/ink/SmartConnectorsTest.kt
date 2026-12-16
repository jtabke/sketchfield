package org.sketchfield.core.ink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.sketchfield.core.document.StrokeDocument

class SmartConnectorsTest {
    @Test fun snapsAndReattachesArrowWhenBoxMoves() {
        val doc = StrokeDocument()
        val boxA = doc.addStroke(
            DiagramShapes.generate(ShapeKind.RECTANGLE, StrokeSample(0.0, 0.0, 1L, 0.5f), StrokeSample(100.0, 80.0, 2L, 0.5f)),
            style = InkStyle.FINELINER,
        )
        val boxB = doc.addStroke(
            DiagramShapes.generate(ShapeKind.RECTANGLE, StrokeSample(250.0, 0.0, 3L, 0.5f), StrokeSample(350.0, 80.0, 4L, 0.5f)),
            style = InkStyle.FINELINER,
        )
        val anchors = SmartConnectors.anchorsFor(doc)
        val startSnap = SmartConnectors.snapEndpoint(104.0, 40.0, anchors, 20.0)
        val endSnap = SmartConnectors.snapEndpoint(248.0, 40.0, anchors, 20.0)
        assertNotNull(startSnap)
        assertNotNull(endSnap)
        assertEquals(AnchorKind.RIGHT, startSnap!!.kind)
        assertEquals(AnchorKind.LEFT, endSnap!!.kind)

        val arrow = doc.addStroke(
            DiagramShapes.generate(
                ShapeKind.ARROW,
                StrokeSample(startSnap.x, startSnap.y, 10L, 0.5f),
                StrokeSample(endSnap.x, endSnap.y, 20L, 0.5f),
            ),
            style = InkStyle.FINELINER,
        )

        // Move boxB down by +60 and right by +40; arrow tip should follow while tail stays anchored on boxA.
        val attached = SmartConnectors.findAttached(doc, setOf(boxB.id), tolerance = 18.0)
        assertEquals(1, attached.size)
        assertTrue(attached[0].isArrow && !attached[0].moveStart && attached[0].moveEnd)
        val updates = SmartConnectors.computeUpdatedSamples(attached, 40.0, 60.0)
        assertTrue(doc.transformStrokesWithUpdates(setOf(boxB.id), 40.0, 60.0, sampleUpdates = updates))

        val movedArrow = (0 until doc.strokeCount).map { doc[it] }.first { it.id == arrow.id }
        assertEquals(startSnap.x, movedArrow.x(0), 1e-6)
        assertEquals(startSnap.y, movedArrow.y(0), 1e-6)
        assertEquals(endSnap.x + 40.0, movedArrow.x(10), 1e-6)
        assertEquals(endSnap.y + 60.0, movedArrow.y(10), 1e-6)

        // Single undo restores both boxB and the original arrow atomically.
        doc.undo()
        val restoredArrow = (0 until doc.strokeCount).map { doc[it] }.first { it.id == arrow.id }
        assertEquals(endSnap.x, restoredArrow.x(10), 1e-6)
        assertEquals(endSnap.y, restoredArrow.y(10), 1e-6)
        assertEquals(boxA.id, doc[0].id)
    }

    @Test fun generatesShapeFillForClosedShapesOnly() {
        val a = StrokeSample(0.0, 0.0, 1L, 0.5f)
        val b = StrokeSample(100.0, 80.0, 2L, 0.5f)
        assertTrue(SmartConnectors.generateShapeFill(ShapeKind.LINE, a, b).isEmpty())
        assertTrue(SmartConnectors.generateShapeFill(ShapeKind.ARROW, a, b).isEmpty())
        assertTrue(SmartConnectors.generateShapeFill(ShapeKind.RECTANGLE, a, b).size >= 6)
        assertTrue(SmartConnectors.generateShapeFill(ShapeKind.DIAMOND, a, b).size >= 4)
        assertTrue(SmartConnectors.generateShapeFill(ShapeKind.ELLIPSE, a, b).size >= 4)
    }
}
