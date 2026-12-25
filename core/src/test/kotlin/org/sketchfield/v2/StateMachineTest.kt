package org.sketchfield.v2

import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.sketchfield.v2.canvas.Camera
import org.sketchfield.v2.document.SceneDocument
import org.sketchfield.v2.ink.InputPoint
import org.sketchfield.v2.ink.PackedSamples
import org.sketchfield.v2.ink.PaletteColor
import org.sketchfield.v2.ink.ProductBrush
import org.sketchfield.v2.tools.EraserTool
import org.sketchfield.v2.tools.FreehandTool
import org.sketchfield.v2.tools.HoldSnapMachine
import org.sketchfield.v2.tools.HoldSnapMoveAction
import org.sketchfield.v2.tools.HoldSnapState
import org.sketchfield.v2.tools.ToolState

class StateMachineTest {

    @Test fun holdSnapMachineTransitionsThroughLineSnapAndRubberband() {
        val sm = HoldSnapMachine()
        assertEquals(HoldSnapState.Idle, sm.state)
        assertFalse(sm.start(10f, 10f, enabled = false))
        assertEquals(HoldSnapState.Idle, sm.state)

        assertTrue(sm.start(10f, 10f, enabled = true))
        assertTrue(sm.state is HoldSnapState.Tracking)

        // Small jitter inside threshold does not reschedule timer.
        assertEquals(HoldSnapMoveAction.None, sm.onMove(15f, 14f, enabled = true) { null })
        // Movement beyond 16 px threshold updates anchor and reschedules timer.
        assertEquals(HoldSnapMoveAction.RescheduleTimer, sm.onMove(40f, 10f, enabled = true) { null })

        // Hold timeout on a straight stroke transitions to SnappedLine.
        val straight = PackedSamples.from(
            List(12) { i -> InputPoint(10.0 + i * 10.0, 10.0, i * 10L, 0.5f) },
        )
        val snapped = sm.onHoldTimeout(straight, cameraScale = 1.0)
        assertNotNull(snapped)
        assertEquals(2, snapped!!.size)
        assertTrue(sm.state is HoldSnapState.SnappedLine)
        assertTrue(sm.isSnapped)

        // Subsequent stylus moves rubber-band the snapped line endpoint.
        val moved = sm.onMove(200f, 80f, enabled = true) { InputPoint(200.0, 80.0, 500L, 0.7f) }
        assertTrue(moved is HoldSnapMoveAction.UpdateRubberbandLine)
        val updated = (moved as HoldSnapMoveAction.UpdateRubberbandLine).samples
        assertEquals(2, updated.size)
        assertEquals(200.0, updated.x(1), 1e-6)
        assertEquals(80.0, updated.y(1), 1e-6)

        // Lift consumes the snapped samples and returns cleanly to Idle.
        val consumed = sm.consumeOnLift()
        assertNotNull(consumed)
        assertEquals(200.0, consumed!!.x(1), 1e-6)
        assertEquals(HoldSnapState.Idle, sm.state)
        assertFalse(sm.isSnapped)
    }

    @Test fun holdSnapMachineLocksClosedShapeAndIgnoresPostSnapMoves() {
        val sm = HoldSnapMachine()
        assertTrue(sm.startUnanchored(enabled = true))
        assertEquals(HoldSnapMoveAction.RescheduleTimer, sm.onMove(100f, 100f, enabled = true) { null })

        val circle = PackedSamples.from(
            List(36) { i ->
                val a = 2.0 * Math.PI * i / 35.0
                InputPoint(100.0 + 40.0 * cos(a), 100.0 + 40.0 * sin(a), i * 10L, 0.5f)
            },
        )
        val snapped = sm.onHoldTimeout(circle, cameraScale = 1.0)
        assertNotNull(snapped)
        assertTrue(sm.state is HoldSnapState.SnappedShape)
        assertEquals(HoldSnapMoveAction.None, sm.onMove(250f, 250f, enabled = true) { InputPoint(250.0, 250.0, 999L, 0.5f) })

        sm.reset()
        assertEquals(HoldSnapState.Idle, sm.state)
        assertNull(sm.snappedSamples)
    }

