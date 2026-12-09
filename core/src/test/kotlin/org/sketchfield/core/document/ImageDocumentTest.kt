package org.sketchfield.core.document

import org.junit.Assert.*
import org.junit.Test
import org.sketchfield.core.ink.StrokeSample

class ImageDocumentTest {
    private val bounds = ImageBounds(1.0, 2.0, 11.0, 7.0)
    private val asset = ImageAsset(10, 5, byteArrayOf(42))

    @Test fun imageEditsShareTheStrokeHistoryAndLayerDeletion() {
        val doc = StrokeDocument.restoreOrdered(0, 1, emptyList())
        val deltas = mutableListOf<StrokeDelta>()
        doc.recordEdits({ true }, deltas::add) {
            doc.addLayer("Image and ink")
            val layer = doc.activeLayerId
            val image = doc.addImage(layer, asset, bounds)
            val stroke = doc.addStroke(listOf(StrokeSample(4.0, 4.0, 20, 0.75f)))
            val moved = ImageBounds(10.0, 20.0, 30.0, 30.0)
            doc.moveImage(image.id, moved)
            val captured = doc.snapshot()
            doc.setLayerLocked(layer, true)
            assertNull(doc.editableImage(image.id))
            doc.deleteImage(image.id)
            doc.moveImage(image.id, bounds)
            assertEquals(5, doc.revision)
            doc.undo()
            doc.deleteLayer(layer)
            assertEquals(emptyList<DocumentImage>(), doc.images)
            assertEquals(0, doc.strokeCount)
            assertNull(doc.sceneBounds())
            assertEquals(listOf(image.id), deltas.last().images!!.delete)
            assertEquals(listOf(stroke), deltas.last().touched.map { it.stroke })
            doc.undo()
            assertEquals(captured.images, doc.images)
            assertEquals(captured.images, deltas.last().images!!.upsert)
            assertSame(stroke, doc[0])
            doc.setLayerVisible(layer, false)
            assertNull(doc.sceneBounds())
            assertNotNull(doc.images.singleOrNull())
        }
        assertTrue(deltas.zipWithNext().all { (a, b) -> a.revision == b.base })
    }

    @Test fun refusingAnImageEditKeepsRevisionHistoryAndAllocator() {
        val doc = StrokeDocument.restoreOrdered(0, 1, emptyList())
        val layer = doc.activeLayerId
        assertFalse(doc.recordEdits({ false }, { error("Not applied") }) { it.addImage(layer, asset, bounds) })
        assertFalse(doc.canUndo)
        assertFalse(doc.hasImages)
        assertEquals(0, doc.revision)
        val image = doc.addImage(layer, asset, bounds)
        assertEquals(1, image.id)
        doc.undo()
        assertFalse(doc.hasImages)
        doc.redo()
        assertSame(image, doc.images.single())
    }

    @Test fun assetsAndGeometryAreBoundAndOwned() {
        val bytes = byteArrayOf(42)
        val asset = ImageAsset(1, 1, bytes)
        bytes[0] = 0
        asset.copyBytes()[0] = 0
        assertArrayEquals(byteArrayOf(42), asset.copyBytes())
        assertThrows(IllegalArgumentException::class.java) { ImageAsset(1025, 1, bytes) }
        assertThrows(IllegalArgumentException::class.java) { ImageAsset(1, 1, ByteArray(ImageAsset.MAX_BYTES + 1)) }
        assertNull(ImageBounds.orNull(0.0, 0.0, Double.NaN, 1.0))
        assertNull(ImageBounds.orNull(0.0, 0.0, 0.0, 1.0))
        val doc = StrokeDocument()
        repeat(ImageAsset.MAX_IMAGES) { doc.addImage(doc.activeLayerId, asset, bounds) }
        assertFalse(doc.canAddImage)
        assertThrows(IllegalArgumentException::class.java) { doc.addImage(doc.activeLayerId, asset, bounds) }
    }
}
