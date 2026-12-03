package org.sketchfield.prototype.editor

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import java.util.concurrent.FutureTask

/** One disposable API 31 AVD; real launcher, View, frame callback, SQLite and editing. No native reader. */
class FastInkCheck : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }

    override fun onStart() {
        try {
            checkFlow()
            finish(Activity.RESULT_OK, Bundle().apply {
                putString("stream", "PASS: canceled frame, committed open once, protected lift, scroll/return, Undo, stale callbacks, fallback and SQLite reopen\n")
            })
        } catch (e: Throwable) {
            finish(Activity.RESULT_CANCELED, Bundle().apply { putString("stream", "FAIL: ${e.stackTraceToString()}\n") })
        }
    }

    private class Edge(private val throwOnOpen: Boolean = false) : FastInkEdge {
        lateinit var signal: (FastInkSignal) -> Unit
        var closed = false
        var feeds = 0
        var repaints = 0
        override fun open(host: View, limit: Rect, width: Float, signal: (FastInkSignal) -> Unit) {
            check(host is EditorSheet && host.isHardwareAccelerated && host.hasWindowFocus())
            check(limit == Rect(0, 0, host.width, host.height) && width == 4f)
            this.signal = signal
            if (throwOnOpen) error("Simulated partial arm")
        }
        override fun feed(event: MotionEvent): Boolean { check(!closed); feeds++; return true }
        override fun repaint(host: View) { check(!closed); repaints++ }
        override fun close() { check(!closed); closed = true }
    }

    private fun checkFlow() {
        val edges = mutableListOf<Edge>()
        val real = fastInkEdge
        main { fastInkEdge = { Edge().also(edges::add) } }
        try {
            val launcher = checkNotNull(targetContext.packageManager.getLaunchIntentForPackage(targetContext.packageName))
            check(launcher.component?.className == SketchbookActivity::class.java.name)
            startActivitySync(launcher.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val named = addMonitor(NamedEditorActivity::class.java.name, null, false)
            click(R.string.sketchbook_new)
            val title = "Frame trial check"
            val field = awaitNode { it.className == "android.widget.EditText" }
            check(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, title)
            }))
            click(R.string.sketchbook_create)
            val editor = checkNotNull(waitForMonitorWithTimeout(named, 8_000)) as NamedEditorActivity
            val sheet = editor.findViewById<EditorSheet>(R.id.sheet)
            waitFor { main { sheet.page.document != null && sheet.hasWindowFocus() } }
            check(main { editor.namedSketch?.storage == Sketchbook.Storage.SQLITE })
            check(main { edges.isEmpty() })

            // Cancel from pre-draw after the real trial registered against this exact traversal.
            var canceled = false
            main {
                sheet.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        if (sheet.penDiagnostics()?.contains("pendingFrame=true") == true) {
                            sheet.viewTreeObserver.removeOnPreDrawListener(this)
                            sheet.menuVisible(true)
                            canceled = true
                        }
                        return true
                    }
                })
            }
            main { editor.findViewById<View>(R.id.more).performClick() }
            click(R.string.fast_ink_trial)
            waitFor { main { canceled } }
            waitForIdleSync()
            check(main { edges.isEmpty() && sheet.penDiagnostics()?.contains("canceledFrames=1") == true })
            main { sheet.menuVisible(false) }
            waitFor { main { edges.size == 1 } }
            waitForIdleSync()
            val first = main { edges.single() }

            val down = SystemClock.uptimeMillis()
            main {
                tip(sheet, down, MotionEvent.ACTION_DOWN, 90f, 110f)
                first.signal(FastInkSignal.BEGIN)
                tip(sheet, down, MotionEvent.ACTION_MOVE, 140f, 110f)
                check(sheet.page.document?.strokeCount == 0 && pixel(sheet, 120, 110) == Color.WHITE)
                tip(sheet, down, MotionEvent.ACTION_UP, 190f, 110f)
                check(sheet.page.document?.strokeCount == 1 && pixel(sheet, 120, 110) == Color.WHITE)
                first.signal(FastInkSignal.LIST)
                first.signal(FastInkSignal.END)
                first.signal(FastInkSignal.REFRESH)
                check(first.feeds == 3 && first.repaints == 1)
                check(sheet.page.document!![0].samples.map { it.x } == listOf(90.0, 140.0, 190.0))
                check(pixel(sheet, 120, 110) != Color.WHITE)
            }
            waitSaved(editor)
            main {
                pan(sheet, 295f, 125f)
                check(pixel(sheet, 120, 110) == Color.WHITE)
                pan(sheet, 125f, 295f)
                check(pixel(sheet, 120, 110) != Color.WHITE)
                editor.findViewById<View>(R.id.undo).performClick()
                check(sheet.page.document?.strokeCount == 0 && pixel(sheet, 120, 110) == Color.WHITE)
            }
            waitSaved(editor)
            waitFor { main { edges.lastOrNull()?.closed == false } }

            // Recontact before a late END must be ordinary ink; neither late signal can edit.
            main {
                val old = edges.last()
                val at = SystemClock.uptimeMillis()
                tip(sheet, at, MotionEvent.ACTION_DOWN, 100f, 160f)
                old.signal(FastInkSignal.BEGIN)
                tip(sheet, at, MotionEvent.ACTION_UP, 185f, 160f)
                val next = SystemClock.uptimeMillis()
                tip(sheet, next, MotionEvent.ACTION_DOWN, 100f, 210f)
                check(old.closed)
                old.signal(FastInkSignal.END)
                old.signal(FastInkSignal.REFRESH)
                tip(sheet, next, MotionEvent.ACTION_UP, 185f, 210f)
                check(sheet.page.document?.strokeCount == 2)
            }
            waitSaved(editor)
            waitFor { main { edges.lastOrNull()?.closed == false } }

            main {
                val at = SystemClock.uptimeMillis()
                tip(sheet, at, MotionEvent.ACTION_DOWN, 100f, 260f)
                tip(sheet, at, MotionEvent.ACTION_UP, 185f, 260f)
                check(sheet.page.document?.strokeCount == 3 && pixel(sheet, 125, 260) == Color.WHITE)
            }
            waitFor { main { sheet.penDiagnostics()?.contains("failure=no-sdk-drawing-at-lift") == true } }
            main {
                check(edges.last().closed && pixel(sheet, 125, 260) != Color.WHITE)
                val at = SystemClock.uptimeMillis()
                tip(sheet, at, MotionEvent.ACTION_DOWN, 100f, 310f)
                tip(sheet, at, MotionEvent.ACTION_MOVE, 150f, 310f)
                check(pixel(sheet, 125, 310) != Color.WHITE)
                tip(sheet, at, MotionEvent.ACTION_UP, 185f, 310f)
                check(sheet.page.document?.strokeCount == 4)
            }
            waitSaved(editor)
            sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            val reopened = addMonitor(NamedEditorActivity::class.java.name, null, false)
            click(title)
            val recovered = checkNotNull(waitForMonitorWithTimeout(reopened, 8_000)) as NamedEditorActivity
            val reopenedSheet = recovered.findViewById<EditorSheet>(R.id.sheet)
            waitSaved(recovered)
            main {
                check(reopenedSheet.penDiagnostics()?.contains("optedIn=false") == true)
                check(reopenedSheet.page.document?.strokeCount == 4)
                for (y in listOf(160, 210, 260, 310)) check(pixel(reopenedSheet, 125, y) != Color.WHITE)
                fastInkEdge = { Edge(throwOnOpen = true).also(edges::add) }
                recovered.findViewById<View>(R.id.more).performClick()
            }
            click(R.string.fast_ink_trial)
            waitFor { main { reopenedSheet.penDiagnostics()?.contains("failure=arm-IllegalStateException") == true } }
            main {
                check(edges.last().closed)
                edges.last().signal(FastInkSignal.END)
                val at = SystemClock.uptimeMillis()
                tip(reopenedSheet, at, MotionEvent.ACTION_DOWN, 100f, 355f)
                tip(reopenedSheet, at, MotionEvent.ACTION_UP, 185f, 355f)
                check(reopenedSheet.page.document?.strokeCount == 5)
            }
            waitSaved(recovered)
        } finally { main { fastInkEdge = real } }
    }

    private fun pan(sheet: EditorSheet, from: Float, to: Float) {
        val at = SystemClock.uptimeMillis()
        fun event(action: Int, x: Float, count: Int = 2) = dispatch(sheet, at, action, MotionEvent.TOOL_TYPE_FINGER,
            (0 until count).map { (x + 95f * it) to 450f })
        event(MotionEvent.ACTION_DOWN, from, 1)
        event(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), from)
        event(MotionEvent.ACTION_MOVE, to)
        event(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), to)
        event(MotionEvent.ACTION_UP, to, 1)
    }

    private fun tip(sheet: EditorSheet, at: Long, action: Int, x: Float, y: Float) =
        dispatch(sheet, at, action, MotionEvent.TOOL_TYPE_STYLUS, listOf(x to y))

    private fun dispatch(sheet: EditorSheet, at: Long, action: Int, tool: Int, points: List<Pair<Float, Float>>) {
        val props = Array(points.size) { i -> MotionEvent.PointerProperties().apply { id = i; toolType = tool } }
        val coords = Array(points.size) { i -> MotionEvent.PointerCoords().apply {
            x = points[i].first; y = points[i].second; pressure = 0.5f; size = 1f
        } }
        val event = MotionEvent.obtain(at, SystemClock.uptimeMillis(), action, points.size, props, coords, 0, 0,
            1f, 1f, 0, 0, if (tool == MotionEvent.TOOL_TYPE_STYLUS) InputDevice.SOURCE_STYLUS else InputDevice.SOURCE_TOUCHSCREEN, 0)
        try { check(sheet.dispatchTouchEvent(event)) } finally { event.recycle() }
    }

    private fun pixel(sheet: EditorSheet, x: Int, y: Int): Int {
        val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        try {
            sheet.draw(Canvas(bitmap).apply { translate(-x.toFloat(), -y.toFloat()) })
            return bitmap.getPixel(0, 0)
        } finally { bitmap.recycle() }
    }

    private fun waitSaved(editor: EditorActivity) = waitFor { main {
        editor.findViewById<TextView>(R.id.status).text == editor.getText(R.string.saved)
    } }
    private fun click(label: Int) = click(targetContext.getString(label))
    private fun click(label: String) {
        var target: AccessibilityNodeInfo? = null
        awaitNode {
            if (!it.text?.toString().equals(label, ignoreCase = true) || !it.isVisibleToUser) return@awaitNode false
            var node: AccessibilityNodeInfo? = it
            while (node != null && !node.isClickable) node = node.parent
            target = node?.takeIf { button -> button.isEnabled && button.isVisibleToUser }
            target != null
        }
        check(checkNotNull(target).performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "Could not click $label" }
    }
    private fun awaitNode(match: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
        var found: AccessibilityNodeInfo? = null
        fun find(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (match(node)) return node
            for (i in 0 until node.childCount) node.getChild(i)?.let { find(it)?.let { found -> return found } }
            return null
        }
        waitFor { found = uiAutomation.rootInActiveWindow?.let(::find); found != null }
        return checkNotNull(found)
    }
    private fun waitFor(predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 8_000
        while (!predicate()) {
            check(SystemClock.uptimeMillis() < deadline) { "Timed out waiting for Sketchbook state" }
            SystemClock.sleep(25)
        }
    }
    private fun <T> main(action: () -> T): T = FutureTask(action).also { runOnMainSync(it) }.get()
}
