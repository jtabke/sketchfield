package org.sketchfield.prototype.checkpoint

import org.junit.Assert.*
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.document.StrokeEraser
import org.sketchfield.core.ink.StrokeSample
import org.sketchfield.prototype.checkpoint.EditorSession.Status.*
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Random
import java.util.concurrent.Executor

internal data class ExpectedStroke(val id: Long, val samples: List<StrokeSample>)

/** Expected values come from the commands, not a capture, receipt or decoded file. */
internal data class ExpectedSketch(
    val revision: Long = 0, val nextId: Long = 1, val strokes: List<ExpectedStroke> = emptyList(),
) {
    fun add(samples: List<StrokeSample>) = ExpectedSketch(revision + 1, nextId + 1, strokes + ExpectedStroke(nextId, samples))
    fun erase(indices: IntRange) = copy(revision = revision + 1, strokes = strokes.filterIndexed { i, _ -> i !in indices })

    fun check(document: StrokeDocument) {
        assertEquals(revision, document.revision)
        assertEquals(nextId, document.snapshot().nextId)
        assertEquals(strokes.size, document.strokeCount)
        for ((i, stroke) in strokes.withIndex()) {
            assertEquals("painter slot $i", stroke.id, document[i].id)
            assertEquals("samples of stroke ${stroke.id}", stroke.samples, document[i].samples)
        }
    }
}

private enum class Fault { NONE, OUT_OF_SPACE, SILENT_SHORT }

/** Keep whole lists for the oracle's undo cursor; unlike the editor, it never replays edit deltas. */
internal fun exerciseHistory(directory: Path, seed: Int, initial: ExpectedSketch): ExpectedSketch {
    val random = Random(seed.toLong())
    val history = mutableListOf(initial.strokes)
    var cursor = 0
    var branches = 0
    var live = initial
    fun commit(next: ExpectedSketch) {
        if (cursor < history.lastIndex) {
            history.subList(cursor + 1, history.size).clear()
            branches++
        }
        history.add(next.strokes)
        cursor++
        live = next
    }

    // Advance the real session's capture, I/O and receipt separately, with no timing dependency.
    val queue = ArrayDeque<Runnable>()
    val queued = Executor(queue::addLast)
    fun runNext() = queue.removeFirst().run()
    var fault = Fault.NONE
    var fullStages = 0
    var shortStages = 0
    val session = EditorSession(queued, queued, { PrototypeCheckpoint.recover(directory) }) { base, snapshot ->
        PrototypeCheckpoint.save(directory, base, snapshot, openStage = { path ->
            when (fault) {
                Fault.NONE -> Files.newOutputStream(path)
                Fault.OUT_OF_SPACE -> interruptedStage(path) {
                    fullStages++
                    throw IOException("simulated full stage")
                }
                Fault.SILENT_SHORT -> silentlyShortStage(path).also { shortStages++ }
            }
        })
    }
    val sheet = session.attach {}
    runNext(); runNext() // Recovery and delivery. The three fence dots have no undo history here.
    initial.check(checkNotNull(sheet.document))
    assertEquals(SAVED, sheet.status)
    val file = directory.resolve(PrototypeCheckpoint.NAME)
    var published = initial
    var goodBytes = Files.readAllBytes(file)
    var retries = 0
    var canceled = 0
    var undos = 0
    var redos = 0
    val actions = 128
    for (step in 1..actions) {
        try {
            val choice = random.nextInt(8)
            val firstUserStroke = initial.strokes.size
            when {
                choice < 2 && live.strokes.size > firstUserStroke -> {
                    // Marks occupy separated x slots on one row. A sweep hits exactly this range.
                    val a = firstUserStroke + random.nextInt(live.strokes.size - firstUserStroke)
                    val b = minOf(a + random.nextInt(3), live.strokes.lastIndex)
                    sheet.edit { doc ->
                        val eraser = StrokeEraser(doc, 1.0)
                        val from = live.strokes[a].samples.first()
                        val to = live.strokes[b].samples.first()
                        eraser.moveTo(from.x, from.y)
                        eraser.moveTo(to.x, to.y)
                        assertTrue(eraser.hasHits)
                        if (choice == 0) assertTrue(eraser.commit()) else eraser.cancel()
                    }
                    if (choice == 0) commit(live.erase(a..b)) else canceled++
                }
                choice in 2..3 && cursor > 0 -> {
                    sheet.edit { it.undo() }
                    undos++
                    live = live.copy(revision = live.revision + 1, strokes = history[--cursor])
                }
                choice in 4..5 && cursor < history.lastIndex -> {
                    sheet.edit { it.redo() }
                    redos++
                    live = live.copy(revision = live.revision + 1, strokes = history[++cursor])
                }
                else -> {
                    val samples = List(1 + random.nextInt(4)) { i ->
                        StrokeSample(1e9 + 100 * live.nextId + i * 0.125, -1e9 + i * 0.25,
                            8_000_000_000L + step * 10 + i, random.nextInt(9) * 0.25f - 0.5f)
                    }
                    sheet.edit { it.addStroke(samples) }
                    commit(live.add(samples))
                }
            }
            val doc = checkNotNull(sheet.document)
            live.check(doc)
            assertEquals(cursor > 0, doc.canUndo)
            assertEquals(cursor < history.lastIndex, doc.canRedo)
            if (published.revision == live.revision) {
                assertTrue(queue.isEmpty()) // A canceled sweep alone must not request a save.
                assertEquals(SAVED, sheet.status)
                continue
            }
            if (step % 4 != 0) continue

            if (sheet.status == SAVE_FAILED) {
                assertTrue(queue.isEmpty()) // Further edits didn't auto-retry the failed write.
                sheet.retry()
                retries++
            }
            assertEquals(UNSAVED, sheet.status)
            fault = when (step % 32) { 8 -> Fault.OUT_OF_SPACE; 24 -> Fault.SILENT_SHORT; else -> Fault.NONE }
            val oldAck = published.revision
            runNext(); runNext() // Run the deferred capture and the writer, but hold its receipt.
            assertEquals(oldAck, session.acknowledged)
            assertEquals(UNSAVED, sheet.status)
            if (fault == Fault.NONE) {
                published = live
                goodBytes = Files.readAllBytes(file)
            } else {
                assertArrayEquals(goodBytes, Files.readAllBytes(file))
            }
            published.check(checkNotNull(PrototypeCheckpoint.recover(directory)))
            runNext()
            assertEquals(published.revision, session.acknowledged)
            assertEquals(if (fault == Fault.NONE) SAVED else SAVE_FAILED, sheet.status)
            assertTrue(queue.isEmpty())
        } catch (e: Throwable) {
            throw AssertionError("seed=$seed step=$step", e)
        }
    }
    val edits = live.revision - initial.revision
    val adds = live.nextId - initial.nextId
    val erases = edits - adds - undos - redos
    assertEquals(actions.toLong(), edits + canceled)
    assertTrue("seed=$seed lost edit coverage",
        edits >= 100 && adds > 0 && erases > 0 && undos > 0 && redos > 0 && canceled > 0 && branches > 0)
    assertTrue("seed=$seed lost fault coverage", fullStages == 4 && shortStages == 4 && retries == 8)
    assertEquals(live, published)
    sheet.detach()
    println("CHECKPOINT history seed=$seed actions=$actions edits=$edits add=$adds erase=$erases undo=$undos redo=$redos " +
        "canceled=$canceled branches=$branches fullStages=$fullStages shortStages=$shortStages retries=$retries")
    return published
}
