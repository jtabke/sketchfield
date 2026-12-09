package org.sketchfield.prototype.editor

import android.content.Context
import android.os.Debug
import android.os.SystemClock
import org.sketchfield.core.document.PlacedStroke
import org.sketchfield.core.document.Stroke
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.document.StrokeEraser
import org.sketchfield.core.ink.StrokeSample
import org.sketchfield.fixtures.populateReplayScene
import org.sketchfield.prototype.checkpoint.PrototypeCheckpoint
import org.sketchfield.prototype.editor.SqliteStrokeStore.Change
import org.sketchfield.prototype.editor.SqliteStrokeStore.Receipt
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val WARMUPS = 4
private const val RUNS = 20
private val dotSamples = listOf(StrokeSample(320.0, 360.0, 101, 1f), StrokeSample(320.0, 360.0, 102, 1f))

private data class Measured<T>(val result: T, val time: ReplayTime)
private data class WriteSample(val prep: ReplayTime, val write: ReplayTime)

private inline fun <T> measure(action: () -> T): Measured<T> {
    val elapsed = SystemClock.elapsedRealtimeNanos()
    val cpu = Debug.threadCpuTimeNanos()
    val result = action()
    return Measured(result, ReplayTime(Debug.threadCpuTimeNanos() - cpu, SystemClock.elapsedRealtimeNanos() - elapsed))
}

private fun reopen(file: File) = SqliteStrokeStore.open(file).use { it.read() }

internal fun assertExact(label: String, expected: StrokeDocument.Snapshot, recovered: StrokeDocument,
    expectEmptyHistory: Boolean = true) {
    val actual = recovered.snapshot()
    if (expectEmptyHistory) check(!recovered.canUndo && !recovered.canRedo)
    check(expected.revision == actual.revision && expected.nextId == actual.nextId &&
        expected.strokes.size == actual.strokes.size && expected.layers == actual.layers) {
        "$label: revision, allocator, stroke count or layer stack differs"
    }
    for ((index, want) in expected.strokes.withIndex()) {
        val got = actual.strokes[index]
        check(got.id == want.id && got.samples.size == want.samples.size && got.size == want.size &&
            got.style == want.style && got.color == want.color && got.breaks == want.breaks && got.layerId == want.layerId) {
            "$label: identity, samples, brush metadata or contours of stroke $index differ"
        }
        for ((j, a) in want.samples.withIndex()) {
            val b = got.samples[j]
            check(a.x.toRawBits() == b.x.toRawBits() && a.y.toRawBits() == b.y.toRawBits() &&
                a.timeMs == b.timeMs && a.pressure.toRawBits() == b.pressure.toRawBits()) {
                "$label: sample $j of stroke ${want.id} differs"
            }
        }
    }
}

