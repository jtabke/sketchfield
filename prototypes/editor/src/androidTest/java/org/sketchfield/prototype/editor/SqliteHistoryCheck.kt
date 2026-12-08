package org.sketchfield.prototype.editor

import android.os.Build
import org.sketchfield.core.document.PartialEraser
import org.sketchfield.core.document.StrokeDelta
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.document.StrokeEraser
import org.sketchfield.core.ink.InkColor
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.StrokeSample
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.math.hypot
import kotlin.random.Random

/** Real WAL transactions, seeded edit history, and explicit fault/reopen boundaries. No UI timing. */
internal fun RedrawCheck.checkSqliteHistory(report: (String) -> Unit): String {
    check(Build.VERSION.SDK_INT == 31 && Build.HARDWARE == "ranchu") { "Requires the disposable API 31 emulator" }
    val app = targetContext.applicationContext as UiCheckApplication
    val root = Files.createTempDirectory(app.cacheDir.toPath(), "sqlite-history-")
    val worker = Executors.newSingleThreadExecutor { Thread(it, "sqlite-history-writer") }
    try {
        worker.submit {
            for (seed in listOf(31, 421, 8191)) runHistory(root.resolve("$seed.db").toFile(), seed, report)
        }.get(90, SECONDS)
        return "SQLite seeded styled histories, rollback, Retry and exact reopen"
    } finally {
        worker.shutdownNow()
        check(worker.awaitTermination(10, SECONDS))
        check(root.toFile().deleteRecursively())
    }
}

private enum class Edit { ADD, CUT, ERASE, UNDO, REDO, CANCEL }

