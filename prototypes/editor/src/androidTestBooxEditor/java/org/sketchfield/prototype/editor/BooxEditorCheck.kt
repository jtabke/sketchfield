package org.sketchfield.prototype.editor

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.graphics.Point
import android.graphics.Rect
import android.graphics.Region
import android.graphics.RegionIterator
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import org.sketchfield.core.ink.StrokeSample
import org.sketchfield.prototype.checkpoint.PrototypeCheckpoint
import java.nio.file.Files
import java.util.concurrent.FutureTask

/** Substitute the SDK connection at inflation in the TEST process only. The sheet, SurfaceHolder,
 * toolbar, session, document, brush and checkpoint writer are the application's actual ones. */
class BooxEditorCheck : RedrawCheck() {
    private var stream = false
    private var failOpen = false
    private var lateErase: PenPoint? = null
    private lateinit var pen: Fake
    private inner class Fake : PenPreview {
        override val pressureMax = 4096f
        lateinit var events: RawContact
        var width = 0f
        var closed = false
        var renderCalls = 0
        override fun open(view: View, limit: Rect, width: Float, input: RawContact) {
            check(limit == Rect(0, 0, view.width, view.height))
            events = input; this.width = width
            if (failOpen) {
                val hit = checkNotNull(lateErase)
                input.begin(true, hit); input.end(true, hit)
                error("synthetic partial attach")
            }
        }
        override fun render(enabled: Boolean) { check(!closed); renderCalls++ }
        override fun close() {
            check(!closed); closed = true
            lateErase?.let { events.begin(true, it); events.end(true, it) } // stale even within close()
        }
    }

    override fun onCreate(arguments: Bundle?) {
        stream = arguments?.getString("check") == "raw-stream"
        super.onCreate(arguments)
    }
    override fun callActivityOnCreate(activity: Activity, icicle: Bundle?) {
        if (stream && activity is EditorActivity) {
            activity.layoutInflater.factory = LayoutInflater.Factory { name, context, attrs ->
                if (name == BooxEditorSheet::class.java.name)
                    BooxEditorSheet(context, attrs) { Fake().also { pen = it } } else null
            }
        }
        super.callActivityOnCreate(activity, icicle)
    }

    override fun onStart() {
        if (!stream) { super.onStart(); return } // existing redraw / checkpoint checks on actual fallback
        val result = try { checkStream(); "PASS: SDK-stream handoff to the editable, saved page (fake preview)" }
        catch (e: Exception) { "FAIL: ${(e.cause ?: e).stackTraceToString()}" }
        finish(if (result.startsWith("PASS:")) Activity.RESULT_OK else Activity.RESULT_CANCELED,
            Bundle().apply { putString(REPORT_KEY_STREAMRESULT, "\n$result\n") })
    }

    private fun <T> main(action: () -> T): T = FutureTask(action).also(::runOnMainSync).get()

    private fun report(message: String) = sendStatus(0, Bundle().apply {
        putString(REPORT_KEY_STREAMRESULT, "\n$message\n")
    })

