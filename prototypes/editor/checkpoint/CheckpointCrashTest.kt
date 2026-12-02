package org.sketchfield.prototype.checkpoint

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.document.StrokeEraser
import org.sketchfield.core.ink.StrokeSample
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit.SECONDS

private enum class Cut { MID_WRITE, BEFORE_REPLACE, AFTER_REPLACE, AFTER_ACK }

private fun editCandidate(doc: StrokeDocument) {
    doc.addStroke(listOf(
        StrokeSample(-1e9, 1e9 + 0.25, 410L, -0.25f),
        StrokeSample(-1e9 + 1.25, 1e9, 417L, 1.25f),
    ))
    val eraser = StrokeEraser(doc, 2.0)
    eraser.moveTo(0.0, 0.0)
    eraser.moveTo(40.0, 0.0)
    check(eraser.commit()) // Remove two original dots in one edit.
}

/** Child JVM. Report the last actual acknowledgement at the requested fence; park until killed. */
internal object CrashWriter {
    @JvmStatic fun main(args: Array<String>) {
        val directory = Path.of(args[0])
        val cut = Cut.valueOf(args[1])
        val doc = checkNotNull(PrototypeCheckpoint.recover(directory))
        var ack = doc.revision
        fun park(at: Cut): Nothing {
            check(at == cut)
            println("$at:$ack")
            System.out.flush()
            error("Parent closed the fence without killing the writer: ${System.`in`.read()}")
        }
        editCandidate(doc)
        ack = PrototypeCheckpoint.save(directory, ack, doc.snapshot(), openStage = { path ->
            if (cut == Cut.MID_WRITE) interruptedStage(path) { park(cut) } else Files.newOutputStream(path)
        }, atMove = { fence, _ ->
            if (cut == Cut.BEFORE_REPLACE && fence == PrototypeCheckpoint.MoveFence.BEFORE) park(cut)
            if (cut == Cut.AFTER_REPLACE && fence == PrototypeCheckpoint.MoveFence.AFTER) park(cut)
        })
        park(Cut.AFTER_ACK) // save() has now returned to the caller and the writer lock is released.
    }
}

class CheckpointCrashTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun forceKillWriterAtPublicationFencesAndResumeFromOnlyWholeCommits() {
        for (cut in Cut.entries) {
            val directory = temp.newFolder(cut.name).toPath()
            val doc = StrokeDocument()
            for (x in listOf(1e9 + 0.125, 10.0, 30.0)) {
                doc.addStroke(listOf(StrokeSample(x, 0.0, 300L, 0.5f)))
            }
            val before = doc.snapshot()
            val base = PrototypeCheckpoint.save(directory, null, before)
            editCandidate(doc)
            val after = doc.snapshot()
            assertEquals(listOf(1L, 4L), after.strokes.map { it.id })
            val published = cut == Cut.AFTER_REPLACE || cut == Cut.AFTER_ACK
            val expected = if (published) after else before
            fun readWhole(): StrokeDocument {
                val opened = checkNotNull(PrototypeCheckpoint.recover(directory))
                assertEquals(cut.name, expected.revision, opened.revision)
                assertEquals(expected.strokes.size, opened.strokeCount)
                for ((i, stroke) in expected.strokes.withIndex()) {
                    assertEquals(stroke.id, opened[i].id)
                    assertEquals(stroke.samples, opened[i].samples)
                }
                return opened
            }

            val child = startWriter(directory, cut)
            val output = child.inputReader()
            try {
                val signal = CompletableFuture.supplyAsync { output.readLine() }.get(15, SECONDS)
                // Between rename and return, recovery can be ahead of acknowledgement, never behind it.
                assertEquals("$cut:${if (cut == Cut.AFTER_ACK) after.revision else base}", signal)
                readWhole() // Readers do not need the writer lock.
                if (cut != Cut.AFTER_ACK) {
                    val busy = assertThrows(IOException::class.java) { PrototypeCheckpoint.save(directory, base, after) }
                    assertTrue(busy.message.orEmpty().contains("busy"))
                }
                assertTrue(child.isAlive)
            } finally {
                child.destroyForcibly()
                assertTrue("writer did not die at $cut", child.waitFor(10, SECONDS))
                output.close()
            }
            assertNotEquals(0, child.exitValue())
            val opened = readWhole()
            // A killed process did not run finally. Even a complete but unrenamed stage is ignored.
            val stages = Files.newDirectoryStream(directory, "*.sf-stage").use { it.toList() }
            if (published) assertTrue(stages.isEmpty()) else {
                val length = Files.size(stages.single())
                if (cut == Cut.MID_WRITE) assertEquals(PREFIX_BYTES.toLong(), length)
                if (cut == Cut.BEFORE_REPLACE) assertTrue(length > PREFIX_BYTES)
            }
            assertFalse(opened.canUndo)
            val newDot = opened.addStroke(listOf(StrokeSample(0.0, 88.0, 510L, 0f)))
            assertEquals(expected.nextId, newDot.id)
            // Process death released the lock; do not require cleanup of stages before resuming.
            val resumed = PrototypeCheckpoint.save(directory, expected.revision, opened.snapshot())
            assertEquals(resumed, PrototypeCheckpoint.recover(directory)!!.revision)
        }
    }

    private fun startWriter(directory: Path, cut: Cut): Process {
        // Gradle's test worker is a classloader, not a standalone java.class.path.
        val classpath = listOf(CrashWriter::class.java, StrokeDocument::class.java, Unit::class.java)
            .map { Path.of(it.protectionDomain.codeSource.location.toURI()) }.distinct().joinToString(File.pathSeparator)
        return ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp", classpath,
            CrashWriter::class.java.name, directory.toString(), cut.name,
        ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    }
}
