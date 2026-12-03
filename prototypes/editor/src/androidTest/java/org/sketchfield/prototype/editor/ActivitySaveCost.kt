package org.sketchfield.prototype.editor

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.sketchfield.core.document.Stroke
import org.sketchfield.core.document.StrokeDelta
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.fixtures.checkReplayPrefix
import org.sketchfield.fixtures.populateReplayScene
import org.sketchfield.prototype.checkpoint.EditorSession
import org.sketchfield.prototype.checkpoint.PrototypeCheckpoint
import java.nio.file.Files
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit.SECONDS

internal const val DOT_X = 320
internal const val DOT_Y = 360

internal class OfferedDot(val id: Long, private val times: Pair<Long, Long>) {
    fun check(stroke: Stroke) {
        check(stroke.id == id && stroke.samples.size == 2) { "Wrong stroke for dot $id" }
        stroke.samples.forEachIndexed { i, p ->
            check(p.x.toRawBits() == DOT_X.toDouble().toRawBits() && p.y.toRawBits() == DOT_Y.toDouble().toRawBits() &&
                p.pressure.toRawBits() == 1f.toRawBits() && p.timeMs == (if (i == 0) times.first else times.second)) {
                "Dot $id sample $i differs from the injected event: $p (event times $times)"
            }
        }
    }
}

internal class WriteEdges {
    var capturePost = 0L
    var captureEnter = 0L
    var submit = 0L
    var captureExit = 0L
    var workerEnter = 0L
    var writeEnter = 0L
    var writeReturn = 0L
    var receiptPost = 0L
    var receiptDispatch = 0L
    var written: Written? = null

    data class Written(val base: Long?, val revision: Long, val nextId: Long,
        val delta: StrokeDelta? = null, val receipt: SqliteStrokeStore.Receipt? = null)

    fun verify(base: Long, dot: OfferedDot, add: Boolean, sqlite: Boolean, label: Long) {
        val write = checkNotNull(written) { "No successful write for r${base + 1}" }
        check(write.base == base && write.revision == base + 1 && write.nextId == dot.id + 1)
        if (sqlite) {
            val delta = checkNotNull(write.delta)
            val row = delta.touched.single()
            check(delta.inserts == add && delta.revision == write.revision && row.order == (if (add) base else base - 1))
            dot.check(row.stroke)
            val expected = if (add) SqliteStrokeStore.Receipt(base + 1, 1, 0, 56)
                else SqliteStrokeStore.Receipt(base + 1, 0, 1, 0)
            check(write.receipt == expected)
        }
        // The worker can start inside the capture runnable's executor call. The receipt runs later.
        val serial = listOf(capturePost, captureEnter, submit, workerEnter, writeEnter, writeReturn, receiptPost, receiptDispatch, label)
        check(capturePost > 0 && serial.zipWithNext().all { (a, b) -> a <= b } && captureExit in submit..receiptDispatch) {
            "Out-of-order save edges for r${base + 1}: $serial captureExit=$captureExit"
        }
    }
}

/** Stamp the actual EditorSession jobs. Same main Handler post and one ordered worker in both arms. */
internal class DispatchClock(private val worker: Executor) {
    private val handler = Handler(Looper.getMainLooper())
    var step: WriteEdges? = null // Main only: arm before the edit and leave armed through its frame.
    private var onWorker: WriteEdges? = null // Worker only: the captured tag follows that exact receipt.

    val owner = Executor { task ->
        if (Looper.myLooper() == handler.looper) {
            val t = step
            if (t == null) check(handler.post(task)) else {
                check(t.capturePost == 0L) { "Duplicate capture" }
                t.capturePost = SystemClock.elapsedRealtimeNanos()
                check(handler.post {
                    t.captureEnter = SystemClock.elapsedRealtimeNanos()
                    task.run()
                    t.captureExit = SystemClock.elapsedRealtimeNanos()
                })
            }
        } else {
            val t = onWorker
            if (t == null) check(handler.post(task)) else {
                val receipt = Runnable {
                    t.receiptDispatch = SystemClock.elapsedRealtimeNanos()
                    task.run()
                }
                t.receiptPost = SystemClock.elapsedRealtimeNanos()
                check(handler.post(receipt))
            }
        }
    }

    val ordered = Executor { task ->
        check(Looper.myLooper() == handler.looper)
        val t = step
        val job = Runnable {
            t?.workerEnter = SystemClock.elapsedRealtimeNanos()
            onWorker = t
            try { task.run() } finally { onWorker = null }
        }
        if (t != null) {
            check(t.submit == 0L) { "Duplicate writer submission" }
            t.submit = SystemClock.elapsedRealtimeNanos()
        }
        worker.execute(job)
    }

