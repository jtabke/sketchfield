package org.sketchfield.core.persistence

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.ink.InkColor
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.StrokeSample

class StampLibraryTest {
    @Test fun fromStrokesCentersAndRoundTripsBinaryCodec() {
        val doc = StrokeDocument()
        val s1 = doc.addStroke(
            listOf(StrokeSample(100.0, 200.0, 0L, 0.5f), StrokeSample(140.0, 200.0, 10L, 0.8f)),
            size = PenSize.MEDIUM, style = InkStyle.FINELINER, color = InkColor.BLUE,
        )
        val s2 = doc.addStroke(
            listOf(StrokeSample(120.0, 180.0, 0L, 0.6f), StrokeSample(120.0, 220.0, 10L, 0.6f)),
            size = PenSize.THIN, style = InkStyle.PEN, color = InkColor.RED,
        )
        val stamp = StampLibrary.fromStrokes("custom-1", "Crosshair", listOf(s1, s2))
        assertNotNull(stamp)
        assertEquals(2, stamp!!.strokes.size)
        // Combined center was (120, 200) -> s1 starts at (-20, 0)
        assertEquals(-20.0, stamp.strokes[0].samples[0].x, 1e-6)
        assertEquals(0.0, stamp.strokes[0].samples[0].y, 1e-6)
        assertEquals(1L, stamp.strokes[0].groupId)

        val bytes = ByteArrayOutputStream().also {
            DataOutputStream(it).use { out -> StampLibrary.encode(listOf(stamp) + StampLibrary.builtInStamps(), out) }
        }.toByteArray()
        val decoded = DataInputStream(ByteArrayInputStream(bytes)).use { StampLibrary.decode(it) }
        // Built-in stamps are excluded from custom persistence
        assertEquals(1, decoded.size)
        assertEquals("Crosshair", decoded[0].name)
        assertEquals(2, decoded[0].strokes.size)
        assertEquals(InkColor.BLUE, decoded[0].strokes[0].color)
        assertEquals(InkColor.RED, decoded[0].strokes[1].color)
    }

    @Test fun builtInStampsAreValidAndPastingWorks() {
        val builtIns = StampLibrary.builtInStamps()
        assertTrue(builtIns.size >= 4)
        val doc = StrokeDocument()
        for (stamp in builtIns) {
            val ids = doc.pasteStrokes(stamp.strokes, 50.0, 50.0)
            assertEquals(stamp.strokes.size, ids.size)
        }
    }
}
