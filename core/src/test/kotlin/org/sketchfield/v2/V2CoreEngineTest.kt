package org.sketchfield.v2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.sketchfield.v2.canvas.Camera
import org.sketchfield.v2.canvas.TileGrid
import org.sketchfield.v2.document.Layer
import org.sketchfield.v2.document.SceneDocument
import org.sketchfield.v2.document.WorldBounds
import org.sketchfield.v2.ink.InputPoint
import org.sketchfield.v2.ink.PackedSamples
import org.sketchfield.v2.ink.PaletteColor
import org.sketchfield.v2.ink.PressureFeel
import org.sketchfield.v2.ink.ProductBrush
import org.sketchfield.v2.ink.StylusCalibration
import org.sketchfield.v2.tools.EraserTool
import org.sketchfield.v2.tools.FreehandTool
import org.sketchfield.v2.tools.ToolState

class V2CoreEngineTest {

    @Test fun wacomEmrCalibrationMapsComfortableRangeAndPreservesEndpoints() {
        for (feel in PressureFeel.entries) {
            assertEquals(0f, feel.calibrate(0f), 1e-5f)
            assertEquals(1f, feel.calibrate(1f), 1e-5f)
        }
        assertTrue(PressureFeel.SOFT.calibrate(0.35f) > PressureFeel.BALANCED.calibrate(0.35f))
        assertTrue(PressureFeel.BALANCED.calibrate(0.35f) > PressureFeel.FIRM.calibrate(0.35f))
        assertTrue(PressureFeel.BALANCED.calibrate(0.35f) in 0.55f..0.72f)
        assertEquals(1f, PressureFeel.BALANCED.calibrate(0.75f), 1e-5f)
    }

    @Test fun pencilTiltBroadensWidthAndSoftensAlpha() {
        val upright = ProductBrush.PENCIL.widthAt(0.5f, scale = 1f, tiltRad = 0.1f)
        val angled = ProductBrush.PENCIL.widthAt(0.5f, scale = 1f, tiltRad = 1.0f)
        assertTrue("Expected angled pencil ($angled) > upright ($upright)", angled > upright * 1.6f)
        assertTrue(StylusCalibration.pencilAlpha(0.5f, 1.0f) < StylusCalibration.pencilAlpha(0.5f, 0.0f))
        // Marker and White never claim BOOX raw ink; opaque dark brushes do.
        assertFalse(ProductBrush.MARKER.supportsHardwareRawInk(PaletteColor.GRAY_LIGHT))
        assertFalse(ProductBrush.BRUSH.supportsHardwareRawInk(PaletteColor.WHITE))
        assertTrue(ProductBrush.CONTOUR.supportsHardwareRawInk(PaletteColor.BLACK))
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

    @Test fun tileGridAddressesInfiniteWorldAndInvalidatesTightRegions() {
        val cam = Camera(left = 100_000.0, top = -50_000.0, scale = 1.0)
        val vis = cam.visibleWorldBounds(1024, 512)
        val oct = TileGrid.octaveFor(cam.scale)
        assertEquals(0, oct)
        val tiles = TileGrid.tilesFor(vis, oct)
        assertTrue(tiles.size in 2..9)
        val tinyStroke = WorldBounds(100_100.0, -49_900.0, 100_120.0, -49_880.0)
        val touched = TileGrid.tilesFor(tinyStroke, oct)
        assertTrue("Expected tight tile hit (1-2 tiles), got ${touched.size}", touched.size <= 2)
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
}
