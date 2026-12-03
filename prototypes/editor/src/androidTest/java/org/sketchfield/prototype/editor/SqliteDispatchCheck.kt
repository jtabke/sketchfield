package org.sketchfield.prototype.editor

import android.app.Activity
import android.graphics.Point
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent.TOOL_TYPE_ERASER as ERASER
import android.view.MotionEvent.TOOL_TYPE_STYLUS as NIB
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.widget.TextView
import org.sketchfield.core.document.Stroke
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.ink.StrokeSample
import org.sketchfield.prototype.checkpoint.EditorSession
import org.sketchfield.prototype.editor.SqliteStrokeStore.Receipt
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Real Activity and input dispatcher, with independently controlled transaction and receipt fences. */
internal fun RedrawCheck.checkSqliteDispatch(report: (String) -> Unit): String {
    val app = targetContext.applicationContext as UiCheckApplication
    val root = Files.createTempDirectory(app.cacheDir.toPath(), "sqlite-dispatch-").toFile()
    val file = root.resolve("sheet.db")
    val writer = Executors.newSingleThreadExecutor { Thread(it, "sqlite-dispatch-writer") }
    fun <T> worker(work: () -> T) = writer.submit<T> { work() }.get(10, SECONDS)
    fun <T> main(work: () -> T) = FutureTask(work).also(::runOnMainSync).get()

    val release = CountDownLatch(1)
    val parked = CountDownLatch(1)
    val holdNextReceipt = AtomicBoolean()
    val held = LinkedBlockingQueue<Runnable>(1)
    val stopping = AtomicBoolean()
    val jobs = AtomicInteger()
    val handler = Handler(Looper.getMainLooper())
    val owner = Executor { task ->
        if (!stopping.get()) {
            if (Looper.myLooper() != Looper.getMainLooper() && holdNextReceipt.getAndSet(false)) held.add(task)
            else check(handler.post(task))
        }
    }
    val ordered = Executor { job -> jobs.incrementAndGet(); writer.execute(job) }
    val attempts = arrayListOf<Pair<Long, Long>>() // Writer-owned, including reads of these logs.
    val receipts = arrayListOf<Receipt>()
    val abort = IOException("Injected after batch effects and metadata, before commit")
    var rollbacks = 0
    fun session() = EditorSession(owner, ordered, recover = { SqliteStrokeStore.open(file).use { it.read() } },
        trial = EditorSession.DeltaTrial { batch ->
            attempts.add(batch.first().base to batch.last().revision)
            val receipt = try {
                SqliteStrokeStore.open(file).use { store ->
                    store.publish(batch) {
                        when (attempts.size) {
                            1 -> {
                                parked.countDown()
                                check(release.await(10, SECONDS)) { "First write was not released" }
                            }
                            2 -> throw abort
                        }
                    }
                }
            } catch (e: Exception) {
                if (e === abort) rollbacks++
                throw e
            }
            receipts.add(receipt)
            receipt.revision
        })

    // Two hits separated by a kept stroke in painter order; IDs are deliberately not ordered.
    val seed = StrokeDocument(3, 4, listOf(
        Stroke(3, listOf(StrokeSample(120.0, 120.0, Long.MIN_VALUE, -0.0f))),
        Stroke(1, listOf(StrokeSample(250.0, 190.0, 10L, 0.5f))),
        Stroke(2, listOf(StrokeSample(380.0, 120.0, Long.MAX_VALUE, 1.25f))),
    )).snapshot()
    val seedIds = listOf(3L, 1L, 2L)

    fun page(activity: Activity) = (activity.findViewById<View>(R.id.sheet) as EditorPane).page
    fun state(activity: Activity, live: Long, ack: Long, nextId: Long, status: Int, ids: List<Long>) = main {
        val capture = checkNotNull(page(activity).document).snapshot() // Test audit only, not a lift or writer capture.
        val label = activity.findViewById<TextView>(R.id.status).text.toString()
        check(app.editDispatchTrial?.acknowledged == ack && capture.revision == live &&
            capture.nextId == nextId && capture.strokes.map { it.id } == ids && label == activity.getString(status)) {
            "Expected live=$live ack=$ack nextId=$nextId IDs=$ids label=${activity.getString(status)}; " +
                "found live=${capture.revision} ack=${app.editDispatchTrial?.acknowledged} nextId=${capture.nextId} " +
                "IDs=${capture.strokes.map { it.id }} label=$label"
        }
        capture
    }
    fun read() = worker { SqliteStrokeStore.open(file).use { it.read() } }
    fun screen(activity: Activity): (Int, Int) -> Point {
        val box = bounds(activity, R.id.sheet)
        check(box.width() > 450 && box.height() > 400) { "Need the cached large AVD profile: $box" }
        return { x, y -> Point(box.left + x, box.top + y) }
    }

    var active: Activity? = null
    try {
        worker {
            SqliteStrokeStore.seed(file, seed)
            val settings = SqliteStrokeStore.open(file).use { it.settings() }
            report("DISPATCH sqlite=${settings.version} journal=${settings.journal} synchronous=${settings.synchronous}")
            check(settings.journal == "wal" && settings.synchronous == 2)
        }
        main { app.editDispatchTrial = session() }
        val first = freshSheet().also { active = it }
        val ui = EditorUi(this)
        ui.awaitEditor(first)
        val stale = main { page(first).commitEdit }
        val firstMark = StatusChanges(this, first).use { status ->
            status.await(R.string.saved)
            state(first, 3, 3, 4, R.string.saved, seedIds)
            val at = screen(first)
            contact(ERASER, at(50, 300), at(440, 300)) // Miss: no edit or save.
            status.expectQuiet()
            check(jobs.get() == 1)
            holdNextReceipt.set(true)
            // DOWN/UP only; do not make sample-count assertions about platform MOVE resampling.
            contact(NIB, at(120, 350), at(160, 350), beforeLift = status::expectQuiet)
            status.await(R.string.unsaved)
            check(parked.await(10, SECONDS)) { "Writer did not reach its pre-commit fence" }
            val r4 = state(first, 4, 3, 5, R.string.unsaved, seedIds + 4L)
            val ends = r4.strokes.last().samples.map { it.x to it.y }
            check(ends == listOf(120.0 to 350.0, 160.0 to 350.0)) { "Unexpected delivered nib samples: $ends" }
            contact(NIB, at(220, 350))
            contact(NIB, at(280, 350))
            state(first, 6, 3, 7, R.string.unsaved, seedIds + listOf(4L, 5L, 6L))
            check(jobs.get() == 2 && held.isEmpty())
            status.expectQuiet()
            report("DISPATCH live=6 ack=3 while [3,4] was stalled; only one writer submitted")
            r4
        }

        release.countDown()
        val firstReceipt = checkNotNull(held.poll(10, SECONDS)) { "Expected a held, post-commit receipt" }
        assertExact("commit while owner receipt held", firstMark, read())
        val second = freshSheet().also { active = it }
        ui.awaitEditor(second)
        val at = screen(second)
        val ids = seedIds + listOf(4L, 5L, 6L, 7L)
        StatusChanges(this, second).use { status ->
            status.await(R.string.unsaved)
            state(second, 6, 3, 7, R.string.unsaved, ids.dropLast(1))
            main {
                check(page(first).document == null)
                stale { error("Revoked Activity accepted an edit") }
                first.findViewById<View>(R.id.undo).performClick()
            }
            contact(NIB, at(340, 350)) // Accept another real lift after commit but before receipt.
            val offered = uiAutomation.executeAndWaitForEvent(
                { contact(NIB, at(400, 350)) },
                { event -> event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
                    event.text.any { it.toString() == second.getString(R.string.dispatch_edit_refused) } },
                5_000L,
            )
            @Suppress("DEPRECATION") // The API 31 event still uses a pool.
            offered.recycle()
            val full = state(second, 7, 3, 8, R.string.unsaved, ids)
            check(full.strokes.takeLast(3).map { stroke -> stroke.samples.map { it.x to it.y } } ==
                listOf(220, 280, 340).map { x -> List(2) { x.toDouble() to 350.0 } })
            check(jobs.get() == 2)
            status.expectQuiet()
            report("DISPATCH held receipt: reattached, stale callback blocked, live=7 ack=3, fifth pending lift refused")

            check(handler.post(firstReceipt))
            check(status.await(R.string.save_failed) == listOf(second.getString(R.string.save_failed)))
            state(second, 7, 4, 8, R.string.save_failed, ids)
            check(worker { rollbacks } == 1)
            assertExact("rolled back [4,7]", firstMark, read())
            val erasedIds = ids.filter { it != 3L && it != 2L }
            contact(ERASER, at(50, 120), at(440, 120))
            val erased = state(second, 8, 4, 8, R.string.save_failed, erasedIds)
            check(jobs.get() == 3) // Accepted erasure while failed; no automatic retry.
            status.expectQuiet()
            tap(bounds(second, R.id.status))
            check(status.await(R.string.unsaved) == listOf(second.getString(R.string.unsaved)))
            status.await(R.string.saved)
            state(second, 8, 8, 8, R.string.saved, erasedIds)
            assertExact("Retry committed [4,8]", erased, read())
            report("DISPATCH rollback kept r4; Retry acknowledged r8 with all three marks and the later erasure")

            ui.undo(second)
            status.await(R.string.unsaved)
            status.await(R.string.saved)
            val restored = state(second, 9, 9, 8, R.string.saved, ids)
            assertExact("Undo restored both original keys", restored, read())
            ui.redo(second)
            status.await(R.string.unsaved)
            status.await(R.string.saved)
            val final = state(second, 10, 10, 8, R.string.saved, erasedIds)
            worker {
                check(attempts == listOf(3L to 4L, 4L to 7L, 4L to 8L, 8L to 9L, 9L to 10L))
                check(receipts == listOf(Receipt(4, 1, 0, 56), Receipt(8, 3, 2, 168),
                    Receipt(9, 2, 0, 56), Receipt(10, 0, 2, 0)))
                SqliteStrokeStore.open(file).use { store ->
                    val stale = SqliteStrokeStore.Change(9, 10, 8, delete = listOf(1))
                    check(runCatching { store.publish(stale) }.exceptionOrNull() is SqliteStrokeStore.StaleBase)
                    assertExact("stale base kept r10", final, store.read())
                }

                // Simulate an unreadable saved file only by corrupting a private copy after close.
                val broken = file.copyTo(root.resolve("unreadable.db"))
                val bytes = broken.readBytes().also { it[0] = 0 }
                broken.writeBytes(bytes)
                check(runCatching { SqliteStrokeStore.open(broken).use { it.read() } }.isFailure)
                check(broken.readBytes().contentEquals(bytes)) { "Open replaced or modified the unreadable database" }
            }

            main { second.finish() }
            waitForIdleSync()
            main { app.editDispatchTrial = session() }
            val reopened = freshSheet().also { active = it }
            StatusChanges(this, reopened).use { it.await(R.string.saved) }
            state(reopened, 10, 10, 8, R.string.saved, erasedIds)
            main { assertExact("recovered Activity", final, checkNotNull(page(reopened).document)) }
            report("DISPATCH exact r10 reopen: IDs=$erasedIds nextId=8 samples and empty history verified; " +
                "stale base and unreadable-copy checks passed")
        }
        return "SQLite dispatch: real Android lifts, reattachment, pre-commit rollback, Retry, Undo/Redo and exact reopen"
    } finally {
        stopping.set(true)
        release.countDown()
        main { active?.finish(); app.editDispatchTrial = null }
        writer.shutdown()
        check(writer.awaitTermination(10, SECONDS))
        check(root.deleteRecursively())
    }
}
