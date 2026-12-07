package org.sketchfield.prototype.editor

import android.app.Activity
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.graphics.Point
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants.SIGKILL
import android.view.MotionEvent.ACTION_DOWN
import android.view.MotionEvent.ACTION_UP
import android.view.MotionEvent.TOOL_TYPE_ERASER as ERASER
import android.view.MotionEvent.TOOL_TYPE_STYLUS as NIB
import android.view.View
import android.widget.TextView
import org.sketchfield.core.document.PartialEraser
import org.sketchfield.core.document.Stroke
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.ink.InkColor
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.StrokeSample
import org.sketchfield.prototype.backup.PortableBackup
import org.sketchfield.prototype.checkpoint.Draft0
import org.sketchfield.prototype.checkpoint.EditorSession
import org.sketchfield.prototype.editor.SqliteStrokeStore.Receipt
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private enum class SqliteFence(val id: String, val edge: String, val ack: Long, val recovered: Long) {
    PRE_COMMIT("pre-commit", "sql-applied-before-success", 7, 7),
    POST_COMMIT("post-commit", "outer-end-returned-receipt-held", 7, 8),
    AFTER_SAVED("after-saved", "matching-owner-receipt-rendered", 8, 8),
}

private fun fileSizes(db: File): String {
    val wal = db.resolveSibling("${db.name}-wal")
    val shm = db.resolveSibling("${db.name}-shm")
    check(db.isFile && wal.isFile && shm.isFile) { "Expected DB, WAL and SHM in the same test slot" }
    return "db=${db.length()} wal=${wal.length()} shm=${shm.length()}"
}

/** API 31 can attest to the signal independently of the instrumentation's crash result. */
private fun checkKilled(app: UiCheckApplication, old: Int) {
    check(old > 0 && Process.myPid() != old)
    val am = app.getSystemService(ActivityManager::class.java)
    val until = SystemClock.uptimeMillis() + 5_000
    do {
        val exit = am.getHistoricalProcessExitReasons(app.packageName, old, 1).singleOrNull()
        if (exit?.reason == ApplicationExitInfo.REASON_SIGNALED && exit.status == SIGKILL) {
            check(exit.processName == app.packageName && exit.pid == old)
            return
        }
        SystemClock.sleep(50) // Zygote reports the exit asynchronously.
    } while (SystemClock.uptimeMillis() < until)
    error("No SIGKILL exit record for the killed test PID $old")
}

// Remove keys 0 and 2, keeping unsorted IDs 5 then 1. The surviving IDs do not imply the allocator.
internal fun sqliteEraseFixture() = StrokeDocument(7, 7, listOf(
    Stroke(3, listOf(StrokeSample(120.125, 120.0, Long.MIN_VALUE, -0.0f))),
    Stroke(5, listOf(StrokeSample(210.25, 190.0, Long.MIN_VALUE + 1, -0.0f),
        StrokeSample(231.875, 213.25, 41L, -0.125f))),
    Stroke(2, listOf(StrokeSample(380.0, 120.0, Long.MAX_VALUE, 1.25f))),
    Stroke(1, listOf(StrokeSample(Double.fromBits(1), 270.25, Long.MAX_VALUE - 1, Float.fromBits(1)))),
)).snapshot()

private const val CUT_X = 220
private const val CUT_START_Y = 90
private const val CUT_END_Y = 175

// Like erase-v1, this fixture uses painter IDs different from their keys. The sweep replaces
// key 0 in place (two contours), deletes key 2, and leaves the other keys unchanged.
private fun styledCutFixture() = StrokeDocument(7, 7, listOf(
    Stroke(3, listOf(StrokeSample(80.0, 120.0, 19L, -.0f), StrokeSample(360.0, 120.0, 51L, 1.25f)),
        PenSize.THICK, style = InkStyle.HIGHLIGHTER, color = InkColor.YELLOW),
    Stroke(5, listOf(StrokeSample(210.25, 190.0, Long.MIN_VALUE + 1, -0.0f),
        StrokeSample(231.875, 213.25, 41L, -0.125f)), PenSize.THIN, setOf(1), InkStyle.PENCIL, InkColor.BLUE),
    Stroke(2, listOf(StrokeSample(220.0, 148.0, Long.MAX_VALUE, 1.25f)),
        style = InkStyle.FINELINER, color = InkColor.RED),
    Stroke(1, listOf(StrokeSample(Double.fromBits(1), 270.25, Long.MAX_VALUE - 1, Float.fromBits(1)))),
)).snapshot()

