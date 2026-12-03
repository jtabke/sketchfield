package org.sketchfield.prototype.editor

import android.os.Build
import android.os.Debug
import android.os.Looper
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import org.sketchfield.core.document.PlacedStroke
import org.sketchfield.core.document.StrokeDelta
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.document.StrokeEraser
import org.sketchfield.core.ink.StrokeSample
import org.sketchfield.fixtures.populateReplayScene
import org.sketchfield.prototype.editor.SqliteStrokeStore.Mode
import org.sketchfield.prototype.editor.SqliteStrokeStore.Receipt
import org.sketchfield.prototype.editor.SqliteStrokeStore.Settings
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.Locale
import kotlin.math.ceil

private const val W2 = 10_000
private const val GROUPS = 256
private const val COMMITS = 4 * GROUPS + 1
private const val BUDGET_MS = 60_000L

private data class StreamPlan(val seed: StrokeDocument.Snapshot, val hash: String, val keys: List<Long>,
    val edits: List<StrokeDelta>, val terminal: StrokeDocument.Snapshot) {
    val terminalKeys = keys + edits.last().base
}

private fun dot(i: Int) = listOf(
    StrokeSample(320.0, 360.0, 2L * i, -0.0f), StrokeSample(321.625, 360.125, 2L * i + 1, 0.75f),
)

/** Prepare actual applied effects once. Both arms get the same immutable deltas in the same order. */
private fun prepareStream(): StreamPlan {
    val document = StrokeDocument()
    val hash = populateReplayScene(document, W2)
    val seed = document.snapshot()
    val keys = (0L until W2).toList()
    val live = StrokeDocument.restoreOrdered(seed.revision, seed.nextId, keys.zip(seed.strokes, ::PlacedStroke))
    fun edit(action: (StrokeDocument) -> Unit): StrokeDelta {
        var result: StrokeDelta? = null
        check(live.recordEdits({ true }, { check(result == null); result = it }, action))
        return checkNotNull(result)
    }
    fun mark(i: Int) = edit { it.addStroke(dot(i)) }.also { delta ->
        val row = delta.touched.single()
        check(delta.inserts && delta.base == W2 + 4L * i && delta.revision == delta.base + 1 &&
            row.order == delta.base && row.stroke.id == W2 + i + 1L && delta.nextId == row.stroke.id + 1)
    }
    val edits = buildList {
        repeat(GROUPS) { i ->
            val first = mark(i)
            add(first)
            fun reverse(offset: Int, inserts: Boolean, action: (StrokeDocument) -> Unit) {
                val delta = edit(action)
                check(delta.base == first.base + offset && delta.revision == delta.base + 1 &&
                    delta.inserts == inserts && delta.touched == first.touched && delta.nextId == first.nextId)
                add(delta)
            }
            reverse(1, false) { doc ->
                val eraser = StrokeEraser(doc, 1.0)
                check(eraser.moveTo(320.0, 360.0) && eraser.commit())
            }
            reverse(2, true, StrokeDocument::undo)
            reverse(3, false, StrokeDocument::redo)
        }
        add(mark(GROUPS)) // Keep one proof dot and its non-contiguous painter key across reopen.
    }
    val terminal = live.snapshot()
    check(edits.size == COMMITS && terminal.revision == W2 + COMMITS.toLong() &&
        terminal.nextId == W2 + GROUPS + 2L && terminal.strokes.dropLast(1) == seed.strokes &&
        terminal.strokes.last() === edits.last().touched.single().stroke)
    return StreamPlan(seed, hash, keys, edits, terminal)
}

private inline fun <T> clock(action: () -> T): Pair<T, ReplayTime> {
    val cpu = Debug.threadCpuTimeNanos()
    val start = SystemClock.elapsedRealtimeNanos()
    val result = action()
    val elapsed = SystemClock.elapsedRealtimeNanos() - start
    return result to ReplayTime(Debug.threadCpuTimeNanos() - cpu, elapsed)
}

private fun ms(ns: Long) = String.format(Locale.ROOT, "%.3f", ns / 1e6)
private fun ReplayTime.ms() = "${ms(elapsed)}/${ms(cpu)}"

private data class WalProbe(val bytes: Long, val sequence: Int, val salts: Long, val atThreshold: Boolean) {
    val salt1 get() = (salts ushr 32).toInt()
    fun header() = "seq=${sequence.toUInt()} salts=${salts.toULong().toString(16).padStart(16, '0')} bytes=$bytes"
}