    @Test fun freehandAndEraserToolsExposeExplicitLifecycleStates() {
        val doc = SceneDocument()
        val cam = Camera()
        val st = ToolState(brush = ProductBrush.CONTOUR, color = PaletteColor.BLACK)

        val fh = FreehandTool()
        assertEquals(FreehandTool.State.Idle, fh.state)
        assertNotNull(fh.onDown(InputPoint(0.0, 0.0, 1L, 0.5f), st, cam, doc))
        assertTrue(fh.state is FreehandTool.State.Drawing)
        fh.onMove(InputPoint(30.0, 0.0, 5L, 0.5f), st, cam, doc)

        val draft = fh.finishDraft(InputPoint(60.0, 0.0, 10L, 0.5f))
        assertNotNull(draft)
        assertEquals(3, draft!!.points.size)
        assertEquals(FreehandTool.State.Idle, fh.state)
        assertFalse(fh.active)

        // Commit a stroke and verify EraserTool stages removals in Sweeping and clears on cancel.
        val added = doc.addStroke(draft.brush, draft.color, draft.widthScale, PackedSamples.from(draft.points))
        assertNotNull(added)

        val er = EraserTool()
        assertEquals(EraserTool.State.Idle, er.state)
        er.onDown(InputPoint(30.0, 0.0, 20L, 0.5f), st.copy(eraserMode = true), cam, doc)
        assertTrue(er.state is EraserTool.State.Sweeping)
        assertEquals(setOf(added!!.id), er.pendingRemovedIds)
        er.onCancel()
        assertEquals(EraserTool.State.Idle, er.state)
        assertTrue(er.pendingRemovedIds.isEmpty())
        assertEquals(1, doc.objects.size)
    }

    @Test fun sceneDocumentReportsExplicitLayerEditStatus() {
        val doc = SceneDocument()
        assertEquals(SceneDocument.LayerEditStatus.EDITABLE_RAW_INK_ELIGIBLE, doc.activeLayerEditStatus)

        val layer1 = doc.activeLayer
        assertTrue(doc.setLayerOpacity(layer1.id, 0.6f))
        assertEquals(SceneDocument.LayerEditStatus.EDITABLE_GPU_ONLY, doc.activeLayerEditStatus)
        assertTrue(doc.canEditActive)
        assertFalse(doc.topLayerIsActiveOpaque)

        assertTrue(doc.setLayerOpacity(layer1.id, 1.0f))
        assertEquals(SceneDocument.LayerEditStatus.EDITABLE_RAW_INK_ELIGIBLE, doc.activeLayerEditStatus)

        assertTrue(doc.setLayerLocked(layer1.id, true))
        assertEquals(SceneDocument.LayerEditStatus.READ_ONLY_LOCKED, doc.activeLayerEditStatus)
        assertFalse(doc.canEditActive)

        assertTrue(doc.setLayerLocked(layer1.id, false))
        assertTrue(doc.setLayerVisible(layer1.id, false))
        assertEquals(SceneDocument.LayerEditStatus.READ_ONLY_HIDDEN, doc.activeLayerEditStatus)
        assertFalse(doc.canEditActive)

        // Active opaque layer beneath another visible layer is editable on GPU only.
        assertTrue(doc.setLayerVisible(layer1.id, true))
        val layer2 = doc.addLayer("Top")
        assertNotNull(layer2)
        assertTrue(doc.selectLayer(layer1.id))
        assertEquals(SceneDocument.LayerEditStatus.EDITABLE_GPU_ONLY, doc.activeLayerEditStatus)
    }

    @Test fun navBackdropPolicyNeverSelfInvalidatesAcrossFullZoomRange() {
        val total = org.sketchfield.v2.document.WorldBounds(0.0, 0.0, 2400.0, 3200.0)
        val viewW = 1860
        val viewH = 2480

        // Every newly captured backdrop MUST immediately satisfy covers() at every zoom & angle.
        for (zoom in doubleArrayOf(0.15, 0.5, 1.0, 2.5, 4.0, 8.0, 12.0)) {
            for (deg in doubleArrayOf(0.0, 35.0, 90.0, 180.0)) {
                val cam = Camera(left = 400.0, top = 500.0, scale = zoom, angleRad = Math.toRadians(deg))
                val vis = cam.visibleWorldBounds(viewW, viewH)
                val need = org.sketchfield.v2.canvas.NavBackdropPolicy.intersect(vis, total) ?: continue
                val spec = org.sketchfield.v2.canvas.NavBackdropPolicy.computeCapture(zoom, total, vis)
                assertNotNull("Expected capture at zoom=$zoom deg=$deg", spec)
                assertTrue(
                    "Newly captured backdrop must immediately cover viewport at zoom=$zoom deg=$deg",
                    org.sketchfield.v2.canvas.NavBackdropPolicy.covers(spec!!, zoom, need),
                )
            }
        }

        // Continuous pinch-zoom from 0.25x all the way to 12.0x should trigger <= 3 captures total.
        var current: org.sketchfield.v2.canvas.NavBackdropPolicy.Spec? = null
        var captures = 0
        var z = 0.25
        while (z <= 12.0) {
            val cam = Camera(left = 900.0 - 930.0 / z, top = 1200.0 - 1240.0 / z, scale = z)
            val vis = cam.visibleWorldBounds(viewW, viewH)
            val need = org.sketchfield.v2.canvas.NavBackdropPolicy.intersect(vis, total)!!
            if (current == null || !org.sketchfield.v2.canvas.NavBackdropPolicy.covers(current, z, need)) {
                current = org.sketchfield.v2.canvas.NavBackdropPolicy.computeCapture(z, total, vis)!!
                captures++
            }
            z *= 1.12
        }
        assertTrue("Expected <= 3 captures across 0.25x..12x zoom, got $captures", captures <= 3)
    }