    private fun checkStream() {
        val app = targetContext.applicationContext as UiCheckApplication
        val dir = app.sketchDirectory()
        Files.deleteIfExists(dir.resolve(PrototypeCheckpoint.NAME))
        val activity = freshSheet()
        StatusChanges(this, activity).use { it.await(R.string.new_sheet) }
        var sheet = activity.findViewById<BooxEditorSheet>(R.id.sheet)
        val at = grid(activity)
        val area = bounds(activity, R.id.sheet)
        check(bounds(activity, R.id.toolbar).bottom <= area.top)
        fun point(p: Point, force: Float, t: Long) = PenPoint((p.x-area.left).toFloat(), (p.y-area.top).toFloat(), force, t)
        val a = point(at(2,3), 1024f, 9); val b = point(at(4,3), 2048f, 10); val c = point(at(6,3), 3072f, 10)
        val dot = point(at(9,6), 4096f, 12)
        val stray = point(at(4,6), 4096f, 10)
        fun sample(p: PenPoint) = StrokeSample(p.x.toDouble(), p.y.toDouble(), p.timeMs, p.force / 4096f)
        fun stored() = checkNotNull(PrototypeCheckpoint.recover(dir))
        fun checkTitle(editor: Activity, label: Int) {
            val text = main { editor.findViewById<TextView>(R.id.sheet_title).text.toString() }
            check(text == editor.getString(R.string.editor_pen_title, editor.getText(R.string.temporary_sketch), editor.getText(label)))
            check(bounds(editor, R.id.sheet) == area) { "Pen label moved the writable sheet" }
        }
        fun diag() = main { sheet.penDiagnostics() }
        fun field(key: String) = diag().substringAfter("$key=").substringBefore(' ')
        fun awaitReader(want: String) {
            val until = SystemClock.uptimeMillis() + 4000
            while (field("reader") != want) {
                check(SystemClock.uptimeMillis() < until) {
                    "Wanted $want: ${diag()} focus/attached/doc=" + main {
                        "${sheet.hasWindowFocus()}/${sheet.isAttachedToWindow}/${sheet.page.document != null}"
                    }
                }
                waitForIdleSync(); SystemClock.sleep(15)
            }
        }
        awaitReader("sdk"); waitForIdleSync()
        checkTitle(activity, R.string.raw_attached)
        val initial = pen
        check(initial.width == 4f)
        val requests = field("requests"); val posts = field("surfacePosts")
        main {
            initial.events.begin(false, a)
            repeat(30) { initial.events.move(false, stray.copy(timeMs = it.toLong())) }
            initial.events.list(false, listOf(b))
        }
        contact(MotionEvent.TOOL_TYPE_STYLUS, at(4,6), at(6,6), via = at(5,6)) // competing Android stream
        expect("no app live track", emptyList(), listOf(at(2,3), at(4,3), at(4,6), at(6,6)))
        check(field("requests") == requests && field("surfacePosts") == posts && initial.renderCalls == 0)
        check(main { sheet.page.document!!.revision == 0L &&
            activity.findViewById<TextView>(R.id.status).text == activity.getText(R.string.new_sheet) })

        // The second BEGIN beats the queued post. The first lift is saved but not painted through it.
        editAndSave(activity) { main {
            initial.events.end(false, c); initial.events.end(false, c)
            initial.events.begin(false, stray)
        } }
        waitForIdleSync()
        check(field("rawAdds") == "1" && field("surfacePosts") == posts)
        val expected = listOf(a,b,c).map(::sample)
        check(stored()[0].samples == expected)

        editAndSave(activity) { main {
            val t = SystemClock.uptimeMillis()
            val cancel = MotionEvent.obtain(t, t, MotionEvent.ACTION_CANCEL, 1,
                arrayOf(MotionEvent.PointerProperties().apply { id=2; toolType=MotionEvent.TOOL_TYPE_STYLUS }),
                arrayOf(MotionEvent.PointerCoords()), 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_STYLUS, 0)
            try { sheet.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
            check(initial.closed && pen !== initial)
            pen.events.begin(false, dot)
            initial.events.begin(false, stray); initial.events.list(false, listOf(stray)); initial.events.end(false, stray)
            pen.events.end(false, dot)
        } }
        check(stored().let { it.revision == 2L && it.strokeCount == 2 && it[0].samples == expected })
        expect("lift plus immediate cancel/recontact", listOf(at(4,3), at(9,6)), listOf(at(4,6), at(5,6)))

        // Two real Android nib contacts, but the first SDK draft has no END. Neither Android
        // location is an SDK sample. In the erase case the abandoned-to-dot connector crosses
        // the saved line; only the dot is actually under the second SDK contact.
        val abandoned = point(at(1,2), 512f, 30)
        val next = dot.copy(timeMs = 32)
        fun missingEnd(erase: Boolean, sdkFirst: Boolean) {
            val rev = main { sheet.page.document!!.revision }
            contact(MotionEvent.TOOL_TYPE_STYLUS, at(3,9)) { main { pen.events.begin(erase, abandoned) } }
            fun beginNext() = main {
                pen.events.begin(erase, next)
                pen.events.list(erase, listOf(next))
            }
            if (sdkFirst) beginNext()
            contact(MotionEvent.TOOL_TYPE_STYLUS, at(7,9)) { if (!sdkFirst) beginNext() }
            main {
                check(sheet.page.document!!.revision == rev) { "Android contact or SDK list edited before END" }
                pen.events.end(erase, next); pen.events.end(erase, next)
            }
        }
        fun history(id: Int) = editAndSave(activity) { main { activity.findViewById<View>(id).performClick() } }
        fun savedStrokes() = stored().snapshot().strokes.map { it.id to it.samples }
        val original = savedStrokes()
        val base = stored().revision
        editAndSave(activity) { missingEnd(erase = false, sdkFirst = false) }
        val added = savedStrokes()
        check(stored().revision == base + 1 && added.dropLast(1) == original)
        history(R.id.undo)
        check(savedStrokes() == original)
        editAndSave(activity) { missingEnd(erase = true, sdkFirst = true) }
        val survivors = savedStrokes()
        check(stored().revision == base + 3)
        history(R.id.undo)
        check(savedStrokes() == original && stored().revision == base + 4)
        val justNext = sample(next)
        check(added.last().second == listOf(justNext) && survivors == original.take(1)) {
            "Expected SDK dot $justNext and surviving line ${original.first().first}; " +
                "saved ink=${added.last().second}, survivors=${survivors.map { it.first }}"
        }

        // END(A) arrives after DOWN(B) but before BEGIN(B). The line between the contacts is
        // an unrelated guard; in erase mode only the original dot is under B's sweep.
        val first = listOf(point(at(1,1), 512f, 40), point(at(2,1), 1536f, 41), point(at(3,1), 2560f, 42))
        val second = listOf(point(at(8,6), 3072f, 50), dot.copy(timeMs = 51), point(at(10,6), 2048f, 52))
        for (eraseB in listOf(false, true)) {
            awaitReader("sdk"); waitForIdleSync()
            val before = stored().snapshot()
            val postsBefore = field("surfacePosts").toLong()
            val sdk = pen.events
            fun beginB() = main { sdk.begin(eraseB, second.first()); sdk.list(eraseB, second) }
            contact(MotionEvent.TOOL_TYPE_STYLUS, at(3,9)) { main { sdk.begin(false, first.first()); sdk.list(false, first) } }
            var revisionAtEndA = -1L
            contact(MotionEvent.TOOL_TYPE_STYLUS, at(7,9)) {
                revisionAtEndA = main {
                    check(sheet.page.document!!.revision == before.revision)
                    sdk.end(false, first.last())
                    sheet.page.document!!.revision
                }
                waitForIdleSync()
                check(field("surfacePosts").toLong() == postsBefore) { "END(A) posted over DOWN(B)" }
                if (!eraseB) beginB()
            }
            if (eraseB) {
                // B's Android UP precedes its SDK callbacks. Do not strand A's deferred post.
                waitForIdleSync()
                check(field("surfacePosts").toLong() == postsBefore + 1) { "UP(B) did not release A's post" }
                beginB()
            }
            main { sdk.end(eraseB, second.last()) }
            StatusChanges(this, activity).use { it.await(R.string.saved) }
            waitForIdleSync()
            val both = savedStrokes() // Reopen the checkpoint, not the live document.
            val revision = stored().revision
            val expectedPosts = if (eraseB) 2 else 1 // A already posted at Android UP in the erase case.
            check(field("surfacePosts").toLong() == postsBefore + expectedPosts)
            history(R.id.undo)
            val afterUndo = savedStrokes()
            val withA = original + (before.nextId to first.map(::sample))
            val wanted = if (eraseB) withA - original.last() else withA + (before.nextId + 1 to second.map(::sample))
            check(revisionAtEndA == before.revision + 1 && revision == before.revision + 2 &&
                both == wanted && afterUndo == withA) {
                "Late END (eraseB=$eraseB), r${before.revision} -> r$revisionAtEndA -> r$revision; " +
                    "reopened=$both, after Undo=$afterUndo"
            }
            expect("ordered ENDs (eraseB=$eraseB): Undo B leaves A, guard and dot",
                listOf(at(2,1), at(4,3), at(9,6)), listOf(at(8,6), at(10,6)))
            history(R.id.undo)
            check(savedStrokes() == original && stored().revision == before.revision + 4)
        }

        val prePinch = pen
        movePair(at(2,3), at(4,3), at(1,4), at(5,4)) // 2x about column 3; also pan down one row
        awaitReader("sdk")
        check(prePinch.closed && pen.width == 8f)
        expect("real page replay after pinch + pan", listOf(at(5,4)), listOf(at(4,3)))
        history(R.id.undo); history(R.id.undo)
        expect("Undo raw vectors", emptyList(), listOf(at(5,4)))
        val ui = EditorUi(this)
        editAndSave(activity) { ui.redo(activity) }
        awaitReader("sdk")
        expect("Redo original vector", listOf(at(5,4)), listOf(at(4,3)))
        check(stored()[0].samples == expected)
        val eraser = point(at(5,4), 1024f, 22)
        editAndSave(activity) { main { pen.events.begin(true, eraser); pen.events.end(true, eraser) } }
        check(field("rawErases") == "3" && stored().strokeCount == 0)
        history(R.id.undo)
        val before = stored()
        check(before.strokeCount == 1 && before[0].samples == expected)

        uiAutomation.serviceInfo = uiAutomation.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        val restore = targetContext.getString(R.string.restore_copy)
        fun dismissMore(editor: Activity, revision: Long, reader: String) {
            val item = ui.await("focused More popup") {
                it.text?.toString() == restore && it.isVisibleToUser && it.window?.isFocused == true
            }
            // The label identifies the menu, not its hit target. Subtract the entire window in
            // screen coordinates; a sheet grid point can be inside the menu at higher density.
            val popup = Rect().also(checkNotNull(item.window)::getBoundsInScreen)
            val page = bounds(editor, R.id.sheet)
            val parts = RegionIterator(Region(page).apply { op(popup, Region.Op.DIFFERENCE) })
            val part = Rect()
            val clear = Rect()
            while (parts.next(part)) {
                if (part.width() * part.height() > clear.width() * clear.height()) clear.set(part)
            }
            check(!popup.isEmpty && !clear.isEmpty) { "No verified outside tap: sheet=$page More=$popup" }
            check(field("reader") == "suspended" && field("editable") == "false" &&
                main { sheet.page.document?.revision == revision }) { "More open at r$revision: ${diag()}" }

            val outside = Point(clear.centerX(), clear.centerY())
            report("Focused More=$popup over sheet=$page: suspended at r$revision; tapping $outside")
            contact(MotionEvent.TOOL_TYPE_FINGER, outside)
            awaitReader(reader)
            check(field("editable") == "true" && main {
                sheet.hasWindowFocus() && sheet.isAttachedToWindow && sheet.page.document?.revision == revision
            }) { "After outside tap at r$revision: ${diag()}" }
            report("After outside tap: sheet focused and attached, editable $reader, r$revision unchanged")
        }

        // Pause/focus/menu paths retire the receiver. A failed replacement must close its partial
        // helper, never let a synchronous or late eraser callback mutate the recovered document.
        val old = pen
        main {
            lateErase = eraser
            activity.findViewById<View>(R.id.more).performClick()
            check(old.closed)
            old.events.begin(true, eraser); old.events.end(true, eraser)
            failOpen = true
        }
        dismissMore(activity, before.revision, "android")
        checkTitle(activity, R.string.raw_fallback)
        check(pen !== old && pen.closed && field("fallback").startsWith("attach-"))
        editAndSave(activity) { contact(MotionEvent.TOOL_TYPE_ERASER, at(5,4)) }
        check(stored().let { it.strokeCount == 0 && it.revision == before.revision + 1 })
        history(R.id.undo)
        expect("portable eraser undone, SDK ink intact", listOf(at(5,4)), listOf(at(4,3)))

        // With a healthy replacement, one clean nib contact after dismissal must save exactly
        // one SDK stroke. Start on the original line so the later clean eraser hits both.
        main { failOpen = false }
        val reopened = freshSheet()
        sheet = reopened.findViewById(R.id.sheet)
        awaitReader("sdk")
        val priorRevision = stored().revision
        val priorPen = pen
        main { reopened.findViewById<View>(R.id.more).performClick(); check(priorPen.closed) }
        dismissMore(reopened, priorRevision, "sdk")
        val fresh = pen
        check(fresh !== priorPen && !fresh.closed)
        val start = b.copy(timeMs = 60)
        val end = stray.copy(timeMs = 61)
        editAndSave(reopened) {
            contact(MotionEvent.TOOL_TYPE_STYLUS, at(4,3), at(4,6)) { main {
                fresh.events.begin(false, start); fresh.events.end(false, end)
            } }
        }
        val saved = stored()
        check(saved.revision == priorRevision + 1 && saved.strokeCount == 2 &&
            saved[0].samples == expected && saved[1].samples == listOf(sample(start), sample(end)))
        expect("one fresh SDK stroke after outside tap, saved r${saved.revision}", listOf(at(4,6)), emptyList())

        // A framework-only flipped tip may race the SDK. Drop this whole gesture and retire its
        // receiver. A second CLEAN eraser contact on the original vector is portable and editable.
        val rev = saved.revision
        val connection = pen
        contact(MotionEvent.TOOL_TYPE_ERASER, at(4,3))
        check(field("fallback") == "framework-eraser" && connection.closed)
        main { connection.events.begin(true, b); connection.events.end(true, b) }
        check(main { sheet.page.document!!.revision == rev })
        editAndSave(reopened) { contact(MotionEvent.TOOL_TYPE_ERASER, at(4,3)) }
        check(stored().let { it.revision == rev + 1 && it.strokeCount == 0 })
    }
}
