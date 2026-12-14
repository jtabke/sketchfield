package org.sketchfield.prototype.backup

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.sketchfield.core.document.ImageAsset
import org.sketchfield.core.document.ImageBounds
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.document.StrokeEraser
import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.ink.StrokeSample
import org.sketchfield.prototype.checkpoint.Draft0
import org.sketchfield.prototype.checkpoint.PrototypeCheckpoint as Checkpoint
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.zip.CRC32

class PortableBackupTest {
    @get:Rule val temp = TemporaryFolder()
    private val golden get() = checkNotNull(javaClass.getResourceAsStream("/far-ramp.sf-backup")).use { it.readBytes() }
    private val ramp = listOf(StrokeSample(1e9, -1e9, 8_000_000_000, -0.25f),
        StrokeSample(1e9 + 0.125, -1e9 - 0.375, 8_000_000_000, 0.5f),
        StrokeSample(1e9 + 0.875, -1e9 - 0.625, 8_000_000_017, 1.25f))
    private val farDot = listOf(StrokeSample(-1e9 - 0.125, 1e9 + 0.25, 42, 1.25f))

    @Test fun exportedEditedDocumentMatchesIndependentFixtureAndRestoresAsAnEditableCopy() {
        val original = temp.newFolder().toPath()
        val copy = temp.newFolder().toPath()
        val backup = temp.newFile().toPath()
        val doc = StrokeDocument()
        doc.addStroke(ramp)
        doc.addStroke(listOf(StrokeSample(2.0, 0.0, 9, -0.0f)))
        doc.addStroke(farDot)
        doc.addStroke(listOf(StrokeSample(5.0, 0.0, 10, 1f)))
        val eraser = StrokeEraser(doc, 1.0)
        eraser.moveTo(0.0, 0.0)
        eraser.moveTo(8.0, 0.0)
        assertTrue(eraser.commit())
        doc.undo()
        doc.redo()
        val receipt = Checkpoint.save(original, null, doc.snapshot())
        PortableBackup.export(original, receipt, { Files.newInputStream(backup) }, { Files.newOutputStream(backup) })
        assertArrayEquals(golden, Files.readAllBytes(backup))
        doc.addStroke(farDot) // Diverge: importing must NOT roll this original back to revision 7.
        Checkpoint.save(original, receipt, doc.snapshot())
        val before = Files.readAllBytes(original.resolve(Checkpoint.NAME))

        assertEquals(7L, PortableBackup.restore(copy) { Files.newInputStream(backup) })
        val recovered = Checkpoint.recover(copy)!!
        assertEquals(7L, recovered.revision)
        assertFalse(recovered.canUndo || recovered.canRedo)
        assertEquals(listOf(1L, 3L), recovered.snapshot().strokes.map { it.id })
        assertEquals(ramp, recovered[0].samples)
        assertEquals(farDot, recovered[1].samples)
        val widths = mutableListOf<Float>()
        BasicPen.replay(recovered[0].samples, dot = { p, w -> assertEquals(ramp[0], p); widths.add(w) },
            segment = { a, b, w -> assertEquals(ramp[widths.size - 1], a); assertEquals(ramp[widths.size], b); widths.add(w) })
        assertEquals(listOf(2f, 4f, 6f), widths)
        assertEquals(5L, recovered.addStroke(ramp).id) // Erased ID 4 stays allocated.
        Checkpoint.save(copy, 7L, recovered.snapshot())
        assertThrows(PortableBackup.Occupied::class.java) { PortableBackup.restore(copy) { error("Must not open") } }
        assertEquals(8L, Checkpoint.recover(copy)!!.revision)
        assertArrayEquals(golden, Files.readAllBytes(backup))
        assertArrayEquals(before, Files.readAllBytes(original.resolve(Checkpoint.NAME)))
    }