/** Deliberately not ID-sorted. Retain erase ranks and exercise raw bits, not only fixture values. */
private fun checkStream(file: File) {
    val a = Stroke(3, listOf(StrokeSample(-0.0, 0.0, Long.MIN_VALUE, -0.0f),
        StrokeSample(Double.fromBits(1), -0.0, Long.MIN_VALUE + 1, -0.125f)))
    val b = Stroke(1, listOf(StrokeSample(8.0, 40.0, 51, 0.5f)))
    val c = Stroke(2, listOf(StrokeSample(16.0, 0.0, Long.MAX_VALUE, Float.fromBits(0x40000001))))
    val document = StrokeDocument(3, 4, listOf(a, b, c))
    val seed = document.snapshot()
    SqliteStrokeStore.seed(file, seed)
    var ack = seed.revision

    fun attempt(change: Change, fence: (() -> Unit)? = null) {
        SqliteStrokeStore.open(file).use { ack = it.publish(change, fence).revision }
    }
    fun accept(change: Change, label: String) {
        attempt(change)
        check(ack == document.revision)
        assertExact(label, document.snapshot(), reopen(file)) // The writer connection is closed.
    }

    val dot = document.addStroke(dotSamples)
    val placed = PlacedStroke(ack, dot)
    val add = Change(ack, document.revision, dot.id + 1, insert = listOf(placed))
    check(runCatching { attempt(add.copy(base = ack - 1)) }.exceptionOrNull() is SqliteStrokeStore.StaleBase)
    check(ack == seed.revision)
    assertExact("after stale base", seed, reopen(file))

    val abort = IOException("Injected after changes, before SQLite commit")
    check(runCatching { attempt(add) { throw abort } }.exceptionOrNull() === abort)
    check(ack == seed.revision)
    assertExact("after abort", seed, reopen(file))

    accept(add, "retry add")
    document.undo()
    accept(Change(ack, document.revision, add.nextId, delete = listOf(dot.id)), "undo add")
    document.redo()
    accept(Change(ack, document.revision, add.nextId, insert = listOf(placed)), "redo add")

    val erase = StrokeEraser(document, 1.0)
    erase.moveTo(-5.0, 0.0)
    erase.moveTo(20.0, 0.0)
    check(erase.hides(a) && erase.hides(c) && !erase.hides(b) && !erase.hides(dot) && erase.commit())
    val deleted = listOf(a.id, c.id)
    accept(Change(ack, document.revision, add.nextId, delete = deleted), "erase two separated strokes")
    document.undo()
    accept(Change(ack, document.revision, add.nextId, insert = listOf(PlacedStroke(0, a), PlacedStroke(2, c))), "undo erase")
    document.redo()
    accept(Change(ack, document.revision, add.nextId, delete = deleted), "redo erase")
}

private fun describe(samples: List<WriteSample>): String {
    check(samples.size == RUNS)
    fun ranks(times: List<ReplayTime>) = "elapsed=${times.percentiles { it.elapsed }} CPU=${times.percentiles { it.cpu }}"
    return "prep(${ranks(samples.map { it.prep })}) writer(${ranks(samples.map { it.write })}) " +
        "sum(${ranks(samples.map { ReplayTime(it.prep.cpu + it.write.cpu, it.prep.elapsed + it.write.elapsed) })})"
}

