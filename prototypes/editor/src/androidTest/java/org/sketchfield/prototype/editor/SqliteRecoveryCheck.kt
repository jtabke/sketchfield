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
import org.sketchfield.core.document.Stroke
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.ink.StrokeSample
import org.sketchfield.prototype.checkpoint.EditorSession
import org.sketchfield.prototype.editor.SqliteStrokeStore.Receipt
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

/** Real Activity and EditorSession, with one SQLite handle on one worker through the kill. */
internal fun RedrawCheck.checkSqliteRecovery(cut: Boolean, fenceId: String, oldPid: Int?, report: (String) -> Unit): String {
    check(Build.VERSION.SDK_INT == 31 && Build.HARDWARE == "ranchu") { "Requires the disposable API 31 emulator" }
    val app = targetContext.applicationContext as UiCheckApplication
    val fence = SqliteFence.entries.single { it.id == fenceId }
    val pid = Process.myPid()
    val slot = app.filesDir.resolve("sqlite-recovery-${fence.id}")
    val db = slot.resolve("sheet.db")
    val run = "fence=${fence.id} pid=$pid slot=${slot.name} fixture=erase-v1"

    // Independent order/revision oracle. Remove keys 0 and 2, keeping unsorted IDs 5 then 1.
    // The allocator must not be inferred from the surviving IDs. Compare raw sample bits on reopen.
    val strokes = listOf(
        Stroke(3, listOf(StrokeSample(120.125, 120.0, Long.MIN_VALUE, -0.0f))),
        Stroke(5, listOf(StrokeSample(210.25, 190.0, Long.MIN_VALUE + 1, -0.0f),
            StrokeSample(231.875, 213.25, 41L, -0.125f))),
        Stroke(2, listOf(StrokeSample(380.0, 120.0, Long.MAX_VALUE, 1.25f))),
        Stroke(1, listOf(StrokeSample(Double.fromBits(1), 270.25, Long.MAX_VALUE - 1, Float.fromBits(1)))),
    )
    val baseline = StrokeDocument(7, 7, strokes).snapshot()
    val erased = StrokeDocument(8, 7, listOf(strokes[1], strokes[3])).snapshot()
    val initial = if (cut || fence.recovered == 7L) baseline else erased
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
                    opened.read().also { doc ->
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
                    check(delta.base == 7L && delta.revision == 8L && delta.nextId == 7L && !delta.inserts)
                    check(delta.touched.map { it.order to it.stroke.id } == listOf(0L to 3L, 2L to 2L))
                    Receipt(8, 0, 2, 0)
                } else {
                    val row = delta.touched.single()
                    check(delta.base == initial.revision && delta.revision == initial.revision + 1 &&
                        delta.nextId == 8L && delta.inserts && row.order == initial.revision && row.stroke.id == 7L)
                    Receipt(initial.revision + 1, 1, 0, 56)
                }
                val receipt = opened.publish(batch) {
                    if (cut && fence == SqliteFence.PRE_COMMIT) {
                        // The read stays on the same worker, in the outer write transaction.
                        assertExact("uncommitted deletes and metadata", erased, opened.read())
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
            if (!edited) assertExact("attached Activity", want, doc)
        }
        StatusChanges(this, activity).use { status ->
            status.await(R.string.saved)
            state(initial, initial.revision, R.string.saved, edited = false)
            check(jobs.get() == 1)
            hold.set(true)
            val box = bounds(activity, R.id.sheet)
            check(box.width() > 450 && box.height() > 400)
            val after = if (cut) {
                contact(ERASER, Point(box.left + 50, box.top + 120), Point(box.left + 440, box.top + 120))
                erased
            } else {
                // Exact Android events on the displayed sheet; keep the offered samples as the oracle.
                val events = SheetEvents(activity)
                val a = events.send(ACTION_DOWN, RedrawCheck.Pointer(19, NIB, Point(box.left + 120, box.top + 350), 0.25f))
                val b = events.send(ACTION_UP, RedrawCheck.Pointer(19, NIB, Point(box.left + 160, box.top + 350), 0.75f))
                val dot = Stroke(7, listOf(StrokeSample(120.0, 350.0, a, 0.25f), StrokeSample(160.0, 350.0, b, 0.75f)))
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
            worker { assertExact("resumed write", after, checkNotNull(store).read()) }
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