    fun <T> write(work: () -> T, record: (T) -> WriteEdges.Written): Long {
        val t = checkNotNull(onWorker) { "Unexpected unmetered write" }
        t.writeEnter = SystemClock.elapsedRealtimeNanos()
        val result = work()
        t.writeReturn = SystemClock.elapsedRealtimeNanos()
        return record(result).also { t.written = it }.revision
    }
}

/** All storage calls, including SQLite close and out-of-clock audits, stay on one worker. */
internal class ActivityCostArm(app: UiCheckApplication, val size: Int, val name: String) : AutoCloseable {
    val sqlite = when (name) {
        "sqlite" -> true
        "checkpoint" -> false
        else -> error("Unknown Activity cost arm $name")
    }
    private val dir = app.filesDir.toPath().resolve("activity-cost-$size-$name")
    private val file = dir.resolve("sheet.db").toFile()
    private val writer = ThreadPoolExecutor(1, 1, 0L, SECONDS, ArrayBlockingQueue(1)) {
        Thread(it, "activity-cost-writer")
    }
    val clock = DispatchClock(writer)
    private var store: SqliteStrokeStore? = null // Worker only, from recover to final audit and close.
    var settings: SqliteStrokeStore.Settings? = null // Set before posting the recovery result.
        private set
    lateinit var loaded: StrokeDocument // Identity only after recovery has installed the document on main.
        private set
    lateinit var session: EditorSession
        private set

    private fun <T> worker(work: () -> T) = writer.submit<T> { work() }.get(15, SECONDS)
    private fun read() = if (sqlite) checkNotNull(store).read() else checkNotNull(PrototypeCheckpoint.recover(dir))

    fun seed() = worker {
        Files.createDirectory(dir) // Refuse a reused slot; each arm starts at the same revision and allocator.
        val doc = StrokeDocument()
        populateReplayScene(doc, size)
        val seed = doc.snapshot()
        if (sqlite) SqliteStrokeStore.seed(file, seed)
        else check(PrototypeCheckpoint.save(dir, null, seed) == size.toLong())
    }

    fun select(app: UiCheckApplication) {
        check(app.editDispatchTrial == null)
        session = EditorSession(clock.owner, clock.ordered, recover = {
            if (sqlite) {
                val opened = SqliteStrokeStore.open(file)
                store = opened
                settings = opened.settings().also {
                    check(it.journal == "wal" && it.synchronous == 2) { "Unexpected SQLite settings: $it" }
                }
            }
            read().also { loaded = it }
        }, trial = if (!sqlite) null else EditorSession.DeltaTrial { prefix ->
            clock.write({ checkNotNull(store).publish(prefix) }) { receipt ->
                val delta = prefix.single()
                WriteEdges.Written(delta.base, receipt.revision, delta.nextId, delta, receipt)
            }
        }, save = { base, capture ->
            check(!sqlite)
            clock.write({ PrototypeCheckpoint.save(dir, base, capture) }) { revision ->
                WriteEdges.Written(base, revision, capture.nextId)
            }
        })
        app.editDispatchTrial = session
    }

    fun audit(doc: StrokeDocument, revision: Long, nextId: Long, dot: OfferedDot?): String {
        check(doc.revision == revision && doc.snapshot().nextId == nextId && doc.strokeCount == size + (if (dot == null) 0 else 1))
        dot?.check(doc[size])
        return checkReplayPrefix(doc, size)
    }

    fun auditStore(revision: Long, nextId: Long, dot: OfferedDot?) = worker {
        val doc = read()
        check(!doc.canUndo && !doc.canRedo)
        audit(doc, revision, nextId, dot)
    }

    override fun close() {
        try { worker { store?.close() } } finally {
            writer.shutdown()
            check(writer.awaitTermination(5, SECONDS))
        }
    }
}

internal fun RedrawCheck.checkSqliteActivityCost(size: Int, backend: String, report: (String) -> Unit): String {
    check(Build.VERSION.SDK_INT == 31 && Build.HARDWARE == "ranchu") { "Requires the disposable API 31 emulator" }
    require(size == 1000 || size == 10000)
    val app = targetContext.applicationContext as UiCheckApplication
    check(app.resources.displayMetrics.densityDpi == 240) { "Expected the matched 240 dpi profile" }
    fun main(work: () -> Unit) { FutureTask(work).also(::runOnMainSync).get() }
    return ActivityCostArm(app, size, backend).use { arm ->
        arm.seed()
        main { arm.select(app) }
        try { measureActivityCost("sqlite-activity-cost", size, app, arm, report) }
        finally { main { app.editDispatchTrial = null } }
    }
}