private fun styledCut(baseline: StrokeDocument.Snapshot): StrokeDocument.Snapshot {
    val doc = StrokeDocument(baseline.revision, baseline.nextId, baseline.strokes)
    val sweep = PartialEraser(doc, 8.0)
    sweep.moveTo(CUT_X.toDouble(), CUT_START_Y.toDouble())
    sweep.moveTo(CUT_X.toDouble(), CUT_END_Y.toDouble())
    check(sweep.commit())
    val cut = doc[0]
    check(doc.revision == 8L && doc.strokeCount == 3 && cut.id == 3L && cut.breaks == setOf(2) &&
        cut.samples.size == 4 && cut.samples[1].x < CUT_X && cut.samples[2].x > CUT_X &&
        cut.size == PenSize.THICK && cut.style == InkStyle.HIGHLIGHTER && cut.color == InkColor.YELLOW)
    return doc.snapshot()
}

/** Real Activity and EditorSession, with one SQLite handle on one worker through the kill. */
internal fun RedrawCheck.checkSqliteRecovery(cut: Boolean, fenceId: String, oldPid: Int?, fixture: String,
    report: (String) -> Unit): String {
    val styled = when (fixture) {
        "erase-v1" -> false
        "styled-cut-v1" -> true
        else -> error("Unknown SQLite recovery fixture")
    }
    check(Build.VERSION.SDK_INT == 31 && Build.HARDWARE == "ranchu") { "Requires the disposable API 31 emulator" }
    val app = targetContext.applicationContext as UiCheckApplication
    val fence = SqliteFence.entries.single { it.id == fenceId }
    val pid = Process.myPid()
    val slot = app.filesDir.resolve("sqlite-recovery-${if (styled) "ink-" else ""}${fence.id}")
    val db = slot.resolve("sheet.db")
    val run = "fence=${fence.id} pid=$pid slot=${slot.name} fixture=$fixture"

    val baseline = if (styled) styledCutFixture() else sqliteEraseFixture()
    val erased = if (styled) styledCut(baseline)
        else StrokeDocument(8, 7, listOf(baseline.strokes[1], baseline.strokes[3])).snapshot()
    val editedKeys = if (styled) listOf(0L, 1L, 3L) else listOf(1L, 3L)
    val initial = if (cut || fence.recovered == 7L) baseline else erased
    val initialKeys = if (initial === baseline) listOf(0L, 1L, 2L, 3L) else editedKeys
    check(cut == (oldPid == null))
    if (cut) Files.createDirectory(slot.toPath()) // Fail on reuse. Only a new, fixed private slot can be seeded.
    else {
        checkKilled(app, checkNotNull(oldPid))
        report("RECOVERY intact $run oldPid=$oldPid signal=9 ${fileSizes(db)}") // Before SQLite opens it.
    }

    val writer = Executors.newSingleThreadExecutor { Thread(it, "sqlite-recovery-writer") }
    fun <T> worker(work: () -> T) = writer.submit<T> { work() }.get(10, SECONDS)
    fun <T> main(work: () -> T) = FutureTask(work).also(::runOnMainSync).get()
    val handler = Handler(Looper.getMainLooper())
    val hold = AtomicBoolean()
    val held = ArrayBlockingQueue<Runnable>(1)
    val jobs = AtomicInteger()
    val owner = Executor { task ->
        if (Looper.myLooper() != Looper.getMainLooper() && hold.getAndSet(false)) held.add(task)
        else check(handler.post(task))
    }
    val ordered = Executor { jobs.incrementAndGet(); writer.execute(it) }
    val sqlApplied = CountDownLatch(1)
    val published = CountDownLatch(1)
    var store: SqliteStrokeStore? = null // Writer-owned; no close, second open or audit after commit in a cut run.
    var active: Activity? = null
    try {
        if (cut) worker { SqliteStrokeStore.seed(db, baseline) }
        val session = main {
            check(app.editDispatchTrial == null)
            EditorSession(owner, ordered, recover = {
                SqliteStrokeStore.open(db).let { opened ->
                    store = opened
                    val settings = opened.settings() // On the writer connection, before the edit.
                    check(settings.journal == "wal" && settings.synchronous == 2)
                    opened.read(initialKeys).also { doc ->
                        assertExact("open ${fence.id}", initial, doc)
                        report("RECOVERY ${if (cut) "baseline" else "reopened"} $run revision=${initial.revision} " +
                            "ids=${initial.strokes.joinToString(",") { it.id.toString() }} nextId=7 history=empty " +
                            "sqlite=${settings.version} journal=${settings.journal} synchronous=${settings.synchronous}")
                    }
                }
            }, trial = EditorSession.DeltaTrial { batch ->
                val delta = batch.single()
                val opened = checkNotNull(store)
                val want = if (cut) {
                    check(delta.base == 7L && delta.revision == 8L && delta.nextId == 7L)
                    val removed = listOf(0L to 3L, 2L to 2L)
                    if (styled) {
                        check(delta.removed.map { it.order to it.stroke.id } == removed)
                        check(delta.touched.map { it.order to it.stroke.id } == listOf(0L to 3L))
                        Receipt(8, 1, 2, 125) // 9-byte metadata header, one break and four samples.
                    } else {
                        check(!delta.inserts && delta.touched.map { it.order to it.stroke.id } == removed)
                        Receipt(8, 0, 2, 0)
                    }
                } else {
                    val row = delta.touched.single()
                    check(delta.base == initial.revision && delta.revision == initial.revision + 1 &&
                        delta.nextId == 8L && delta.inserts && row.order == initial.revision && row.stroke.id == 7L)
                    Receipt(initial.revision + 1, 1, 0, if (styled) 65L else 56L)
                }
                val receipt = opened.publish(batch) {
                    if (cut && fence == SqliteFence.PRE_COMMIT) {
                        // The read stays on the same worker, in the outer write transaction.
                        assertExact("uncommitted erase and metadata", erased, opened.read(editedKeys))
                        sqlApplied.countDown()
                        // The runner is bounded. Do not time out here and unwind before SIGKILL.
                        CountDownLatch(1).await()
                        error("Unmarked transaction was released instead of killed")
                    }
                }
                // The real outer endTransaction has finished. Returning hands this receipt to EditorSession.io.
                check(receipt == want)
                published.countDown()
                receipt.revision
            }).also { app.editDispatchTrial = it }
        }
        val activity = freshSheet().also { active = it }
        EditorUi(this).awaitEditor(activity)
        fun state(want: StrokeDocument.Snapshot, ack: Long, label: Int, edited: Boolean) = main {
            val page = (activity.findViewById<View>(R.id.sheet) as EditorPane).page
            val doc = checkNotNull(page.document)
            val live = doc.snapshot()
            check(session.acknowledged == ack && live.revision == want.revision && live.nextId == want.nextId &&
                live.strokes.map { it.id } == want.strokes.map { it.id }) { "Wrong live state or acknowledgement at $run" }
            check(activity.hasWindowFocus() && activity.findViewById<TextView>(R.id.status).text.toString() ==
                activity.getString(label)) { "Wrong Activity receipt at $run" }
            check(doc.canUndo == edited && !doc.canRedo && activity.findViewById<View>(R.id.undo).isEnabled == edited)
            assertExact("attached Activity", want, doc, expectEmptyHistory = !edited)
        }
        StatusChanges(this, activity).use { status ->
            status.await(R.string.saved)
            state(initial, initial.revision, R.string.saved, edited = false)
            check(jobs.get() == 1)
            hold.set(true)
            val box = bounds(activity, R.id.sheet)
            check(box.width() > 450 && box.height() > 400)
            val after = if (cut) {
                if (styled) {
                    main { (activity.findViewById<View>(R.id.sheet) as EditorPane).page.partialErase = true }
                    val events = SheetEvents(activity)
                    events.send(ACTION_DOWN, RedrawCheck.Pointer(19, NIB, Point(box.left + CUT_X, box.top + CUT_START_Y)))
                    events.send(ACTION_UP, RedrawCheck.Pointer(19, NIB, Point(box.left + CUT_X, box.top + CUT_END_Y)))
                } else contact(ERASER, Point(box.left + 50, box.top + 120), Point(box.left + 440, box.top + 120))
                erased
            } else {
                // Exact Android events on the displayed sheet; keep the offered samples as the oracle.
                if (styled) main {
                    (activity.findViewById<View>(R.id.sheet) as EditorPane).page.apply {
                        penStyle = InkStyle.PENCIL
                        inkColor = InkColor.GREEN
                        penSize = PenSize.THIN
                    }
                }
                val events = SheetEvents(activity)
                val a = events.send(ACTION_DOWN, RedrawCheck.Pointer(19, NIB, Point(box.left + 120, box.top + 350), 0.25f))
                val b = events.send(ACTION_UP, RedrawCheck.Pointer(19, NIB, Point(box.left + 160, box.top + 350), 0.75f))
                val dot = Stroke(7, listOf(StrokeSample(120.0, 350.0, a, 0.25f), StrokeSample(160.0, 350.0, b, 0.75f)),
                    if (styled) PenSize.THIN else PenSize.MEDIUM, style = if (styled) InkStyle.PENCIL else InkStyle.PEN,
                    color = if (styled) InkColor.GREEN else InkColor.BLACK)
                StrokeDocument(initial.revision + 1, 8, initial.strokes + dot).snapshot()
            }
            status.await(R.string.unsaved)
            if (cut && fence == SqliteFence.PRE_COMMIT) {
                check(sqlApplied.await(10, SECONDS) && published.count == 1L && held.isEmpty())
            } else {
                val receipt = checkNotNull(held.poll(10, SECONDS)) { "No held owner receipt at $run" }
                check(published.count == 0L) { "Held work was not a successful publish at $run" }
                state(after, initial.revision, R.string.unsaved, edited = true)
                status.expectQuiet()
                if (!cut || fence == SqliteFence.AFTER_SAVED) {
                    check(handler.post(receipt)) // Deliver that exact EditorSession.io owner runnable.
                    status.await(R.string.saved)
                    state(after, after.revision, R.string.saved, edited = true)
                }
            }
            check(jobs.get() == 2) { "An unexpected writer job was submitted at $run" }
            status.expectQuiet()
            if (cut) {
                val saved = fence == SqliteFence.AFTER_SAVED
                state(after, fence.ack, if (saved) R.string.saved else R.string.unsaved, edited = true)
                report("RECOVERY KILL $run edge=${fence.edge} base=7 live=8 ack=${fence.ack} " +
                    "label=${if (saved) "Saved" else "Unsaved"} expected=${fence.recovered} ${fileSizes(db)}")
                Os.kill(pid, SIGKILL)
                error("SIGKILL returned at $run")
            }
            worker {
                val opened = checkNotNull(store)
                assertExact("resumed write", after, opened.read(initialKeys + initial.revision))
                if (styled) {
                    val encoded = ByteArrayOutputStream()
                    val seal = Draft0.write(opened.captureBackup(after.revision), encoded)
                    val bytes = encoded.toByteArray()
                    Draft0.verify(bytes.inputStream(), seal)
                    val restored = PortableBackup.readForRestore { bytes.inputStream() }
                    val copy = slot.resolve("portable-copy.db")
                    check(!copy.exists())
                    SqliteStrokeStore.seed(copy, restored)
                    SqliteStrokeStore.open(copy).use { assertExact("portable SQLite copy", after, it.read()) }
                    assertExact("backup left source intact", after, opened.read(initialKeys + initial.revision))
                    report("RECOVERY portable $run saved=${after.revision} brush=exact contours=exact source=intact")
                }
            }
            report("RECOVERY resumed $run base=${initial.revision} saved=${after.revision} nextId=8")
        }
        return "SQLite process recovery ${fence.id}"
    } finally {
        if (!cut) {
            main { active?.finish(); app.editDispatchTrial = null }
            worker { store?.close() }
        }
        // The killed invocation cannot get here. No invocation deletes the fixture or its sidecars.
        writer.shutdown()
    }
}
