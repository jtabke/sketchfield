package org.sketchfield.core.document

import org.junit.Assert.*
import org.junit.Test
import org.sketchfield.core.geometry.LassoSelection
import org.sketchfield.core.ink.InkColor
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.StrokeSample

class PowerToolsTest {
    private fun p(x: Double, y: Double, pressure: Float = 0.5f) = StrokeSample(x, y, 10L, pressure)

    @Test fun groupUngroupAndLassoExpansionRespectActiveLayerAndUndoRedo() {
        val doc = StrokeDocument.restoreOrdered(0, 1, emptyList())
        val deltas = mutableListOf<StrokeDelta>()
        doc.recordEdits({ true }, deltas::add) {
            val a = doc.addStroke(listOf(p(0.0, 0.0), p(10.0, 0.0)))
            val b = doc.addStroke(listOf(p(100.0, 0.0), p(110.0, 0.0)))
            val c = doc.addStroke(listOf(p(200.0, 0.0), p(210.0, 0.0)))

            // Grouping fewer than 2 strokes is refused as a no-op.
            assertNull(doc.groupStrokes(emptySet()))
            assertNull(doc.groupStrokes(setOf(a.id)))
            assertEquals(3L, doc.revision)

            // Group a and b.
            val gid = doc.groupStrokes(setOf(a.id, b.id))
            assertNotNull(gid)
            assertTrue(gid!! > 0L)
            assertEquals(gid, doc[0].groupId)
            assertEquals(gid, doc[1].groupId)
            assertEquals(0L, doc[2].groupId)
            assertNotNull(doc.lastEditBounds)
            val groupDelta = deltas.last()
            assertTrue(groupDelta.inserts)
            assertEquals(listOf(a.id, b.id), groupDelta.touched.map { it.stroke.id })
            assertEquals(listOf(a.id, b.id), groupDelta.removed.map { it.stroke.id })
            assertTrue(groupDelta.nextId > gid)

            // Tap on a selects both a and b, not ungrouped c.
            assertEquals(setOf(a.id, b.id), LassoSelection.select(doc, listOf(p(5.0, 0.0)), tapRadius = 8.0))
            // Lasso around only b expands to include a, not c.
            val aroundB = listOf(p(90.0, -20.0), p(120.0, -20.0), p(120.0, 20.0), p(90.0, 20.0))
            assertEquals(setOf(a.id, b.id), LassoSelection.select(doc, aroundB, tapRadius = 8.0))
            // Tapping ungrouped c selects only c.
            assertEquals(setOf(c.id), LassoSelection.select(doc, listOf(p(205.0, 0.0)), tapRadius = 8.0))

            // Undo grouping restores groupId = 0L.
            doc.undo()
            assertEquals(0L, doc[0].groupId)
            assertEquals(0L, doc[1].groupId)
            assertEquals(setOf(a.id), LassoSelection.select(doc, listOf(p(5.0, 0.0)), tapRadius = 8.0))

            // Redo grouping restores gid.
            doc.redo()
            assertEquals(gid, doc[0].groupId)
            assertEquals(gid, doc[1].groupId)

            // Ungrouping clears groupId and supports Undo/Redo.
            assertFalse(doc.ungroupStrokes(setOf(c.id))) // Already ungrouped -> no-op.
            assertTrue(doc.ungroupStrokes(setOf(a.id, b.id)))
            assertEquals(0L, doc[0].groupId)
            assertEquals(0L, doc[1].groupId)
            doc.undo()
            assertEquals(gid, doc[0].groupId)
            assertEquals(gid, doc[1].groupId)
            doc.redo()
            assertEquals(0L, doc[0].groupId)
            assertEquals(0L, doc[1].groupId)
        }
        assertTrue(deltas.zipWithNext().all { (x, y) -> x.revision == y.base })
    }