    @Test fun unknownMalformedTruncatedAndOversizeBackupsNeverPublish() {
        val copy = temp.newFolder().toPath()
        val good = golden
        fun altered(edit: ByteBuffer.() -> Unit) = good.copyOf().also { bytes ->
            val buf = ByteBuffer.wrap(bytes)
            buf.edit()
            buf.putInt(bytes.size - 4, CRC32().apply { update(bytes, 0, bytes.size - 4) }.value.toInt())
        }
        val unknown = altered { putInt(4, 99) }
        assertThrows(Draft0.UnsupportedVersion::class.java) { PortableBackup.restore(copy) { unknown.inputStream() } }
        for (bad in listOf(good.copyOf(0), good.copyOf(53), good.copyOf(good.size - 1), good + 0,
            good.copyOf().apply { this[lastIndex]++ }, altered { putInt(0, 12) },
            altered { putDouble(40, Double.NaN) }, altered { putLong(124, 1L) }, // Duplicate ID.
            altered { putLong(8, Long.MAX_VALUE) })) {
            assertThrows(IOException::class.java) { PortableBackup.restore(copy) { bad.inputStream() } }
            assertNull(Checkpoint.recover(copy))
        }
        for ((bytes, reason) in listOf(altered { putInt(24, Int.MAX_VALUE) } to "stroke count",
            altered { putInt(36, Int.MAX_VALUE) } to "sample count",
            altered { putInt(132, 1_000_000) } to "sample count")) { // Cumulative across both records.
            val e = assertThrows(IOException::class.java) { PortableBackup.restore(copy) { bytes.inputStream() } }
            assertTrue("Rejected for the wrong reason: $e", reason in e.message.orEmpty())
            assertNull(Checkpoint.recover(copy))
        }
        assertEquals(7L, PortableBackup.restore(copy) { good.inputStream() })
    }

    @Test fun styledBackupKeepsRawPressureAndContourBreaks() {
        val size = org.sketchfield.core.ink.PenSize.THICK
        val stroke = org.sketchfield.core.document.Stroke(1, ramp, size, setOf(2))
        val doc = StrokeDocument(1, 2, listOf(stroke))
        val backup = ByteArrayOutputStream()
        PortableBackup.export(doc.snapshot(), { backup.toByteArray().inputStream() }, { backup })
        assertEquals(1, ByteBuffer.wrap(backup.toByteArray()).getInt(4))
        val copy = temp.newFolder().toPath()
        assertEquals(1L, PortableBackup.restore(copy) { backup.toByteArray().inputStream() })
        val reopened = Checkpoint.recover(copy)!![0]
        assertEquals(size, reopened.size)
        assertEquals(setOf(2), reopened.breaks)
        assertEquals(ramp, reopened.samples)
    }

    @Test fun colorBackupRestoresBrushAndColorWithoutChangingSamples() {
        val style = org.sketchfield.core.ink.InkStyle.HIGHLIGHTER
        val color = org.sketchfield.core.ink.InkColor.YELLOW
        val size = org.sketchfield.core.ink.PenSize.THIN
        val stroke = org.sketchfield.core.document.Stroke(1, ramp, size, setOf(2), style, color)
        val doc = StrokeDocument(1, 2, listOf(stroke))
        val backup = ByteArrayOutputStream()
        PortableBackup.export(doc.snapshot(), { backup.toByteArray().inputStream() }, { backup })
        assertEquals(2, ByteBuffer.wrap(backup.toByteArray()).getInt(4))
        val copy = temp.newFolder().toPath()
        assertEquals(1L, PortableBackup.restore(copy) { backup.toByteArray().inputStream() })
        val reopened = Checkpoint.recover(copy)!![0]
        assertEquals(style, reopened.style)
        assertEquals(color, reopened.color)
        assertEquals(size, reopened.size)
        assertEquals(setOf(2), reopened.breaks)
        assertEquals(ramp, reopened.samples)
    }