private fun runHistory(file: File, seed: Int, report: (String) -> Unit) {
    val random = Random(seed)
    val doc = StrokeDocument.restoreOrdered(0, 1, emptyList())
    // New strokes take the base revision as their painter key. Undo/redo and contour edits
    // must recover the original key, regardless of the ordering effects sent to SQLite.
    val authorKeys = hashMapOf<Long, Long>()
    val pending = arrayListOf<StrokeDelta>()
    val applied = IntArray(Edit.entries.size)
    var cancels = 0
    var branches = 0
    var batches = 0
    var retries = 0
    var reopens = 0
    var step = 0
    var acknowledged = doc.snapshot()
    SqliteStrokeStore.seed(file, acknowledged)
    var store = SqliteStrokeStore.open(file)
    fun audit(label: String, want: StrokeDocument.Snapshot) {
        val keys = want.strokes.map { authorKeys.getValue(it.id) }
        check(keys.zipWithNext().all { (a, b) -> a < b }) { "seed=$seed step=$step: painter order is not increasing" }
        assertExact("seed=$seed step=$step $label", want, store.read(keys))
    }
    fun reopen(want: StrokeDocument.Snapshot) {
        store.close()
        store = SqliteStrokeStore.open(file)
        reopens++
        audit("reopen", want)
    }
    fun publish() {
        check(pending.isNotEmpty())
        val before = acknowledged
        val after = doc.snapshot()
        val batch = pending.toList()
        check(batch.map { it.base } == (before.revision until after.revision).toList())
        val abort = IOException("seeded fault before transaction success")
        if (batches % 5 == 1) {
            val failure = runCatching {
                store.publish(batch) {
                    audit("uncommitted batch", after)
                    throw abort
                }
            }.exceptionOrNull()
            check(failure === abort) { "Wrong failure at seed=$seed step=$step: $failure" }
            audit("rollback", before) // Same handle must still be usable.
            if (batches % 10 == 1) reopen(before)
            retries++
        }
        val receipt = store.publish(batch)
        check(receipt.revision == after.revision)
        acknowledged = after
        pending.clear()
        batches++
        audit("saved", after)
        if (batches % 7 == 0) reopen(after)
    }
    fun action(kind: Edit) {
        val before = doc.revision
        val wasRedoable = doc.canRedo
        val nextId = doc.snapshot().nextId
        val previousPending = pending.size
        check(doc.recordEdits(admit = { true }, applied = { pending.add(it) }) { current ->
            when (kind) {
                Edit.ADD -> {
                    val x = nextId * 160.0
                    val points = List(4) { i ->
                        StrokeSample(x + i * 32, nextId % 13 * 4.0, 8_000_000_000L + step * 8 + i,
                            if (i == 0) -0.0f else random.nextInt(-2, 7) * .25f)
                    }
                    val stroke = current.addStroke(points, PenSize.entries.random(random),
                        InkStyle.entries.random(random), InkColor.entries.random(random))
                    check(stroke.id == nextId && authorKeys.put(nextId, before) == null)
                    if (wasRedoable) {
                        branches++
                        check(!current.canRedo)
                    }
                }
                Edit.ERASE -> if (current.strokeCount > 0) {
                    val p = current[random.nextInt(current.strokeCount)].samples.first()
                    StrokeEraser(current, 8.0).apply { moveTo(p.x, p.y); check(commit()) }
                }
                Edit.CUT, Edit.CANCEL -> if (current.strokeCount > 0) {
                    val stroke = current[random.nextInt(current.strokeCount)]
                    val segment = (1 until stroke.samples.size).firstOrNull { i ->
                        val a = stroke.samples[i - 1]
                        val b = stroke.samples[i]
                        i !in stroke.breaks && hypot(b.x - a.x, b.y - a.y) >= 28
                    }
                    if (segment != null) {
                        val a = stroke.samples[segment - 1]
                        val b = stroke.samples[segment]
                        val sweep = PartialEraser(current, 7.0)
                        check(sweep.moveTo((a.x + b.x) / 2, (a.y + b.y) / 2))
                        if (kind == Edit.CUT) check(sweep.commit()) else cancels++ // Discard without an edit.
                    }
                }
                Edit.UNDO -> current.undo()
                Edit.REDO -> current.redo()
            }
        })
        if (doc.revision != before) {
            check(kind != Edit.CANCEL && doc.revision == before + 1 && pending.size == previousPending + 1)
            applied[kind.ordinal]++
        } else check(pending.size == previousPending)
    }
    try {
        check(store.settings().let { it.journal == "wal" && it.synchronous == 2 })
        audit("initial", acknowledged)
        // Guarantee basic operation and redo-branch coverage; the seeded suffix varies histories.
        val prefix = listOf(Edit.ADD, Edit.CANCEL, Edit.CUT, Edit.UNDO, Edit.REDO, Edit.UNDO, Edit.ADD, Edit.ERASE)
        var batchSize = 4
        repeat(240) { i ->
            step = i
            val kind = prefix.getOrNull(i) ?: when (random.nextInt(10)) {
                in 0..3 -> Edit.ADD
                4 -> Edit.CUT
                5 -> Edit.ERASE
                6, 7 -> Edit.UNDO
                8 -> Edit.REDO
                else -> Edit.CANCEL
            }
            action(kind)
            if (pending.size >= batchSize) {
                publish()
                batchSize = random.nextInt(1, 5)
            }
        }
        if (pending.isNotEmpty()) publish()
        reopen(acknowledged)
        check(acknowledged.revision == doc.revision && doc.revision >= 100 &&
            Edit.entries.filter { it != Edit.CANCEL }.all { applied[it.ordinal] > 0 } &&
            cancels > 0 && branches > 0 && retries > 0 && reopens > 1)
        report("SQLITE_HISTORY seed=$seed edits=${doc.revision} " + Edit.entries.filter { it != Edit.CANCEL }
            .joinToString(" ") { "${it.name.lowercase()}=${applied[it.ordinal]}" } +
            " cancels=$cancels branches=$branches batches=$batches retries=$retries reopens=$reopens exact=true")
    } finally { store.close() }
}