    @Test fun groupIdPreservedThroughTransformsRestylePartialEraseAndRemappedOnDuplicate() {
        val doc = StrokeDocument()
        val a = doc.addStroke(listOf(p(0.0, 0.0), p(30.0, 0.0), p(60.0, 0.0)))
        val b = doc.addStroke(listOf(p(0.0, 20.0), p(60.0, 20.0)))
        val c = doc.addStroke(listOf(p(0.0, 50.0), p(20.0, 50.0)))
        val gid = checkNotNull(doc.groupStrokes(setOf(a.id, b.id)))

        // Transform preserves groupId.
        assertTrue(doc.transformStrokes(setOf(a.id, b.id), dx = 10.0, dy = 5.0))
        assertEquals(gid, doc[0].groupId)
        assertEquals(gid, doc[1].groupId)

        // Restyle preserves groupId.
        assertTrue(doc.restyleStrokes(setOf(a.id, b.id), color = InkColor.BLUE, size = PenSize.THICK))
        assertEquals(gid, doc[0].groupId)
        assertEquals(gid, doc[1].groupId)

        // PartialEraser preserves groupId on clipped stroke.
        val eraser = PartialEraser(doc, radius = 4.0)
        eraser.moveTo(40.0, 5.0)
        assertTrue(eraser.commit())
        assertEquals(gid, doc[0].groupId)
        assertTrue(doc[0].breaks.isNotEmpty())

        // Duplicate remaps source groupId to a fresh independent groupId, keeping ungrouped at 0L.
        val copies = doc.duplicateStrokes(setOf(a.id, b.id, c.id), dx = 100.0, dy = 0.0)
        assertEquals(3, copies.size)
        val newGid = copies[0].groupId
        assertTrue(newGid > 0L)
        assertNotEquals(gid, newGid)
        assertEquals(newGid, copies[1].groupId)
        assertEquals(0L, copies[2].groupId)
        // Originals keep their original groupId.
        assertEquals(gid, doc[0].groupId)
        assertEquals(gid, doc[1].groupId)
        // Single Undo removes all 3 duplicated strokes atomically.
        assertEquals(6, doc.strokeCount)
        doc.undo()
        assertEquals(3, doc.strokeCount)
        doc.redo()
        assertEquals(6, doc.strokeCount)
        assertEquals(newGid, doc[3].groupId)
        assertEquals(newGid, doc[4].groupId)
    }

    @Test fun flipHorizontalAndVerticalMirrorAboutCombinedCenterAndUndo() {
        for (origin in listOf(0.0, 1e9, -1e9)) {
            val doc = StrokeDocument()
            val s1 = doc.addStroke(listOf(p(origin + 0.0, origin + 0.0), p(origin + 10.0, origin + 0.0)))
            val s2 = doc.addStroke(listOf(p(origin + 30.0, origin + 20.0), p(origin + 40.0, origin + 40.0)))
            val gid = checkNotNull(doc.groupStrokes(setOf(s1.id, s2.id)))
            val bounds = LassoSelection.boundsOf(listOf(doc[0], doc[1]))!!
            val cx = bounds.left + (bounds.right - bounds.left) * 0.5
            val cy = bounds.top + (bounds.bottom - bounds.top) * 0.5

            assertTrue(doc.flipStrokes(setOf(s1.id, s2.id), horizontal = true))
            assertEquals(cx - ((origin + 0.0) - cx), doc[0].x(0), 1e-6)
            assertEquals(origin + 0.0, doc[0].y(0), 1e-6)
            assertEquals(cx - ((origin + 40.0) - cx), doc[1].x(1), 1e-6)
            assertEquals(origin + 40.0, doc[1].y(1), 1e-6)
            assertEquals(gid, doc[0].groupId)
            assertEquals(gid, doc[1].groupId)
            assertNotNull(doc.lastEditBounds)

            // Flip vertical.
            assertTrue(doc.flipStrokes(setOf(s1.id, s2.id), horizontal = false))
            assertEquals(cy - ((origin + 0.0) - cy), doc[0].y(0), 1e-6)
            assertEquals(cy - ((origin + 40.0) - cy), doc[1].y(1), 1e-6)

            // Undo both flips restores original coordinates.
            doc.undo()
            doc.undo()
            assertEquals(origin + 0.0, doc[0].x(0), 1e-6)
            assertEquals(origin + 0.0, doc[0].y(0), 1e-6)
            assertEquals(origin + 40.0, doc[1].x(1), 1e-6)
            assertEquals(origin + 40.0, doc[1].y(1), 1e-6)
        }

        // Non-finite pivot returns null from LassoSelection.flip.
        val sample = Stroke(1L, listOf(p(1.0, 2.0)))
        assertNull(LassoSelection.flip(sample, Double.NaN, 0.0, horizontal = true))
        assertNull(LassoSelection.flip(sample, 0.0, Double.POSITIVE_INFINITY, horizontal = false))
    }