    @Test fun imageBackupKeepsGeometryAssetsLayersAndEditableSamples() {
        val doc = StrokeDocument()
        doc.addLayer("Photo markup")
        val layer = doc.activeLayerId
        val encoded = byteArrayOf(1, 4, 5, 9) // The portable core treats the raster as opaque bytes.
        val image = doc.addImage(layer, ImageAsset(16, 8, encoded), ImageBounds(0.0, 0.0, 80.0, 40.0))
        doc.addStroke(ramp)
        val moved = ImageBounds(10.0, 5.0, 130.0, 65.0)
        doc.moveImage(image.id, moved)
        doc.setLayerLocked(layer, true)
        val backup = ByteArrayOutputStream()
        PortableBackup.export(doc.snapshot(), { backup.toByteArray().inputStream() }, { backup })
        val bytes = backup.toByteArray()
        assertEquals(4, ByteBuffer.wrap(bytes).getInt(4))
        val copy = temp.newFolder().toPath()
        val invalidLength = bytes.copyOf().also { malformed ->
            ByteBuffer.wrap(malformed).apply {
                putInt(bytes.size - 8 - encoded.size, ImageAsset.MAX_BYTES + 1)
                putInt(bytes.size - 4, CRC32().apply { update(malformed, 0, bytes.size - 4) }.value.toInt())
            }
        }
        assertThrows(IOException::class.java) { PortableBackup.restore(copy) { invalidLength.inputStream() } }
        assertNull(Checkpoint.recover(copy))
        assertEquals(doc.revision, PortableBackup.restore(copy) { bytes.inputStream() })
        val reopened = Checkpoint.recover(copy)!!
        assertEquals(doc.layers, reopened.layers)
        val restored = reopened.images.single()
        assertEquals(image.id, restored.id)
        assertEquals(layer, restored.layerId)
        assertEquals(moved, restored.bounds)
        assertArrayEquals(encoded, restored.asset.copyBytes())
        assertEquals(ramp, reopened[0].samples)
        assertEquals(layer, reopened[0].layerId)
        assertNull(reopened.editableImage(image.id))
        reopened.setLayerLocked(layer, false)
        reopened.selectLayer(layer)
        assertEquals(doc.snapshot().nextId, reopened.addStroke(farDot).id)
    }

    @Test fun oversizedSavedSnapshotDoesNotOpenTheDestination() {
        val doc = StrokeDocument().apply { addStroke(java.util.Collections.nCopies(Draft0.MAX_SAMPLES + 1, farDot.single())) }
        assertThrows(PortableBackup.TooLarge::class.java) {
            PortableBackup.export(doc.snapshot(), { error("Must not read the destination") }, { error("Must not write") })
        }
    }

    @Test fun publicationWhileTheProviderIsOpenCannotMixRevisions() {
        val source = temp.newFolder().toPath()
        Files.write(source.resolve(Checkpoint.NAME), golden)
        val backup = ByteArrayOutputStream()
        PortableBackup.export(source, 7, { backup.toByteArray().inputStream() }, {
            val newer = Checkpoint.recover(source)!!
            newer.addStroke(farDot)
            Checkpoint.save(source, 7, newer.snapshot())
            backup
        })
        assertArrayEquals(golden, backup.toByteArray())
        assertEquals(8L, Checkpoint.recover(source)!!.revision)
    }