// SQLite 3.32.2 src/wal.c, WAL header format and walRestartHdr/walRestartLog. Inspect
// only the -wal file, after commit, without taking a SQLite lock or querying checkpoint state.
// Salts distinguish reused slots from the stale tail. This is not a frame checksum audit.
private fun probeWal(file: File, settings: Settings): WalProbe = RandomAccessFile(file, "r").use { wal ->
    val bytes = wal.length()
    val frameBytes = 24L + settings.pageSize
    check(bytes >= 32 + frameBytes && (bytes - 32) % frameBytes == 0L) { "Unexpected WAL length $bytes" }
    val b = ByteBuffer.allocate(32) // WAL header fields are big-endian.
    wal.readFully(b.array())
    check(b.getInt(0) in 0x377f0682..0x377f0683 && b.getInt(4) == 3007000 && b.getInt(8) == settings.pageSize)
    val sequence = b.getInt(12)
    val salts = b.getLong(16)
    fun writtenInGeneration(frame: Int): Boolean {
        if (frame <= 0 || frame > (bytes - 32) / frameBytes) return false
        wal.seek(32 + (frame - 1) * frameBytes)
        wal.readFully(b.array(), 0, 16)
        return b.getInt(0) != 0 && b.getLong(8) == salts // Page number and frame salts.
    }
    check(writtenInGeneration(1)) { "The first WAL frame does not match its header" }
    WalProbe(bytes, sequence, salts, writtenInGeneration(settings.walAutocheckpoint))
}

private data class Commit(val step: Int, val time: ReplayTime, val wal: WalProbe?) {
    fun detail() = "step=$step revision=${W2 + step} elapsed/cpuMs=${time.ms()}"
}

private fun describeWal(commits: List<Commit>, threshold: Int, report: (String) -> Unit) {
    var previous: WalProbe? = null
    var crossings = 0
    var reuses = 0
    var cycles = 0
    for (sample in commits) {
        val wal = checkNotNull(sample.wal)
        val prior = previous
        val reused = prior != null && (prior.sequence != wal.sequence || prior.salts != wal.salts)
        if (reused) {
            check(wal.sequence == prior.sequence + 1 && wal.salt1 == prior.salt1 + 1) { "Unexpected WAL header change" }
            reuses++
            if (prior.atThreshold) cycles++
            report("STREAM wal-reuse ${sample.detail()} previousAtThreshold=${prior.atThreshold} nowAtThreshold=${wal.atThreshold} " +
                "previous=[${prior.header()}] current=[${wal.header()}]")
        }
        if (wal.atThreshold && (reused || prior?.atThreshold != true)) {
            crossings++
            report("STREAM wal-threshold frame=$threshold ${sample.detail()} ${wal.header()}")
        }
        previous = wal
    }
    report("STREAM wal-summary threshold=$threshold crossings=$crossings reuses=$reuses verifiedCycles=$cycles " +
        "highWaterBytes=${commits.maxOf { checkNotNull(it.wal).bytes }}")
}

private fun audit(label: String, expected: StrokeDocument.Snapshot, keys: List<Long>,
    recovered: Pair<StrokeDocument, List<PlacedStroke>>): StrokeDocument {
    check(recovered.second.map { it.order } == keys) { "$label: wrong painter keys" }
    assertExact(label, expected, recovered.first)
    return recovered.first
}

