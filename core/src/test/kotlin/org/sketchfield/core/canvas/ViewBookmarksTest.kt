package org.sketchfield.core.canvas

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ViewBookmarksTest {
    @Test fun roundTripsNamedViewsAcrossFarOriginsAndAngles() {
        val original = listOf(
            ViewBookmark("Hinge detail", Viewport.Center(-1e9 + 12.5, 1e9 - 4.25, 4.0, 0.5)),
            ViewBookmark("Full bench", Viewport.Center(0.0, 0.0, 0.25, -Math.PI / 2)),
        )
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { ViewBookmarks.encode(original, it) }
        val decoded = DataInputStream(ByteArrayInputStream(bytes.toByteArray())).use { ViewBookmarks.decode(it) }
        assertEquals(original, decoded)
    }

    @Test fun rejectsBlankNamesAndCorruptData() {
        assertNull(ViewBookmarks.validName("   "))
        assertNull(ViewBookmarks.validName("a".repeat(ViewBookmarks.MAX_NAME_LENGTH + 1)))
        assertNull(ViewBookmarks.validName("line\nbreak"))
        var threw = false
        try {
            DataInputStream(ByteArrayInputStream(byteArrayOf(1, 2, 3, 4))).use { ViewBookmarks.decode(it) }
        } catch (_: IOException) {
            threw = true
        }
        assertEquals(true, threw)
    }
}
