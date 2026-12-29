package org.sketchfield.v2.canvas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.sketchfield.v2.document.SceneDocument
import org.sketchfield.v2.document.WorldBounds
import org.sketchfield.v2.ink.InputPoint
import org.sketchfield.v2.ink.PackedSamples
import org.sketchfield.v2.ink.PaletteColor
import org.sketchfield.v2.ink.ProductBrush
import org.sketchfield.v2.tools.PackedMask

class BackdropCachePlannerTest {
    private val mask = PackedMask.fromAlpha(4, 4, ByteArray(16) { 0xFF.toByte() })

    private fun sampleStroke(x0: Double, y0: Double): PackedSamples = PackedSamples.from(
        listOf(
            InputPoint(x0, y0, 0L, 0.5f, 0f),
            InputPoint(x0 + 40.0, y0 + 20.0, 10L, 0.6f, 0f),
        ),
    )

    @Test fun pureVectorDocumentUsesVectorNodeAndReusesWhenUnchanged() {
        val doc = SceneDocument()
        doc.addStroke(ProductBrush.PENCIL, PaletteColor.BLACK, 1f, sampleStroke(0.0, 0.0))
        val planner = BackdropCachePlanner()
        val cam = Camera()

        assertEquals(
            BackdropCachePlanner.BackdropPlan.RecordVectorNode,
            planner.plan(1, doc, cam, 1860, 2480, PaperTone.WHITE, PaperPattern.NONE, emptySet(), backingReady = false),
        )
        assertEquals(
            BackdropCachePlanner.BackdropPlan.Reuse(usesBitmap = false),
            planner.plan(1, doc, cam, 1860, 2480, PaperTone.WHITE, PaperPattern.NONE, emptySet(), backingReady = true),
        )
    }

    @Test fun topLayerStrokeAppendUsesO1AppendPlanInsteadOfFullRedraw() {
        val doc = SceneDocument()
        doc.addFill(WorldBounds(0.0, 0.0, 100.0, 100.0), PaletteColor.RED, mask)
        doc.addStroke(ProductBrush.PENCIL, PaletteColor.BLACK, 1f, sampleStroke(10.0, 10.0))
        val planner = BackdropCachePlanner()
        val cam = Camera()

        // First render builds lower backdrop + top strokes
        val first = planner.plan(1, doc, cam, 1860, 2480, PaperTone.WHITE, PaperPattern.NONE, emptySet(), backingReady = false)
        assertTrue(first is BackdropCachePlanner.BackdropPlan.CompositeLowerAndTop)
        assertTrue((first as BackdropCachePlanner.BackdropPlan.CompositeLowerAndTop).updateLowerBackdrop)

        // Append a 4-way stroke batch on top layer -> O(1) AppendTopStrokes
        doc.addStrokeBatch(
            ProductBrush.PENCIL,
            PaletteColor.BLACK,
            1f,
            listOf(sampleStroke(50.0, 50.0), sampleStroke(-50.0, 50.0)),
        )
        val append = planner.plan(1, doc, cam, 1860, 2480, PaperTone.WHITE, PaperPattern.NONE, emptySet(), backingReady = true)
        assertEquals(BackdropCachePlanner.BackdropPlan.AppendTopStrokes(2, 4), append)
    }

    @Test fun multiLayerStrokeUndoReusesLowerBackdropWithoutReRasterizingFills() {
        val doc = SceneDocument()
        val l1 = doc.activeLayerId
        doc.addFill(WorldBounds(0.0, 0.0, 100.0, 100.0), PaletteColor.BLUE, mask, layerId = l1)
        doc.addStroke(ProductBrush.FINELINER, PaletteColor.BLACK, 1f, sampleStroke(0.0, 0.0), layerId = l1)
        val l2 = doc.addLayer("Top")!!.id
        doc.addFill(WorldBounds(20.0, 20.0, 120.0, 120.0), PaletteColor.GREEN, mask, layerId = l2)
        doc.addStroke(ProductBrush.PENCIL, PaletteColor.BLACK, 1f, sampleStroke(30.0, 30.0), layerId = l2)

        val planner = BackdropCachePlanner()
        val cam = Camera()
        planner.plan(1, doc, cam, 1860, 2480, PaperTone.WHITE, PaperPattern.NONE, emptySet(), backingReady = false)

        // Undo the top-layer stroke with damage bounds
        assertTrue(doc.undo())
        planner.recordDamage(doc.lastDamageBounds)
        val plan = planner.plan(1, doc, cam, 1860, 2480, PaperTone.WHITE, PaperPattern.NONE, emptySet(), backingReady = true)
        assertTrue(plan is BackdropCachePlanner.BackdropPlan.CompositeLowerAndTop)
        val comp = plan as BackdropCachePlanner.BackdropPlan.CompositeLowerAndTop
        assertFalse("Lower layers + top fills must NOT re-rasterize on top-layer stroke undo", comp.updateLowerBackdrop)
        assertNotNull(comp.topClipWorld)
    }

    @Test fun fullDamageNeverDowngradesToPartialDamage() {
        val doc = SceneDocument()
        doc.addFill(WorldBounds(0.0, 0.0, 100.0, 100.0), PaletteColor.RED, mask)
        doc.addStroke(ProductBrush.PENCIL, PaletteColor.BLACK, 1f, sampleStroke(10.0, 10.0))
        val planner = BackdropCachePlanner()
        val cam = Camera()
        planner.plan(1, doc, cam, 1860, 2480, PaperTone.WHITE, PaperPattern.NONE, emptySet(), backingReady = false)

        // Full invalidation followed by a small partial damage MUST stay full (clip == null)
        doc.undo()
        planner.recordDamage(null)
        planner.recordDamage(WorldBounds(0.0, 0.0, 10.0, 10.0))
        val plan = planner.plan(1, doc, cam, 1860, 2480, PaperTone.WHITE, PaperPattern.NONE, emptySet(), backingReady = true)
        assertTrue(plan is BackdropCachePlanner.BackdropPlan.CompositeLowerAndTop)
        assertNull((plan as BackdropCachePlanner.BackdropPlan.CompositeLowerAndTop).topClipWorld)
    }

    @Test fun fillUndoClipsLowerBackdropUpdateToDamageWhenViewportUnchanged() {
        val doc = SceneDocument()
        doc.addFill(WorldBounds(0.0, 0.0, 100.0, 100.0), PaletteColor.RED, mask)
        doc.addFill(WorldBounds(200.0, 200.0, 300.0, 300.0), PaletteColor.YELLOW, mask)
        val planner = BackdropCachePlanner()
        val cam = Camera()
        planner.plan(1, doc, cam, 1860, 2480, PaperTone.WHITE, PaperPattern.NONE, emptySet(), backingReady = false)

        assertTrue(doc.undo())
        planner.recordDamage(doc.lastDamageBounds)
        val plan = planner.plan(1, doc, cam, 1860, 2480, PaperTone.WHITE, PaperPattern.NONE, emptySet(), backingReady = true)
        assertTrue(plan is BackdropCachePlanner.BackdropPlan.CompositeLowerAndTop)
        val comp = plan as BackdropCachePlanner.BackdropPlan.CompositeLowerAndTop
        assertTrue(comp.updateLowerBackdrop)
        assertNotNull("Fill undo on same viewport should clip lower backdrop redraw to damage", comp.lowerClipWorld)
    }
}
