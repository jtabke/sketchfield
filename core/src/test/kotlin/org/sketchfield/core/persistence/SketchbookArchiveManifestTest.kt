package org.sketchfield.core.persistence

import org.junit.Assert.assertEquals
import org.junit.Test

class SketchbookArchiveManifestTest {
    @Test
    fun roundTripsFoldersSketchesAndEscapedStrings() {
        val original = SketchbookArchiveManifest.Manifest(
            exportedAtMs = 1_734_280_000_000L,
            folders = listOf(
                SketchbookArchiveManifest.FolderEntry("f-1", "Architecture", null),
                SketchbookArchiveManifest.FolderEntry("f-2", "Notes \"2026\" \\ Lab", "f-1"),
            ),
            sketches = listOf(
                SketchbookArchiveManifest.SketchEntry(
                    id = "s-1",
                    title = "Spatial Canvas Engine",
                    folderId = "f-1",
                    pinned = true,
                    paperGridWire = 1,
                    modifiedAtMs = 1_734_279_000_000L,
                    fileName = "sketches/Spatial Canvas Engine__s1.sf-backup",
                ),
                SketchbookArchiveManifest.SketchEntry(
                    id = "s-2",
                    title = "Studio Floorplan",
                    folderId = null,
                    pinned = false,
                    paperGridWire = 2,
                    modifiedAtMs = 1_734_278_000_000L,
                    fileName = "sketches/Studio Floorplan__s2.sf-backup",
                ),
            ),
        )
        val encoded = SketchbookArchiveManifest.encode(original)
        val decoded = SketchbookArchiveManifest.decode(encoded)
        assertEquals(original, decoded)
    }

    @Test
    fun safeFileStemSanitizesSpecialCharacters() {
        assertEquals(
            "Plan_A_B__12345678",
            SketchbookArchiveManifest.safeFileStem("Plan: A/B*?", "12345678-9abc-def0"),
        )
        assertEquals(
            "sketch__abcdef01",
            SketchbookArchiveManifest.safeFileStem("///", "abcdef01-2345"),
        )
    }
}