    @Test fun providerReadOrCloseFailureAndInterruptedStageAreNotARecoverableSheet() {
        val copy = temp.newFolder().toPath()
        Files.write(copy.resolve("pending-interrupted.sf-stage"), golden) // Even a complete stage is not published.
        for (atClose in listOf(false, true)) {
            assertThrows(IOException::class.java) {
                PortableBackup.restore(copy) {
                    object : FilterInputStream(golden.inputStream()) {
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (!atClose) throw IOException("provider read failed")
                            return super.read(b, off, len)
                        }
                        override fun close() { super.close(); throw IOException("provider close failed") }
                    }
                }
            }
            assertNull(Checkpoint.recover(copy))
        }
        // A second owner published while our validated source was open. Null base still fences it.
        val other = StrokeDocument().apply { addStroke(farDot) }
        assertThrows(IOException::class.java) {
            PortableBackup.restore(copy) {
                object : FilterInputStream(golden.inputStream()) {
                    override fun close() { super.close(); Checkpoint.save(copy, null, other.snapshot()) }
                }
            }
        }
        assertEquals(farDot, Checkpoint.recover(copy)!![0].samples)
    }

    @Test fun staleReceiptNonemptyDestinationFailedWriteCloseAndShortReadBackDoNotCountAsExport() {
        val source = temp.newFolder().toPath()
        val file = Files.write(source.resolve(Checkpoint.NAME), golden)
        assertThrows(PortableBackup.RevisionChanged::class.java) {
            PortableBackup.export(source, 6, { error("Must not touch provider") }, { error("Must not write") })
        }
        assertThrows(PortableBackup.NotEmpty::class.java) {
            PortableBackup.export(source, 7, { golden.inputStream() }, { error("Would truncate existing backup") })
        }
        for (fault in listOf("write", "close", "short", "trailing", "wrong-byte")) {
            val partial = ByteArrayOutputStream()
            assertThrows(IOException::class.java) {
                PortableBackup.export(source, 7, { partial.toByteArray().inputStream() }, {
                    object : FilterOutputStream(partial) {
                        override fun write(b: ByteArray, off: Int, len: Int) {
                            out.write(b, off, if (fault == "short" || fault == "write") 1 else len)
                            if (fault == "write") throw IOException("provider write failed")
                        }
                        override fun close() {
                            if (fault == "trailing") out.write(12)
                            if (fault == "wrong-byte") {
                                val bytes = partial.toByteArray().apply { this[40]++ }
                                partial.reset(); partial.write(bytes)
                            }
                            super.close()
                            if (fault == "close") throw IOException("provider close failed")
                        }
                    }
                })
            }
            assertArrayEquals(golden, Files.readAllBytes(file))
        }
        val retry = ByteArrayOutputStream()
        PortableBackup.export(source, 7, { retry.toByteArray().inputStream() }, { retry })
        assertArrayEquals(golden, retry.toByteArray())
    }

    @Test fun zoomScaledStrokesRoundTripThroughDraft0() {
        val doc = StrokeDocument()
        doc.addStroke(listOf(StrokeSample(10.0, 20.0, 1L, 0.5f), StrokeSample(12.0, 22.0, 2L, 0.5f)), widthScale = 0.0625f)
        doc.addStroke(listOf(StrokeSample(30.0, 40.0, 3L, 0.8f)), widthScale = 4.0f)
        val raw = ByteArrayOutputStream()
        org.sketchfield.prototype.checkpoint.Draft0.write(doc.snapshot(), raw)
        val restored = org.sketchfield.prototype.checkpoint.Draft0.read(raw.toByteArray().inputStream())
        assertEquals(2, restored.strokeCount)
        assertEquals(0.0625f, restored[0].widthScale, 0f)
        assertEquals(4.0f, restored[1].widthScale, 0f)
    }

    @Test fun layerOpacityRoundTripsThroughDraft0() {
        val doc = StrokeDocument()
        doc.addLayer("Overlay")
        val overlayId = doc.activeLayerId
        doc.setLayerOpacity(overlayId, 0.5f)
        doc.addStroke(listOf(StrokeSample(10.0, 20.0, 1L, 0.5f)))
        val raw = ByteArrayOutputStream()
        Draft0.write(doc.snapshot(), raw)
        val bytes = raw.toByteArray()
        assertEquals(6, ByteBuffer.wrap(bytes).getInt(4))
        val restored = Draft0.read(bytes.inputStream())
        assertEquals(2, restored.layers.size)
        assertEquals(1f, restored.layers[0].opacity, 0f)
        assertEquals(0.5f, restored.layers[1].opacity, 1f / 255f)
    }

    @Test fun groupsAndTextLabelsRoundTripThroughDraft0() {
        val doc = StrokeDocument()
        val s1 = doc.addStroke(listOf(StrokeSample(0.0, 0.0, 1L, 0.5f), StrokeSample(10.0, 0.0, 2L, 0.5f)))
        val s2 = doc.addStroke(listOf(StrokeSample(0.0, 10.0, 3L, 0.5f), StrokeSample(10.0, 10.0, 4L, 0.5f)))
        val gid = doc.groupStrokes(setOf(s1.id, s2.id))!!
        val label = doc.addText(50.0, 60.0, "Hello\nWorld", 24f, org.sketchfield.core.ink.InkColor.TEAL)!!

        val raw = ByteArrayOutputStream()
        Draft0.write(doc.snapshot(), raw)
        val bytes = raw.toByteArray()
        assertEquals(7, ByteBuffer.wrap(bytes).getInt(4))
        val restored = Draft0.read(bytes.inputStream())
        assertEquals(2, restored.strokeCount)
        assertEquals(gid, restored[0].groupId)
        assertEquals(gid, restored[1].groupId)
        assertEquals(1, restored.textCount)
        assertEquals(label, restored.texts().single())
    }
}
