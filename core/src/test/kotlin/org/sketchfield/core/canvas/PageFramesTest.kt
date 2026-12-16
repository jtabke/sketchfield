package org.sketchfield.core.canvas

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import org.junit.Assert.assertEquals
import org.junit.Test

class PageFramesTest {
    @Test fun createsTiledFramesAndReordersCleanly() {
        val f1 = PageFrames.createNext(emptyList(), PageFramePreset.A4_PORTRAIT, 500.0, 600.0)
        assertEquals(1L, f1.id)
        assertEquals(500.0, f1.centerX, 1e-6)
        assertEquals(600.0, f1.centerY, 1e-6)

        val f2 = PageFrames.createNext(listOf(f1), PageFramePreset.SLIDE_16_9, 0.0, 0.0, "Architecture")
        assertEquals(2L, f2.id)
        assertEquals("Architecture", f2.title)
        assertEquals(f1.right + PageFrames.DEFAULT_GAP, f2.left, 1e-6)
        assertEquals(f1.top, f2.top, 1e-6)

        val reordered = PageFrames.move(listOf(f1, f2), 1, -1)
        assertEquals(listOf(2L, 1L), reordered.map { it.id })
    }

    @Test fun binaryRoundTripPreservesAllFrames() {
        val frames = listOf(
            PageFrame(1L, "Cover", -400.0, -200.0, 794.0, 1123.0),
            PageFrame(2L, "Slide 2", 490.0, -200.0, 1280.0, 720.0),
        )
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { PageFrames.encode(frames, it) }
        val decoded = DataInputStream(ByteArrayInputStream(out.toByteArray())).use(PageFrames::decode)
        assertEquals(frames, decoded)
    }
}
