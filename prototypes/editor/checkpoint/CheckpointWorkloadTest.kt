package org.sketchfield.prototype.checkpoint

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.fixtures.populateReplayScene
import java.nio.file.Files
import java.util.Locale

class CheckpointWorkloadTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun measureOneFullReplacementAndReopenOnEachMatchedScene() {
        for (size in listOf(1000, 10000)) {
            val directory = temp.newFolder().toPath()
            val doc = StrokeDocument()
            populateReplayScene(doc, size) // Checks the same v1 hash as replay and eraser tests.
            val base = PrototypeCheckpoint.save(directory, null, doc.snapshot())
            doc.undo()
            doc.redo() // Newer revision, identical fixture; replace an existing full-size checkpoint.
            val snapshot = doc.snapshot()
            val start = System.nanoTime()
            val saved = PrototypeCheckpoint.save(directory, base, snapshot)
            val afterSave = System.nanoTime()
            val opened = checkNotNull(PrototypeCheckpoint.recover(directory))
            val afterRead = System.nanoTime()
            assertEquals(saved, opened.revision)
            assertEquals(size, opened.strokeCount)
            for (i in 0 until size) {
                assertEquals(doc[i].id, opened[i].id)
                assertEquals(doc[i].samples, opened[i].samples)
            }
            println(String.format(Locale.ROOT, "CHECKPOINT host strokes=%d bytes=%d replaceMs=%.3f reopenMs=%.3f",
                size, Files.size(directory.resolve(PrototypeCheckpoint.NAME)),
                (afterSave - start) / 1e6, (afterRead - afterSave) / 1e6))
        }
    }
}