private fun compare(root: Path, size: Int, report: (String) -> Unit) {
    val dir = Files.createDirectory(root.resolve("checkpoint-$size"))
    val checkpoint = dir.resolve(PrototypeCheckpoint.NAME)
    val dbFile = root.resolve("sqlite-$size.db").toFile()
    val document = StrokeDocument()
    val hash = populateReplayScene(document, size)
    val seed = document.snapshot()
    check(seed.strokes.filter { it.inkBounds.intersects(0.0, 0.0, 512.0, 512.0) }.map { it.id } == replayHomeIds)
    check(seed.strokes.none { it.inkBounds.intersects(317.0, 357.0, 323.0, 363.0) }) // Blank dot location.
    var fileAck = PrototypeCheckpoint.save(dir, null, seed)
    SqliteStrokeStore.seed(dbFile, seed)
    var sqliteAck = seed.revision
    val seedBytes = Files.size(checkpoint)
    fun audit(expected: StrokeDocument.Snapshot, store: SqliteStrokeStore? = null) {
        assertExact("checkpoint W$size", expected, checkNotNull(PrototypeCheckpoint.recover(dir)))
        assertExact("SQLite W$size", expected, store?.read() ?: reopen(dbFile))
    }
    audit(seed)

    val fileTimes = ArrayList<WriteSample>(RUNS)
    val sqliteTimes = ArrayList<WriteSample>(RUNS)
    var fileBytes = 0L
    SqliteStrokeStore.open(dbFile).use { store ->
        val config = store.settings()
        check(config.journal == "wal" && config.synchronous == 2) { "Unexpected SQLite writer settings: $config" }
        report("STORAGE size=$size seed=31 sha256=$hash home512=100 seedBytes=$seedBytes " +
            "sqlite=${config.version} journal=${config.journal} synchronous=${config.synchronous}")
        repeat(WARMUPS + RUNS) { i ->
            val base = size + 2L * i
            check(fileAck == base && sqliteAck == base && document.revision == base)
            val dot = document.addStroke(dotSamples)
            check(dot.id == size + i + 1L && document.revision == base + 1)
            val nextId = dot.id + 1 // The prototype allocator advances on add only, never on Undo.
            val sqliteFirst = (i % 2 == 0) == (size == 10000)
            fun checkpointAdd() {
                val capture = measure { document.snapshot() }
                val write = measure { PrototypeCheckpoint.save(dir, fileAck, capture.result) }
                fileAck = write.result
                if (i >= WARMUPS) fileTimes.add(WriteSample(capture.time, write.time))
            }
            fun sqliteAdd() {
                // Seed keys are below the first added mark's base revision.
                val change = measure { Change(sqliteAck, document.revision, nextId, insert = listOf(PlacedStroke(base, dot))) }
                val write = measure { store.publish(change.result) }
                check(write.result == Receipt(base + 1, 1, 0, 56))
                sqliteAck = write.result.revision
                if (i >= WARMUPS) sqliteTimes.add(WriteSample(change.time, write.time))
            }
            if (sqliteFirst) { sqliteAdd(); checkpointAdd() } else { checkpointAdd(); sqliteAdd() }

            check(fileAck == base + 1 && sqliteAck == fileAck)
            fileBytes = Files.size(checkpoint)
            check(fileBytes == seedBytes + 68) // Draft-0 dot: ID, count, two samples.
            if (i == WARMUPS + RUNS - 1) audit(document.snapshot(), store)

            // Commit the actual Undo to both stores before the next pair; never a timed no-op.
            document.undo()
            check(document.revision == base + 2 && document.strokeCount == size)
            fun checkpointUndo() { fileAck = PrototypeCheckpoint.save(dir, fileAck, document.snapshot()) }
            fun sqliteUndo() {
                val receipt = store.publish(Change(sqliteAck, document.revision, nextId, delete = listOf(dot.id)))
                check(receipt == Receipt(base + 2, 0, 1, 0))
                sqliteAck = receipt.revision
            }
            if (sqliteFirst) { sqliteUndo(); checkpointUndo() } else { checkpointUndo(); sqliteUndo() }
            check(fileAck == base + 2 && sqliteAck == fileAck && Files.size(checkpoint) == seedBytes)
        }
    }
    val final = document.snapshot()
    audit(final)
    val order = if (size == 1000) "checkpoint" else "sqlite"
    report("STORAGE size=$size warmups=$WARMUPS n=$RUNS alternateFrom=$order nearestRank p50/p95 ms " +
        "checkpoint ${describe(fileTimes)}")
    report("STORAGE size=$size warmups=$WARMUPS n=$RUNS alternateFrom=$order nearestRank p50/p95 ms " +
        "sqlite ${describe(sqliteTimes)}")
    report("STORAGE size=$size addCheckpointBytes=$fileBytes undoCheckpointBytes=$seedBytes " +
        "addRows=1insert+1metadata addBlobBytes=56 addLogicalBytes=88 " +
        "undoRows=1delete+1metadata undoBlobBytes=0 undoLogicalBytes=16 " +
        "exactSeedAddUndo=true finalRevision=${final.revision} finalNextId=${final.nextId}")
}

internal fun checkStorageWrites(context: Context, report: (String) -> Unit): String {
    check(context.applicationContext is UiCheckApplication)
    val root = Files.createTempDirectory(context.cacheDir.toPath(), "storage-write-")
    val worker = Executors.newSingleThreadExecutor { work -> Thread(work, "storage-check-writer") }
    try {
        return worker.submit<String> {
            checkStream(root.resolve("stream.db").toFile())
            report("STORAGE stream: exact add/undo/redo and erase/undo/redo; stale base and injected pre-commit abort retained data and ack")
            for (size in listOf(1000, 10000)) compare(root, size, report)
            "matched checkpoint and SQLite writes; exact reopen and transaction fences"
        }.get(90, TimeUnit.SECONDS)
    } finally {
        worker.shutdownNow()
        check(worker.awaitTermination(5, TimeUnit.SECONDS)) { "Storage check worker did not stop" }
        check(root.toFile().deleteRecursively())
    }
}
