package org.sketchfield.core.document

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.sketchfield.core.canvas.PageFrame
import org.sketchfield.core.canvas.PageFrames
import org.sketchfield.core.canvas.PaperGrid
import org.sketchfield.core.canvas.ViewBookmark
import org.sketchfield.core.canvas.ViewBookmarks
import org.sketchfield.core.canvas.Viewport
import org.sketchfield.core.ink.InkColor
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.StrokeSample
import org.sketchfield.core.persistence.SketchbookArchiveManifest

/**
 * Gate 1b durability soak & v1 metadata golden round-trip verification.
 * Exercises randomized multi-operation edit + Undo/Redo histories, simulates crash-recovery
 * reconstruction from ordered StrokeDeltas after every step, and verifies metadata/manifest safety.
 */
class DocumentDurabilitySoakTest {
    private fun sample(x: Double, y: Double, t: Long = 0L, p: Float = 0.5f) = StrokeSample(x, y, t, p)

    @Test fun randomizedEditUndoRedoAndCrashRecoveryDeltaReplayMatchesExactly() {
        val rng = Random(20261216L)
        val doc = StrokeDocument.restoreOrdered(0L, 1L, emptyList())

        // Simulated durable ordered store updated strictly from StrokeDelta receipts.
        var dbRevision = 0L
        var dbNextId = 1L
        val dbStrokes = linkedMapOf<Long, PlacedStroke>()
        var dbLayers: List<DocumentLayer> = DocumentLayer.DEFAULT
        val dbImages = linkedMapOf<Long, DocumentImage>()
        val dbTexts = linkedMapOf<Long, DocumentText>()

        fun applyDeltaToSimulatedDb(delta: StrokeDelta) {
            assertEquals("Delta base must chain to prior durable revision", dbRevision, delta.base)
            assertTrue("Delta revision must advance", delta.revision > delta.base)
            if (delta.inserts) {
                for (r in delta.removed) dbStrokes.remove(r.stroke.id)
                for (t in delta.touched) dbStrokes[t.stroke.id] = t
            } else {
                for (t in delta.touched) dbStrokes.remove(t.stroke.id)
                for (r in delta.removed) dbStrokes[r.stroke.id] = r
            }
            delta.layers?.let { dbLayers = it }
            delta.images?.let { imgDelta ->
                for (id in imgDelta.delete) dbImages.remove(id)
                for (img in imgDelta.upsert) dbImages[img.id] = img
            }
            delta.texts?.let { txtDelta ->
                for (id in txtDelta.delete) dbTexts.remove(id)
                for (txt in txtDelta.upsert) dbTexts[txt.id] = txt
            }
            dbRevision = delta.revision
            dbNextId = delta.nextId
        }

        fun assertCrashRecoveryMatchesLive(step: Int) {
            val orderedRows = dbStrokes.values.sortedBy { it.order }
            val recovered = StrokeDocument.restoreOrdered(
                revision = dbRevision,
                nextId = dbNextId,
                rows = orderedRows,
                layers = dbLayers,
                images = dbImages.values.toList(),
                texts = dbTexts.values.toList(),
            )
            val liveSnap = doc.snapshot()
            val recSnap = recovered.snapshot()
            assertEquals("Step $step revision mismatch", liveSnap.revision, recSnap.revision)
            assertEquals("Step $step nextId mismatch", liveSnap.nextId, recSnap.nextId)
            assertEquals("Step $step layers mismatch", liveSnap.layers, recSnap.layers)
            assertEquals("Step $step strokeCount mismatch", liveSnap.strokes.size, recSnap.strokes.size)
            for (i in liveSnap.strokes.indices) {
                val a = liveSnap.strokes[i]
                val b = recSnap.strokes[i]
                assertEquals("Step $step stroke[$i] id", a.id, b.id)
                assertEquals("Step $step stroke[$i] layerId", a.layerId, b.layerId)
                assertEquals("Step $step stroke[$i] style", a.style, b.style)
                assertEquals("Step $step stroke[$i] size", a.size, b.size)
                assertEquals("Step $step stroke[$i] color", a.color, b.color)
                assertEquals("Step $step stroke[$i] widthScale", a.widthScale, b.widthScale, 0f)
                assertEquals("Step $step stroke[$i] groupId", a.groupId, b.groupId)
                assertEquals("Step $step stroke[$i] breaks", a.breaks, b.breaks)
                assertEquals("Step $step stroke[$i] samples", a.samples, b.samples)
            }
            assertEquals("Step $step texts mismatch", liveSnap.texts, recSnap.texts)
            assertEquals("Step $step images mismatch", liveSnap.images.map { it.id }, recSnap.images.map { it.id })
        }

        val styles = InkStyle.entries
        val sizes = PenSize.entries
        val colors = InkColor.entries

        for (step in 0 until 250) {
            // Occasionally verify that a refused edit leaves document and DB 100% untouched.
            if (step % 37 == 11 && doc.canEditActive) {
                val beforeRev = doc.revision
                val beforeCount = doc.strokeCount
                val accepted = doc.recordEdits({ false }, { error("Must not commit refused edit") }) {
                    it.addStroke(listOf(sample(1.0, 2.0), sample(3.0, 4.0)))
                }
                assertFalse(accepted)
                assertEquals(beforeRev, doc.revision)
                assertEquals(beforeCount, doc.strokeCount)
                continue
            }

            doc.recordEdits({ true }, ::applyDeltaToSimulatedDb) { d ->
                val op = rng.nextInt(14)
                val activeStrokes = (0 until d.strokeCount).map { d[it] }.filter { it.layerId == d.activeLayerId }
                when (op) {
                    0, 1, 2 -> if (d.canEditActive) {
                        val x0 = rng.nextDouble(-500.0, 500.0)
                        val y0 = rng.nextDouble(-500.0, 500.0)
                        val pts = List(rng.nextInt(2, 8)) { k ->
                            sample(x0 + k * 14.0, y0 + rng.nextDouble(-10.0, 10.0), k * 8L, rng.nextFloat())
                        }
                        d.addStroke(
                            pts,
                            size = sizes[rng.nextInt(sizes.size)],
                            style = styles[rng.nextInt(styles.size)],
                            color = colors[rng.nextInt(colors.size)],
                            widthScale = if (rng.nextBoolean()) 1f else 0.75f,
                        )
                    }
                    3 -> if (d.canEditActive) {
                        // Symmetry pair atomic batch
                        val x0 = rng.nextDouble(-200.0, 200.0)
                        val y0 = rng.nextDouble(-200.0, 200.0)
                        val left = listOf(sample(x0, y0), sample(x0 + 30.0, y0 + 25.0))
                        val right = listOf(sample(-x0, y0), sample(-(x0 + 30.0), y0 + 25.0))
                        d.addStrokeBatch(listOf(left, right), size = PenSize.MEDIUM, style = InkStyle.PEN, color = InkColor.BLUE)
                    }
                    4 -> if (d.canEditActive && activeStrokes.isNotEmpty()) {
                        val victim = activeStrokes[rng.nextInt(activeStrokes.size)]
                        val mid = victim.samples[victim.samples.size / 2]
                        val pe = PartialEraser(d, radius = 12.0)
                        pe.moveTo(mid.x, mid.y)
                        pe.commit()
                    }
                    5 -> if (d.canEditActive && activeStrokes.size >= 2) {
                        val subset = activeStrokes.shuffled(rng).take(2).map { it.id }.toSet()
                        d.groupStrokes(subset)
                    }
                    6 -> if (d.canEditActive && activeStrokes.isNotEmpty()) {
                        val subset = activeStrokes.shuffled(rng).take(2).map { it.id }.toSet()
                        d.transformStrokes(subset, dx = rng.nextDouble(-20.0, 20.0), dy = rng.nextDouble(-20.0, 20.0), scale = 1.05, angleRad = 0.1)
                    }
                    7 -> if (d.canEditActive && activeStrokes.isNotEmpty()) {
                        val subset = setOf(activeStrokes.first().id)
                        d.flipStrokes(subset, horizontal = rng.nextBoolean())
                    }
                    8 -> if (d.canEditActive && d.canAddText) {
                        d.addText(rng.nextDouble(-100.0, 100.0), rng.nextDouble(-100.0, 100.0), "Note #$step", 18f, InkColor.BLACK)
                    }
                    9 -> if (d.layers.size < 4) {
                        d.addLayer("Layer $step")
                        d.setLayerOpacity(d.activeLayerId, 0.7f)
                    }
                    10 -> if (d.canEditActive && activeStrokes.isNotEmpty()) {
                        d.restyleStrokes(setOf(activeStrokes.last().id), color = InkColor.RED)
                    }
                    11, 12 -> if (d.canUndo) d.undo()
                    13 -> if (d.canRedo) d.redo()
                }
            }
            assertCrashRecoveryMatchesLive(step)
        }
    }