    @Test fun symmetryGuideSupportsArbitraryWorldAngleAndInfiniteProjection() {
        val sym = org.sketchfield.v2.tools.SymmetryGuide().apply {
            mode = org.sketchfield.v2.tools.SymmetryGuide.Mode.VERTICAL
            axisX = 100.0
            axisY = 200.0
            // Simulate spawning symmetry while canvas is rotated 90 degrees.
            angleRad = -Math.PI * 0.5
        }
        // With angleRad = -90 deg, the "vertical" mirror line is world-horizontal through y=200.
        val mirrored = sym.mirrorPoints(150.0, 240.0)
        assertEquals(2, mirrored.size)
        assertEquals(150.0, mirrored[1].first, 1e-6)
        assertEquals(160.0, mirrored[1].second, 1e-6)

        // Infinite line projection stays anchored near a far-away zoomed viewport center.
        val seg = sym.axisSegmentNear(refWx = 50_000.0, refWy = 210.0, halfSpanWorld = 300.0, isVertical = true)
        assertEquals(200.0, seg.y0, 1e-6)
        assertEquals(200.0, seg.y1, 1e-6)
        assertEquals(600.0, kotlin.math.abs(seg.x1 - seg.x0), 1e-6)
        assertTrue(minOf(seg.x0, seg.x1) <= 50_000.0 && maxOf(seg.x0, seg.x1) >= 50_000.0)
    }

    @Test fun floodFillFillsEnclosedRegionRejectsUnenclosedAndPersistsInSceneAndSvg() {
        val w = 64; val h = 64
        val blocked = ByteArray(w * h)
        // Draw a closed 24x24 box from (20,20) to (44,44).
        for (x in 20..44) {
            blocked[20 * w + x] = 1
            blocked[44 * w + x] = 1
        }
        for (y in 20..44) {
            blocked[y * w + 20] = 1
            blocked[y * w + 44] = 1
        }

        // Seed outside the box escapes to border -> Unenclosed.
        assertEquals(
            org.sketchfield.v2.tools.FloodFill.Result.Unenclosed,
            org.sketchfield.v2.tools.FloodFill.fill(blocked, w, h, 5, 5),
        )
        // Seed on border pixel -> BlockedSeed.
        assertEquals(
            org.sketchfield.v2.tools.FloodFill.Result.BlockedSeed,
            org.sketchfield.v2.tools.FloodFill.fill(blocked, w, h, 20, 25),
        )
        // Seed inside box -> Filled with tight bounds + bleed, round-trips PackedMask cleanly.
        val res = org.sketchfield.v2.tools.FloodFill.fill(blocked, w, h, 32, 32, bleedPx = 1)
        assertTrue(res is org.sketchfield.v2.tools.FloodFill.Result.Filled)
        val filled = res as org.sketchfield.v2.tools.FloodFill.Result.Filled
        assertEquals(20, filled.minX)
        assertEquals(20, filled.minY)
        assertEquals(25, filled.width)
        assertEquals(25, filled.height)

        val decodedMask = org.sketchfield.v2.tools.PackedMask.decode(filled.mask.encode())
        assertTrue(decodedMask.isOpaqueAt(0.5, 0.5))

        // Add stroke then fill to SceneDocument -> fill inserts behind strokes on the active layer!
        val doc = SceneDocument()
        val stroke = doc.addStroke(
            ProductBrush.CONTOUR, PaletteColor.BLACK, 1f,
            PackedSamples.from(listOf(InputPoint(20.0, 20.0, 1L, 0.5f), InputPoint(44.0, 44.0, 2L, 0.5f))),
        )
        assertNotNull(stroke)
        val fillObj = doc.addFill(
            org.sketchfield.v2.document.WorldBounds(20.0, 20.0, 45.0, 45.0),
            PaletteColor.BLUE,
            decodedMask,
        )
        assertNotNull(fillObj)
        assertEquals(fillObj!!.id, doc.objects.first().id) // Fill sits behind outline stroke.
        assertTrue(fillObj.hitTest(32.0, 32.0))
        assertTrue(doc.recolorObjects(setOf(fillObj.id), PaletteColor.RED))

        val svg = java.io.StringWriter().also {
            org.sketchfield.v2.export.V2SvgExport.write(doc.snapshot(), org.sketchfield.v2.canvas.PaperTone.WHITE, it)
        }.toString()
        val redHex = String.format("#%06x", PaletteColor.RED.rgb)
        assertTrue(svg.contains(redHex))
        assertTrue(doc.undo()) // Undo recolor
        assertTrue(doc.undo()) // Undo fill
        assertEquals(1, doc.objects.size)
    }