    @Test fun pasteStrokesRemapsGroupsRespectsLimitsAndMaintainsOrderedStoreInvariants() {
        val src = StrokeDocument()
        val a = src.addStroke(
            listOf(p(0.0, 0.0), p(10.0, 5.0), p(20.0, 10.0)),
            size = PenSize.THICK,
            style = InkStyle.BRUSH,
            color = InkColor.PURPLE,
            breaks = setOf(2),
            widthScale = 0.5f,
        )
        val b = src.addStroke(listOf(p(5.0, 5.0), p(15.0, 15.0)), color = InkColor.TEAL)
        val c = src.addStroke(listOf(p(30.0, 30.0)))
        val srcGid = checkNotNull(src.groupStrokes(setOf(a.id, b.id)))
        val blueprints = listOf(src[0].toBlueprint(), src[1].toBlueprint(), src[2].toBlueprint())
        assertEquals(srcGid, blueprints[0].groupId)
        assertEquals(srcGid, blueprints[1].groupId)
        assertEquals(0L, blueprints[2].groupId)

        val dst = StrokeDocument.restoreOrdered(0, 1, emptyList())
        val deltas = mutableListOf<StrokeDelta>()
        dst.recordEdits({ true }, deltas::add) {
            // Respects maxStrokes limit.
            assertEquals(emptyList<Long>(), dst.pasteStrokes(blueprints, dx = 50.0, dy = -10.0, maxStrokes = 2))
            assertEquals(0, dst.strokeCount)
            assertEquals(0L, dst.revision)

            // Paste into dst.
            val pastedIds = dst.pasteStrokes(blueprints, dx = 50.0, dy = -10.0)
            assertEquals(3, pastedIds.size)
            assertEquals(3, dst.strokeCount)
            assertEquals(50.0, dst[0].x(0), 1e-9)
            assertEquals(-10.0, dst[0].y(0), 1e-9)
            assertEquals(PenSize.THICK, dst[0].size)
            assertEquals(InkStyle.BRUSH, dst[0].style)
            assertEquals(InkColor.PURPLE, dst[0].color)
            assertEquals(setOf(2), dst[0].breaks)
            assertEquals(0.5f, dst[0].widthScale, 0f)

            val pastedGid = dst[0].groupId
            assertTrue(pastedGid > 0L)
            assertEquals(pastedGid, dst[1].groupId)
            assertEquals(0L, dst[2].groupId)

            // Verify ordered-store invariants: revision >= nextId - 1, unique strictly increasing orders < revision.
            val delta = deltas.single()
            assertTrue(delta.inserts)
            assertEquals(3, delta.touched.size)
            assertTrue(delta.nextId - 1 <= delta.revision)
            val orders = delta.touched.map { it.order }
            assertTrue(orders.zipWithNext().all { (o1, o2) -> o1 < o2 })
            assertTrue(orders.all { it in 0 until delta.revision })

            // Subsequent addStroke gets a strictly greater order key.
            val extra = dst.addStroke(listOf(p(1.0, 1.0)))
            assertTrue(deltas.last().touched.single().order > orders.last())

            // restoreOrdered succeeds on the full persisted state!
            val allPlaced = delta.touched + deltas.last().touched
            val restored = StrokeDocument.restoreOrdered(dst.revision, dst.snapshot().nextId, allPlaced)
            assertEquals(4, restored.strokeCount)
            assertEquals(extra.id, restored[3].id)
            assertEquals(pastedGid, restored[0].groupId)

            // Undo removes extra, then ONE Undo removes all 3 pasted strokes!
            dst.undo()
            assertEquals(3, dst.strokeCount)
            dst.undo()
            assertEquals(0, dst.strokeCount)
            dst.redo()
            assertEquals(3, dst.strokeCount)
            assertEquals(pastedIds, listOf(dst[0].id, dst[1].id, dst[2].id))
        }
        assertTrue(deltas.zipWithNext().all { (x, y) -> x.revision == y.base })

        // Locked active layer refuses paste.
        dst.setLayerLocked(dst.activeLayerId, true)
        assertEquals(emptyList<Long>(), dst.pasteStrokes(blueprints, 0.0, 0.0))
    }