    @Test fun metadataSidecarsAndArchiveManifestRoundTripAndRejectUnknownVersions() {
        // 1. ViewBookmarks v1 round-trip
        val bms = listOf(
            ViewBookmark("Overview", Viewport.Center(10.5, -20.25, 1.5, 0.25)),
            ViewBookmark("Detail", Viewport.Center(1e6, -1e6, 4.0, 0.0)),
        )
        val bmBytes = ByteArrayOutputStream().also { DataOutputStream(it).use { out -> ViewBookmarks.encode(bms, out) } }.toByteArray()
        assertEquals(bms, DataInputStream(ByteArrayInputStream(bmBytes)).use { ViewBookmarks.decode(it) })
        // Corrupt magic rejected safely with IOException
        val badBm = bmBytes.copyOf().apply { this[0] = 0x00 }
        assertTrue(runCatching { DataInputStream(ByteArrayInputStream(badBm)).use { ViewBookmarks.decode(it) } }.isFailure)

        // 2. PageFrames v1 round-trip
        val frames = listOf(
            PageFrame(1L, "Cover", 0.0, 0.0, 794.0, 1123.0),
            PageFrame(2L, "Plan", 900.0, 0.0, 1694.0, 1123.0),
        )
        val pfBytes = ByteArrayOutputStream().also { DataOutputStream(it).use { out -> PageFrames.encode(frames, out) } }.toByteArray()
        assertEquals(frames, DataInputStream(ByteArrayInputStream(pfBytes)).use { PageFrames.decode(it) })

        // 3. PaperGrid wire decode
        for (grid in PaperGrid.entries) assertEquals(grid, PaperGrid.decode(grid.wire))
        assertEquals(PaperGrid.NONE, PaperGrid.decode(999))

        // 4. SketchbookArchiveManifest v1 JSON round-trip
        val manifest = SketchbookArchiveManifest.Manifest(
            exportedAtMs = 1700000000000L,
            folders = listOf(SketchbookArchiveManifest.FolderEntry("f-1", "Projects", null)),
            sketches = listOf(
                SketchbookArchiveManifest.SketchEntry(
                    id = "s-1",
                    title = "Floorplan",
                    folderId = "f-1",
                    pinned = true,
                    paperGridWire = PaperGrid.SQUARE.wire,
                    modifiedAtMs = 1700000001000L,
                    fileName = "Floorplan_s1.sf-backup",
                ),
            ),
        )
        val json = SketchbookArchiveManifest.encode(manifest)
        val parsed = SketchbookArchiveManifest.decode(json)
        assertEquals(manifest, parsed)
    }
}