    @Test fun rotatedFillObjectExpandsWorldBoundsAndPreservesHitTesting() {
        val alpha = ByteArray(16 * 16) { 0xFF.toByte() }
        val mask = org.sketchfield.v2.tools.PackedMask.fromAlpha(16, 16, alpha)
        val fill = org.sketchfield.v2.document.FillObject(
            id = 1L,
            layerId = 1L,
            localBounds = org.sketchfield.v2.document.WorldBounds(0.0, 40.0, 100.0, 60.0), // 100w x 20h centered at (50, 50)
            color = PaletteColor.BLUE,
            mask = mask,
        )
        val rotated = fill.transformed(0.0, 0.0, pivotX = 50.0, pivotY = 50.0, scale = 1.0, angleRad = Math.PI * 0.5)
        // After 90 deg rotation around (50, 50), bounds should be 20w x 100h -> [40..60, 0..100].
        assertEquals(40.0, rotated.bounds.left, 1e-4)
        assertEquals(60.0, rotated.bounds.right, 1e-4)
        assertEquals(0.0, rotated.bounds.top, 1e-4)
        assertEquals(100.0, rotated.bounds.bottom, 1e-4)
        assertTrue(rotated.hitTest(50.0, 10.0))
        assertFalse(rotated.hitTest(10.0, 50.0))
    }

    @Test fun twoStageFillPlannerKeepsHighResolutionForEnclosedShapes() {
        val vis = org.sketchfield.v2.document.WorldBounds(0.0, 0.0, 1860.0, 2480.0)
        val total = org.sketchfield.v2.document.WorldBounds(-400.0, -400.0, 2200.0, 2800.0)
        val coarse = org.sketchfield.v2.tools.FloodFill.planCoarseWindow(vis, total, cameraScale = 1.0)
        assertTrue(coarse.width <= org.sketchfield.v2.tools.FloodFill.COARSE_MAX_DIM)
        assertTrue(coarse.height <= org.sketchfield.v2.tools.FloodFill.COARSE_MAX_DIM)

        // A 400x400 enclosed shape at 100% zoom gets full 1.5x supersampled resolution (not ~0.22x coarse!).
        val shapeBounds = org.sketchfield.v2.document.WorldBounds(500.0, 600.0, 900.0, 1000.0)
        val fine = org.sketchfield.v2.tools.FloodFill.planFineWindow(shapeBounds, coarse.scale, cameraScale = 1.0)
        assertEquals(1.5, fine.scale, 1e-6)
        assertTrue(fine.width <= org.sketchfield.v2.tools.FloodFill.FINE_MAX_DIM)
        assertTrue(fine.height <= org.sketchfield.v2.tools.FloodFill.FINE_MAX_DIM)

        // Zoomed in 3x on a small 180x180 detail still targets 1.5x screen scale (4.5 world px/unit).
        val smallBounds = org.sketchfield.v2.document.WorldBounds(100.0, 100.0, 280.0, 280.0)
        val fineZoomed = org.sketchfield.v2.tools.FloodFill.planFineWindow(smallBounds, coarseScale = 1.0, cameraScale = 3.0)
        assertEquals(4.5, fineZoomed.scale, 1e-6)
        assertTrue(fineZoomed.width <= org.sketchfield.v2.tools.FloodFill.FINE_MAX_DIM)

        // Tiny-shape local recovery window stays centered and high-res.
        val local = org.sketchfield.v2.tools.FloodFill.planLocalSeedWindow(500.0, 500.0, vis, cameraScale = 1.0)
        assertTrue(local.scale >= 1.0)
        assertTrue(500.0 in local.world.left..local.world.right && 500.0 in local.world.top..local.world.bottom)
    }
}