    @Test fun documentTextCrudValidationHitTestLayerDeletionAndUndoRedo() {
        // Validation checks.
        assertThrows(IllegalArgumentException::class.java) { DocumentText(0L, 1L, 0.0, 0.0, "hi") }
        assertThrows(IllegalArgumentException::class.java) { DocumentText(1L, 1L, Double.NaN, 0.0, "hi") }
        assertThrows(IllegalArgumentException::class.java) { DocumentText(1L, 1L, 0.0, 0.0, "   ") }
        assertThrows(IllegalArgumentException::class.java) {
            DocumentText(1L, 1L, 0.0, 0.0, "a".repeat(DocumentText.MAX_LENGTH + 1))
        }
        assertThrows(IllegalArgumentException::class.java) { DocumentText(1L, 1L, 0.0, 0.0, "hi", fontSize = 7.9f) }
        assertThrows(IllegalArgumentException::class.java) { DocumentText(1L, 1L, 0.0, 0.0, "hi", fontSize = 120.1f) }

        val doc = StrokeDocument.restoreOrdered(0, 1, emptyList())
        val deltas = mutableListOf<StrokeDelta>()
        doc.recordEdits({ true }, deltas::add) {
            // Invalid addText calls return null without advancing revision.
            assertNull(doc.addText(0.0, 0.0, "   "))
            assertNull(doc.addText(0.0, 0.0, "hi", fontSize = 4f))
            assertNull(doc.addText(Double.NaN, 0.0, "hi"))
            assertEquals(0L, doc.revision)

            val t1 = checkNotNull(doc.addText(10.0, 20.0, "Hello\nWorld", fontSize = 24f, color = InkColor.BLUE))
            assertEquals(1, doc.textCount)
            assertEquals(t1, doc.text(t1.id))
            assertEquals(listOf(t1), deltas.last().texts!!.upsert)
            assertEquals(emptyList<Long>(), deltas.last().texts!!.delete)
            assertNotNull(doc.sceneBounds())

            // Hit test finds t1 at anchor and inside bounds, misses far away.
            assertEquals(t1, doc.textAt(10.0, 20.0))
            assertEquals(t1, doc.textAt(30.0, 40.0))
            assertNull(doc.textAt(500.0, 500.0))

            // Add overlapping second text on same layer: topmost (higher ID) wins textAt.
            val t2 = checkNotNull(doc.addText(12.0, 22.0, "Top", fontSize = 20f, color = InkColor.RED))
            assertEquals(t2, doc.textAt(15.0, 25.0))
            assertEquals(listOf(t1, t2), doc.visibleTexts(0.0, 0.0, 200.0, 200.0))

            // Update text, fontSize, color + no-op check + Undo/Redo.
            assertFalse(doc.updateText(t1.id, text = "Hello\nWorld", fontSize = 24f, color = InkColor.BLUE))
            assertFalse(doc.updateText(t1.id, text = "   "))
            assertFalse(doc.updateText(t1.id, fontSize = 200f))
            assertTrue(doc.updateText(t1.id, text = "Updated", fontSize = 32f, color = InkColor.GREEN))
            assertEquals("Updated", doc.text(t1.id)!!.text)
            assertEquals(32f, doc.text(t1.id)!!.fontSize, 0f)
            assertEquals(InkColor.GREEN, doc.text(t1.id)!!.color)
            doc.undo()
            assertEquals("Hello\nWorld", doc.text(t1.id)!!.text)
            doc.redo()
            assertEquals("Updated", doc.text(t1.id)!!.text)

            // Move text + Undo/Redo.
            assertFalse(doc.moveText(t1.id, 0.0, 0.0))
            assertTrue(doc.moveText(t1.id, 100.0, -50.0))
            assertEquals(110.0, doc.text(t1.id)!!.x, 1e-9)
            assertEquals(-30.0, doc.text(t1.id)!!.y, 1e-9)
            doc.undo()
            assertEquals(10.0, doc.text(t1.id)!!.x, 1e-9)

            // Remove text + Undo/Redo.
            assertTrue(doc.removeText(t2.id))
            assertNull(doc.text(t2.id))
            assertEquals(1, doc.textCount)
            assertEquals(listOf(t2.id), deltas.last().texts!!.delete)
            doc.undo()
            assertEquals(t2, doc.text(t2.id))
            assertEquals(2, doc.textCount)
            assertEquals(listOf(t2), deltas.last().texts!!.upsert)

            // Layer deletion removes layer texts and Undo restores them.
            doc.addLayer("Labels")
            val labelsLayer = doc.activeLayerId
            val t3 = checkNotNull(doc.addText(300.0, 300.0, "Diagram Label"))
            assertEquals(3, doc.textCount)
            assertEquals(t3, doc.textAt(305.0, 305.0))
            // Hidden layer hides text from visibleTexts, textAt, and sceneBounds.
            doc.setLayerVisible(labelsLayer, false)
            assertNull(doc.textAt(305.0, 305.0))
            assertFalse(doc.visibleTexts(250.0, 250.0, 500.0, 500.0).any { it.id == t3.id })
            doc.setLayerVisible(labelsLayer, true)

            val snapBeforeDelete = doc.snapshot()
            assertEquals(3, snapBeforeDelete.texts.size)

            doc.deleteLayer(labelsLayer)
            assertNull(doc.text(t3.id))
            assertEquals(2, doc.textCount)
            assertEquals(listOf(t3.id), deltas.last().texts!!.delete)

            doc.undo()
            assertEquals(t3, doc.text(t3.id))
            assertEquals(3, doc.textCount)
            assertEquals(listOf(t3), deltas.last().texts!!.upsert)

            // RestoreOrdered roundtrip with texts.
            val snap = doc.snapshot()
            val restored = StrokeDocument.restoreOrdered(snap.revision, snap.nextId, emptyList(), snap.layers, snap.images, snap.texts)
            assertEquals(snap.texts, restored.texts())
        }
        assertTrue(deltas.zipWithNext().all { (x, y) -> x.revision == y.base })

        // Refusal does not mutate text state or allocator.
        val revBefore = doc.revision
        val nextBefore = doc.snapshot().nextId
        assertFalse(doc.recordEdits({ false }, { error("Not applied") }) { it.addText(0.0, 0.0, "Refused") })
        assertEquals(revBefore, doc.revision)
        assertEquals(nextBefore, doc.snapshot().nextId)
        assertEquals(3, doc.textCount)
    }

