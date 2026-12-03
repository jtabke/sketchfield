package org.sketchfield.prototype.editor

import android.app.Activity
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteFullException
import android.graphics.Point
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.StatFs
import android.view.MotionEvent.TOOL_TYPE_STYLUS as NIB
import android.view.View
import android.widget.TextView
import org.sketchfield.core.document.Stroke
import org.sketchfield.core.document.StrokeDelta
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.ink.StrokeSample
import org.sketchfield.prototype.checkpoint.EditorSession
import org.sketchfield.prototype.editor.SqliteStrokeStore.PageQuota
import org.sketchfield.prototype.editor.SqliteStrokeStore.Receipt
import java.nio.file.Files
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** One actual SQLITE_FULL on the renderer-independent, instrumentation-only Activity store. */
internal fun RedrawCheck.checkSqliteQuota(report: (String) -> Unit): String {
    check(Build.VERSION.SDK_INT == 31 && Build.HARDWARE == "ranchu") { "Requires the disposable API 31 emulator" }
    val app = targetContext.applicationContext as UiCheckApplication
    val slot = app.filesDir.resolve("sqlite-quota")
    Files.createDirectory(slot.toPath()) // Refuse reuse; no existing sheet or sidecars are cleared.
    val db = slot.resolve("sheet.db")
    val controlDb = slot.resolve("control.db")
    val pid = Process.myPid()
    val writer = Executors.newSingleThreadExecutor { Thread(it, "sqlite-quota-writer") }
    val (thread, tid) = writer.submit<Pair<Thread, Int>> { Thread.currentThread() to Process.myTid() }.get(10, SECONDS)
    fun checkWriter() = check(Process.myPid() == pid && Process.myTid() == tid && Thread.currentThread() === thread) {
        "SQLite quota work moved off the original worker"
    }
    fun log(edge: String, detail: String) = report("QUOTA $edge pid=$pid tid=$tid slot=${slot.name} $detail")
    fun <T> worker(work: () -> T) = writer.submit<T> { checkWriter(); work() }.get(10, SECONDS)
    fun <T> main(work: () -> T) = FutureTask { check(Process.myPid() == pid); work() }.also(::runOnMainSync).get()
    fun availableBytes() = StatFs(slot.path).availableBytes.also {
        check(it >= 64L * 1024 * 1024) { "Insufficient filesystem headroom: $it bytes" }
    }

    val handler = Handler(Looper.getMainLooper())
    val jobs = AtomicInteger()
    val holdRetryReceipt = AtomicBoolean()
    val held = ArrayBlockingQueue<Runnable>(1)
    val owner = Executor { task ->
        val fromWorker = Looper.myLooper() != handler.looper
        if (fromWorker) checkWriter()
        if (fromWorker && holdRetryReceipt.getAndSet(false)) held.add(task)
        else check(handler.post(task))
    }
    val ordered = Executor { task ->
        check(Looper.myLooper() == handler.looper)
        jobs.incrementAndGet()
        writer.execute { checkWriter(); task.run() }
    }

    // Nearly fill a 4 KiB stroke leaf using valid samples. The first two-sample lift fits;
    // the twin store below must prove that the next *same* delta grows the uncapped DB.
    val seed = StrokeDocument(6, 7, listOf(
        Stroke(5, List(140) { i ->
            if (i == 0) StrokeSample(-0.0, 120.125, Long.MIN_VALUE, -0.0f)
            else StrokeSample(120.0 + i / 8.0, 120.125, i.toLong(), 0.5f)
        }),
        Stroke(1, listOf(StrokeSample(Double.fromBits(1), 210.25, Long.MAX_VALUE, Float.fromBits(1)),
            StrokeSample(231.875, 213.25, Long.MAX_VALUE - 1, 1.25f))),
    )).snapshot()
    val seedKeys = listOf(0L, 1L)
    val savedKeys = seedKeys + 6L
    val retryKeys = savedKeys + listOf(7L, 8L)
    val savedReceipt = Receipt(7, 1, 0, 56)
    val retryReceipt = Receipt(9, 2, 0, 112)

    // Worker-owned from recovery through Retry. Only close it after the matching receipt.
    var store: SqliteStrokeStore? = null
    lateinit var settings: SqliteStrokeStore.Settings
    lateinit var original: PageQuota
    lateinit var limited: PageQuota
    lateinit var saved: StrokeDocument.Snapshot
    val attempts = arrayListOf<List<StrokeDelta>>()
    val prepared = arrayListOf<Long>()
    val receipts = arrayListOf<Receipt>()
    var failure: Exception? = null
    val trial = EditorSession.DeltaTrial { batch ->
        val opened = checkNotNull(store)
        val revisions = batch.map { it.revision }
        val expected = when (attempts.size) {
            0 -> listOf(7L)
            1 -> listOf(8L)
            2 -> listOf(8L, 9L)
            else -> error("Unexpected SQLite write")
        }
        check(revisions == expected)
        batch.forEach { delta ->
            val row = delta.touched.single()
            check(delta.inserts && delta.base == delta.revision - 1 && delta.nextId == delta.revision + 1 &&
                row.order == delta.base && row.stroke.id == delta.revision && row.stroke.samples.size == 2)
        }
        val capped = revisions == listOf(8L)
        if (capped) {
            SqliteStrokeStore.seed(controlDb, seed)
            SqliteStrokeStore.open(controlDb).use { control ->
                check(control.settings() == settings && control.publish(attempts.single()) == savedReceipt)
                check(control.pageQuota() == original)
                assertExact("uncapped twin baseline", saved, control.read(savedKeys))
                check(control.publish(batch) == Receipt(8, 1, 0, 56))
                val grown = control.pageQuota()
                check(grown.pages > original.pages && grown.copy(pages = original.pages) == original)
                log("control", "base=7 end=8 pages=${original.pages}->${grown.pages} max=${grown.maxPages}")
            }
        }
        attempts.add(batch)
        val observe = if (revisions == listOf(7L)) null else { pages: PageQuota ->
            check(pages == if (capped) limited else original) { "Wrong page limit in the actual write transaction: $pages" }
            log("writer", "base=${batch.first().base} end=${revisions.last()} pages=${pages.pages} max=${pages.maxPages}")
        }
        val result = try {
            opened.publish(batch, observeQuota = observe) { prepared.add(revisions.last()) }
        } catch (error: Exception) {
            if (!capped) throw error
            failure = error
            throw error
        }
        receipts.add(result)
        check(result == if (revisions == listOf(7L)) savedReceipt else retryReceipt)
        result.revision
    }

    val ui = EditorUi(this)
    var active: Activity? = null
    fun launch(want: StrokeDocument.Snapshot, keys: List<Long>, edits: EditorSession.DeltaTrial): Activity {
        main {
            check(app.editDispatchTrial == null)
            app.editDispatchTrial = EditorSession(owner, ordered, recover = {
                check(store == null)
                val opened = SqliteStrokeStore.open(db).also { store = it }
                settings = opened.settings()
                check(settings.journal == "wal" && settings.synchronous == 2) { "Unexpected settings: $settings" }
                opened.read(keys).also { assertExact("quota Activity recovery", want, it) }
            }, trial = edits)
        }
        return freshSheet().also { active = it; ui.awaitEditor(it) }
    }
    fun state(want: StrokeDocument.Snapshot, ack: Long, label: Int, edited: Boolean = true) = main {
        val activity = checkNotNull(active)
        val doc = checkNotNull((activity.findViewById<View>(R.id.sheet) as EditorPane).page.document)
        val live = doc.snapshot()
        val status = activity.findViewById<TextView>(R.id.status)
        check(activity.hasWindowFocus() && app.editDispatchTrial?.acknowledged == ack &&
            status.text.toString() == activity.getString(label) && status.isClickable == (label == R.string.save_failed))
        check(live.revision == want.revision && live.nextId == want.nextId && live.strokes.map { it.id } == want.strokes.map { it.id })
        check(doc.canUndo == edited && !doc.canRedo && activity.findViewById<View>(R.id.undo).isEnabled == edited)
        if (!edited) assertExact("attached quota Activity", want, doc)
    }

    try {
        worker { SqliteStrokeStore.seed(db, seed) }
        val activity = launch(seed, seedKeys, trial)
        val box = bounds(activity, R.id.sheet)
        check(box.width() > 320 && box.height() > 450)
        fun add(before: StrokeDocument.Snapshot, x: Int, y: Int): StrokeDocument.Snapshot {
            val times = contact(NIB, Point(box.left + x, box.top + y), Point(box.left + x + 16, box.top + y))
            val mark = Stroke(before.nextId, listOf(StrokeSample(x.toDouble(), y.toDouble(), times.first, 1f),
                StrokeSample(x + 16.0, y.toDouble(), times.second, 1f)))
            return StrokeDocument(before.revision + 1, before.nextId + 1, before.strokes + mark).snapshot()
        }
        val (retained, r9) = StatusChanges(this, activity).use { status ->
            status.await(R.string.saved)
            state(seed, 6, R.string.saved, edited = false)
            val opened = worker { checkNotNull(store) }
            val r7 = add(seed, 100, 300)
            check(status.await(R.string.unsaved) == listOf(activity.getString(R.string.unsaved)))
            check(status.await(R.string.saved) == listOf(activity.getString(R.string.saved)))
            state(r7, 7, R.string.saved)
            worker {
                check(jobs.get() == 2 && receipts == listOf(savedReceipt) && store === opened)
                assertExact("last successful receipt", r7, opened.read(savedKeys))
                saved = r7
                original = opened.pageQuota()
                check(original.pageSize == 4096L && original.maxPages > original.pages)
                limited = opened.pageQuota(original.pages)
                check(limited == original.copy(maxPages = original.pages))
                log("armed", "r=7 nextId=${r7.nextId} sqlite=${settings.version} journal=${settings.journal} " +
                    "synchronous=${settings.synchronous} pageSize=${original.pageSize} pages=${original.pages} " +
                    "originalMax=${original.maxPages} max=${limited.maxPages} availableBytes=${availableBytes()}")
            }

            val r8 = add(r7, 160, 340)
            check(status.await(R.string.unsaved) == listOf(activity.getString(R.string.unsaved)))
            check(status.await(R.string.save_failed) == listOf(activity.getString(R.string.save_failed)))
            state(r8, 7, R.string.save_failed)
            worker {
                val error = checkNotNull(failure)
                fun fromDb(t: Throwable, method: String) = t.stackTrace.any {
                    it.className == SQLiteDatabase::class.java.name && it.methodName == method
                }
                check(error is SQLiteFullException && fromDb(error, "insertOrThrow") &&
                    error.message?.contains("code 13 SQLITE_FULL") == true) { error.stackTraceToString() }
                val cleanup = error.suppressed.toList()
                check(cleanup.size <= 1 && cleanup.all { it is SQLiteException && fromDb(it, "endTransaction") })
                log("sql", "base=7 end=8 stage=insertOrThrow ${error.javaClass.simpleName}: ${error.message}")
                log("cleanup", "stage=endTransaction " + (cleanup.singleOrNull()?.let {
                    "suppressed ${it.javaClass.simpleName}: ${it.message}"
                } ?: "returned"))
                check(store === opened && jobs.get() == 3 && receipts == listOf(savedReceipt) && prepared == listOf(7L))
                check(opened.pageQuota() == limited)
                assertExact("stored baseline after FULL", r7, opened.read(savedKeys))
                log("failed", "live=8 ack=7 stored=7 jobs=3 availableBytes=${availableBytes()}")
            }

            val after = add(r8, 220, 380)
            waitForIdleSync()
            state(after, 7, R.string.save_failed)
            status.expectQuiet()
            val pending = main { trial.prefix() }
            worker {
                check(store === opened && jobs.get() == 3 && attempts.size == 2 && receipts == listOf(savedReceipt))
                check(pending.map { it.revision } == listOf(8L, 9L) && pending.first() === attempts.last().single())
                assertExact("no automatic retry", r7, opened.read(savedKeys))
                log("queued", "live=9 ack=7 stored=7 jobs=3 pending=7->9")
                check(opened.pageQuota(original.maxPages) == original)
                log("restored", "pages=${original.pages} max=${original.maxPages}")
            }
            state(after, 7, R.string.save_failed)
            status.expectQuiet()
            holdRetryReceipt.set(true)
            tap(bounds(activity, R.id.status))
            check(status.await(R.string.unsaved) == listOf(activity.getString(R.string.unsaved)))
            val delivery = checkNotNull(held.poll(10, SECONDS)) { "No held Retry result" }
            state(after, 7, R.string.unsaved)
            worker {
                check(store === opened && jobs.get() == 4 && attempts.size == 3 && attempts.last() == pending)
                check(prepared == listOf(7L, 9L) && receipts == listOf(savedReceipt, retryReceipt))
                assertExact("Retry committed exactly the pending interval", after, opened.read(retryKeys))
                log("held", "base=7 end=9 ack=7 stored=9 jobs=4 receipt=$retryReceipt")
            }
            status.expectQuiet()
            check(handler.post(delivery))
            check(status.await(R.string.saved) == listOf(activity.getString(R.string.saved)))
            state(after, 9, R.string.saved)
            check(main { trial.prefix().isEmpty() } && jobs.get() == 4)
            log("saved", "live=9 ack=9 pending=0")
            opened to after
        }

        main { activity.finish(); app.editDispatchTrial = null }
        waitForIdleSync()
        worker { check(store === retained); retained.close(); store = null }
        val reopened = launch(r9, retryKeys, EditorSession.DeltaTrial { error("Unexpected write after reopen") })
        StatusChanges(this, reopened).use { it.await(R.string.saved) }
        state(r9, 9, R.string.saved, edited = false)
        check(jobs.get() == 5)
        log("reopened", "r=9 nextId=10 ids=5,1,7,8,9 keys=0,1,6,7,8 rawSamples=exact history=empty")
        return "SQLite page quota and same-handle Retry"
    } finally {
        try {
            main { active?.finish(); app.editDispatchTrial = null }
            worker { store?.close() }
        } finally {
            writer.shutdown()
            check(writer.awaitTermination(10, SECONDS))
        }
    }
}