private fun runArm(file: File, mode: Mode, plan: StreamPlan, deadline: Long, reference: Settings?,
    report: (String) -> Unit): Settings {
    val label = "mode=${mode.journal}/${mode.sync}"
    val walFile = File(file.path + "-wal")
    val journalFile = File(file.path + "-journal")
    val seedAndClose = clock { SqliteStrokeStore.seed(file, plan.seed, mode) }.second
    val (store, open) = clock { SqliteStrokeStore.open(file, mode) }
    val commits = ArrayList<Commit>(COMMITS)
    val settings: Settings
    val close: ReplayTime
    try {
        settings = store.settings() // BEGIN IMMEDIATE pins these reads to the writer.
        check(settings.journal == mode.journal.lowercase(Locale.ROOT) && settings.synchronous == mode.synchronous) {
            "Blocked: requested $label, primary writer returned $settings"
        }
        check(reference == null || (settings.version == reference.version && settings.sourceId == reference.sourceId &&
            settings.pageSize == reference.pageSize)) { "Unmatched SQLite writers: $reference / $settings" }
        audit("$label seed", plan.seed, plan.keys, store.readOnWriter())
        check(walFile.length() == 0L && !journalFile.exists()) { "Nonempty journal at stream start" }
        report("STREAM settings $label sqlite=${settings.version} journal=${settings.journal} synchronous=${settings.synchronous} " +
            "pageSize=${settings.pageSize} walAutocheckpoint=${settings.walAutocheckpoint} sourceId=${settings.sourceId}")
        plan.edits.forEachIndexed { index, delta ->
            check(SystemClock.elapsedRealtime() < deadline) { "SQLite stream exceeded ${BUDGET_MS} ms at $label r${delta.base}" }
            val batch = listOf(delta)
            val (receipt, time) = clock { store.publish(batch) }
            check(receipt == if (delta.inserts) Receipt(delta.revision, 1, 0, 56) else Receipt(delta.revision, 0, 1, 0))
            check(!journalFile.exists()) { "$label left a rollback journal after publish" }
            val wal = if (mode == Mode.WAL_FULL) probeWal(walFile, settings) else {
                check(!walFile.exists()) { "$label unexpectedly wrote a WAL" }
                null
            }
            if (index < 4) store.checkApplied(delta) // Same indexed proof after each operation of the first group.
            commits.add(Commit(index + 1, time, wal))
        }
        check(store.settings() == settings)
        audit("$label final", plan.terminal, plan.terminalKeys, store.readOnWriter())
        if (mode == Mode.WAL_FULL) check(probeWal(walFile, settings) == commits.last().wal) {
            "Final audit changed the WAL probe"
        }
    } finally {
        close = clock { store.close() }.second
    }
    val afterClose = walFile.length()
    val (reopened, reopen) = clock { SqliteStrokeStore.open(file, mode) }
    val recovery = reopened.use {
        val (records, time) = clock { it.readOnWriter() }
        check(it.settings() == settings)
        val doc = audit("$label reopen", plan.terminal, plan.terminalKeys, records)
        check(doc.addStroke(dot(GROUPS + 1)).id == plan.terminal.nextId) // In-memory allocator proof only.
        time
    }
    fun ranks(select: (ReplayTime) -> Long): String {
        val sorted = commits.map { select(it.time) }.sorted()
        return listOf(0.50, 0.95, 0.99, 1.0).joinToString("/") { ms(sorted[ceil(sorted.size * it).toInt() - 1]) }
    }
    report("STREAM publish $label n=${commits.size} p50/p95/p99/max ms elapsed=${ranks { it.elapsed }} cpu=${ranks { it.cpu }} " +
        "maxElapsedStep=${commits.maxBy { it.time.elapsed }.step} maxCpuStep=${commits.maxBy { it.time.cpu }.step}")
    report("STREAM lifecycle $label elapsed/cpuMs seedAndClose=${seedAndClose.ms()} open=${open.ms()} " +
        "close=${close.ms()} reopen=${reopen.ms()} recover=${recovery.ms()} walAfterClose=$afterClose")
    report("STREAM exact $label seed/add/erase/undo/redo/reopen=true revision=${plan.terminal.revision} " +
        "nextId=${plan.terminal.nextId} lastId=${plan.terminal.strokes.last().id} lastKey=${plan.terminalKeys.last()}")
    if (mode == Mode.WAL_FULL) describeWal(commits, settings.walAutocheckpoint, report)
    commits.chunked(32).forEach { chunk ->
        report("STREAM raw $label firstStep=${chunk.first().step} elapsedNs:cpuNs=" +
            chunk.joinToString(",") { "${it.time.elapsed}:${it.time.cpu}" })
    }
    return settings
}

/** No Activity or extra executor. The instrumentation thread is the sole writer lane for both arms. */
internal fun RedrawCheck.checkSqliteMaintenance(report: (String) -> Unit): String {
    check(Build.VERSION.SDK_INT == 31 && Build.HARDWARE == "ranchu") { "Requires the disposable API 31 emulator" }
    check(Looper.myLooper() != Looper.getMainLooper())
    val app = targetContext.applicationContext as UiCheckApplication
    val root = Files.createDirectory(app.filesDir.resolve("sqlite-maintenance").toPath()) // Refuse reuse.
    val available = StatFs(root.toString()).availableBytes
    check(available >= 128L * 1024 * 1024) { "Insufficient headroom: $available bytes" }
    val deadline = SystemClock.elapsedRealtime() + BUDGET_MS
    val plan = prepareStream()
    report("STREAM fixture size=$W2 seed=31 sha256=${plan.hash} revision=${plan.seed.revision} nextId=${plan.seed.nextId} " +
        "commitsPerArm=$COMMITS budgetMs=$BUDGET_MS tid=${Process.myTid()} availableBytes=$available")
    fun file(name: String) = Files.createDirectory(root.resolve(name)).resolve("sheet.db").toFile()
    val wal = runArm(file("wal-full"), Mode.WAL_FULL, plan, deadline, null, report)
    runArm(file("delete-extra"), Mode.DELETE_EXTRA, plan, deadline, wal, report)
    check(SystemClock.elapsedRealtime() < deadline) { "SQLite stream exceeded ${BUDGET_MS} ms" }
    return "SQLite WAL/FULL and DELETE/EXTRA writer stream"
}