    @Test fun textLimitEnforcedAtMaxTexts() {
        val doc = StrokeDocument()
        repeat(DocumentText.MAX_TEXTS) { i ->
            assertNotNull(doc.addText(i.toDouble(), 0.0, "T$i"))
        }
        assertFalse(doc.canAddText)
        assertNull(doc.addText(0.0, 0.0, "Overflow"))
        assertEquals(DocumentText.MAX_TEXTS, doc.textCount)
    }

    @Test fun templateSnapshotKeepsAllOrLockedLayersOnly() {
        val doc = StrokeDocument()
        val bgLayer = doc.activeLayerId
        doc.addStroke(listOf(p(0.0, 0.0), p(50.0, 0.0)))
        doc.addText(10.0, 10.0, "Title Block")
        doc.setLayerLocked(bgLayer, true)

        doc.addLayer("Notes")
        doc.addStroke(listOf(p(0.0, 20.0), p(80.0, 20.0)))
        doc.addText(10.0, 40.0, "Scratch Note")

        val full = doc.templateSnapshot(keepOnlyLockedLayers = false)
        assertEquals(2, full.layers.size)
        assertEquals(2, full.strokes.size)
        assertEquals(2, full.texts.size)

        val lockedOnly = doc.templateSnapshot(keepOnlyLockedLayers = true)
        assertEquals(2, lockedOnly.layers.size)
        assertEquals(1, lockedOnly.strokes.size)
        assertEquals(bgLayer, lockedOnly.strokes[0].layerId)
        assertEquals(1, lockedOnly.texts.size)
        assertEquals("Title Block", lockedOnly.texts[0].text)
    }

    @Test fun addStrokeBatchCommitsAndUndoesSymmetryPairAtomically() {
        val doc = StrokeDocument()
        val pair = doc.addStrokeBatch(
            listOf(
                listOf(p(10.0, 20.0), p(30.0, 40.0)),
                listOf(p(90.0, 20.0), p(70.0, 40.0)),
            ),
            size = PenSize.MEDIUM,
            style = InkStyle.PEN,
            color = InkColor.BLUE,
        )
        assertEquals(2, pair.size)
        assertEquals(2, doc.strokeCount)
        doc.undo()
        assertEquals(0, doc.strokeCount)
        doc.redo()
        assertEquals(2, doc.strokeCount)
    }

    @Test fun duplicateMergeDownClearLayerAndReorderStrokesRoundTripUndoAndDeltas() {
        val doc = StrokeDocument.restoreOrdered(0L, 1L, emptyList())
        val deltas = ArrayList<StrokeDelta>()
        fun rec(block: (StrokeDocument) -> Unit) {
            assertTrue(doc.recordEdits({ true }, deltas::add, block))
        }

        val baseId = doc.activeLayerId
        var s1Id = 0L
        var s2Id = 0L
        rec {
            s1Id = it.addStroke(listOf(p(0.0, 0.0), p(10.0, 0.0))).id
            s2Id = it.addStroke(listOf(p(0.0, 10.0), p(10.0, 10.0))).id
            it.addText(5.0, 5.0, "Base Label")
        }

        // Bring bottom stroke s1 to front, then send back, verify painter order & undo.
        rec { assertTrue(it.reorderStrokes(setOf(s1Id), toFront = true)) }
        assertEquals(listOf(s2Id, s1Id), doc.visibleStrokes().map { it.id })
        rec { it.undo() }
        assertEquals(listOf(s1Id, s2Id), doc.visibleStrokes().map { it.id })
        rec { assertTrue(it.reorderStrokes(setOf(s2Id), toFront = false)) }
        assertEquals(listOf(s2Id, s1Id), doc.visibleStrokes().map { it.id })

        // Duplicate base layer: copies strokes and text onto fresh layer right above.
        var dupLayerId = 0L
        rec {
            val dup = checkNotNull(it.duplicateLayer(baseId))
            dupLayerId = dup.id
        }
        assertEquals(2, doc.layers.size)
        assertEquals(4, doc.strokeCount)
        assertEquals(2, doc.textCount)
        assertEquals(dupLayerId, doc.activeLayerId)

        // Merge duplicated layer down into base layer in one atomic Undo step.
        rec { assertTrue(it.mergeLayerDown(dupLayerId)) }
        assertEquals(1, doc.layers.size)
        assertEquals(4, doc.strokeCount)
        assertEquals(2, doc.textCount)
        assertTrue(doc.visibleStrokes().all { it.layerId == baseId })

        // Undo merge restores both layers and original layer assignments.
        rec { it.undo() }
        assertEquals(2, doc.layers.size)
        assertEquals(2, doc.visibleStrokes().count { it.layerId == dupLayerId })

        // Clear duplicated layer removes only its content and undoes cleanly.
        rec { assertTrue(it.clearLayer(dupLayerId)) }
        assertEquals(2, doc.layers.size)
        assertEquals(2, doc.strokeCount)
        assertEquals(1, doc.textCount)
        rec { it.undo() }
        assertEquals(4, doc.strokeCount)
        assertEquals(2, doc.textCount)

        // Delta revision chain is strictly contiguous.
        assertTrue(deltas.zipWithNext().all { (a, b) -> a.revision == b.base })
    }
}
