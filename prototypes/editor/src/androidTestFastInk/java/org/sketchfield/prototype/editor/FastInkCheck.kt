package org.sketchfield.prototype.editor

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import java.util.concurrent.FutureTask

/** Real named editor and storage; a synchronous recording edge, not a simulated panel. */
class FastInkCheck : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }

    override fun onStart() {
        try {
            checkFlow()
            finish(Activity.RESULT_OK, Bundle().apply {
                putString("stream", "PASS: packaged SDK stub linkage; direct contact/history/lift; opaque draw blocked; pan/Undo; bounds, cancel/recontact, menu, error cleanup; Saved and SQLite reopen (no panel)\n")
            })
        } catch (e: Throwable) {
            finish(Activity.RESULT_CANCELED, Bundle().apply { putString("stream", "FAIL: ${e.stackTraceToString()}\n") })
        }
    }

    private class Edge : DirectEdge {
        val calls = mutableListOf<String>()
        var failPoint = false
        var started = false
        override fun state() = if (started) 2 else 0
        override fun start(host: View, width: Float) {
            check(!started && host is EditorSheet && host.hasWindowFocus() && width == 4f)
            started = true
            calls.add("start")
        }
        override fun first(x: Float, y: Float, width: Float) { check(started); calls.add("first:$x") }
        override fun point(x: Float, y: Float) { check(started); calls.add("point:$x"); check(!failPoint) }
        override fun up() { check(started); calls.add("up"); check(!failPoint) }
        override fun pause() { check(started); calls.add("pause") }
        override fun stop() { check(started); started = false; calls.add("stop") }
        override fun repaint(host: View) { check(!started && calls.last() == "stop"); repaints++ }
        var repaints = 0
    }

    private fun ready(sheet: EditorSheet) = waitFor { main {
        sheet.hasWindowFocus() && sheet.penDiagnostics()?.contains("frameReady=true") == true
    } }

    private fun checkFlow() {
        val edge = Edge()
        val factory = selectDirectPen
        main { selectDirectPen = { DirectSelection("injected", edge) } }
        try {
            val launcher = checkNotNull(targetContext.packageManager.getLaunchIntentForPackage(targetContext.packageName))
            check(launcher.component?.className == SketchbookActivity::class.java.name)
            startActivitySync(launcher.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val named = addMonitor(NamedEditorActivity::class.java.name, null, false)
            click(R.string.sketchbook_new)
            val title = "Direct pen check"
            val field = awaitNode { it.className == "android.widget.EditText" }
            check(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, title)
            }))
            click(R.string.sketchbook_create)
            val editor = checkNotNull(waitForMonitorWithTimeout(named, 8_000)) as NamedEditorActivity
            val sheet = editor.findViewById<EditorSheet>(R.id.sheet)
            waitFor { main { sheet.page.document != null } } // A fresh sketch is New, not Saved.
            ready(sheet)
            main {
                check(editor.namedSketch?.storage == Sketchbook.Storage.SQLITE && sheet.page.front == null)
                // Resolve and execute the actual packaged family on the emulator's known no-op
                // BaseDevice. This can detect a missing runtime dependency, not a working panel.
                check(sdkDirectSelection().capability == "unsupported-BaseDevice")
                BooxDirectEdge().apply {
                    state(); start(sheet, 4f); first(90f, 110f, 4f); point(100f, 110f); up(); pause(); stop(); state()
                }
            }
            val down = SystemClock.uptimeMillis()
            val traversal = CountDownLatch(1)
            val priorDraws = main {
                tip(sheet, down, MotionEvent.ACTION_DOWN, 90f, 110f)
                dispatch(sheet, down, MotionEvent.ACTION_MOVE, MotionEvent.TOOL_TYPE_STYLUS,
                    listOf(110f to 110f), batchX = 140f)
                check(edge.calls == listOf("start", "first:90.0", "point:110.0", "point:140.0"))
                check(sheet.page.document?.strokeCount == 0 && pixel(sheet, 120, 110) == Color.TRANSPARENT)
                sheet.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        sheet.viewTreeObserver.removeOnPreDrawListener(this)
                        traversal.countDown()
                        return true
                    }
                })
                sheet.invalidate()
                sheet.sceneDraws
            }
            check(traversal.await(3, TimeUnit.SECONDS))
            main {
                check(sheet.sceneDraws == priorDraws && edge.started)
                tip(sheet, down, MotionEvent.ACTION_UP, 190f, 110f)
                check(edge.calls == listOf("start", "first:90.0", "point:110.0", "point:140.0",
                    "point:190.0", "up", "pause", "stop"))
                check(edge.repaints == 1 && sheet.page.document!!.singleStrokeXs() == listOf(90.0, 110.0, 140.0, 190.0))
                check(pixel(sheet, 120, 110) != Color.WHITE)
            }
            waitSaved(editor)
            main {
                pan(sheet, 295f, 125f); check(pixel(sheet, 120, 110) == Color.WHITE)
                pan(sheet, 125f, 295f); check(pixel(sheet, 120, 110) != Color.WHITE)
                editor.findViewById<View>(R.id.undo).performClick()
                check(sheet.page.document?.strokeCount == 0 && pixel(sheet, 120, 110) == Color.WHITE)
            }
            waitSaved(editor)
            ready(sheet)
            main {
                edge.calls.clear()
                val at = SystemClock.uptimeMillis()
                tip(sheet, at, MotionEvent.ACTION_DOWN, 90f, 140f)
                val right = sheet.right
                sheet.layout(sheet.left, sheet.top, right - 1, sheet.bottom)
                sheet.layout(sheet.left, sheet.top, right, sheet.bottom)
                check(!edge.started && sheet.page.hasPenContact)
                tip(sheet, at, MotionEvent.ACTION_UP, 140f, 140f)
                check(sheet.page.document!!.singleStrokeXs() == listOf(90.0, 140.0))
                editor.findViewById<View>(R.id.undo).performClick()
            }
            waitSaved(editor)
            ready(sheet)
            main {
                edge.calls.clear()
                val at = SystemClock.uptimeMillis()
                // A palm arrives at index zero. The stylus has moved to index one.
                tip(sheet, at, MotionEvent.ACTION_DOWN, 90f, 140f)
                dispatch(sheet, at, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.TOOL_TYPE_FINGER,
                    listOf(410f to 250f, 90f to 140f), palmFirst = true)
                dispatch(sheet, at, MotionEvent.ACTION_MOVE, MotionEvent.TOOL_TYPE_FINGER,
                    listOf(420f to 250f, 110f to 140f), palmFirst = true)
                dispatch(sheet, at, MotionEvent.ACTION_POINTER_UP, MotionEvent.TOOL_TYPE_FINGER,
                    listOf(425f to 250f, 120f to 140f), palmFirst = true)
                tip(sheet, at, MotionEvent.ACTION_UP, 140f, 140f)
                check(sheet.page.document!!.singleStrokeXs() == listOf(90.0, 90.0, 110.0, 120.0, 140.0))
                check(edge.calls == listOf("start", "first:90.0", "up", "pause", "stop"))
                editor.findViewById<View>(R.id.undo).performClick()
            }
            waitSaved(editor)
            ready(sheet)
            main {
                edge.calls.clear()
                val at = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    dispatch(sheet, at, action, MotionEvent.TOOL_TYPE_ERASER, listOf(95f to 140f))
                }
                check(edge.calls.isEmpty())
                tip(sheet, at + 1, MotionEvent.ACTION_DOWN, 90f, 150f)
                // The historical point alone crosses the sheet boundary; send neither point.
                dispatch(sheet, at + 1, MotionEvent.ACTION_MOVE, MotionEvent.TOOL_TYPE_STYLUS,
                    listOf(-5f to 150f), batchX = 130f)
                tip(sheet, at + 1, MotionEvent.ACTION_CANCEL, 130f, 150f)
                check(edge.calls == listOf("start", "first:90.0", "up", "pause", "stop"))
                check(sheet.page.document?.strokeCount == 0)
            }
            ready(sheet)
            main {
                edge.calls.clear()
                val at = SystemClock.uptimeMillis()
                tip(sheet, at, MotionEvent.ACTION_DOWN, 100f, 160f)
                tip(sheet, at, MotionEvent.ACTION_CANCEL, 105f, 160f)
                tip(sheet, at + 1, MotionEvent.ACTION_DOWN, 100f, 210f) // Before any committed replay.
                tip(sheet, at, MotionEvent.ACTION_MOVE, 333f, 160f)
                tip(sheet, at, MotionEvent.ACTION_UP, 333f, 160f)
                tip(sheet, at + 1, MotionEvent.ACTION_UP, 185f, 210f)
                check(sheet.page.document!!.singleStrokeXs() == listOf(100.0, 185.0))
                check(edge.calls == listOf("start", "first:100.0", "up", "pause", "stop"))
            }
            waitSaved(editor)
            ready(sheet)
            main {
                edge.calls.clear()
                val at = SystemClock.uptimeMillis()
                tip(sheet, at, MotionEvent.ACTION_DOWN, 100f, 250f)
                sheet.menuVisible(true)
                tip(sheet, at, MotionEvent.ACTION_UP, 180f, 250f)
                tip(sheet, at + 1, MotionEvent.ACTION_DOWN, 100f, 260f)
                tip(sheet, at + 1, MotionEvent.ACTION_UP, 180f, 260f)
                sheet.menuVisible(false)
                check(sheet.page.document?.strokeCount == 1)
                check(edge.calls == listOf("start", "first:100.0", "up", "pause", "stop"))
            }
            ready(sheet)
            main {
                val at = SystemClock.uptimeMillis()
                edge.calls.clear()
                edge.failPoint = true
                tip(sheet, at, MotionEvent.ACTION_DOWN, 105f, 310f)
                tip(sheet, at, MotionEvent.ACTION_MOVE, 140f, 310f)
                tip(sheet, at, MotionEvent.ACTION_UP, 185f, 310f)
                check(edge.calls == listOf("start", "first:105.0", "point:140.0", "up", "pause", "stop"))
                check(sheet.penDiagnostics()!!.contains("failure=quadTo-IllegalStateException,up-IllegalStateException"))
                check(sheet.page.front != null && sheet.page.document?.strokeCount == 2)
            }
            waitSaved(editor)
            sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            val reopened = addMonitor(NamedEditorActivity::class.java.name, null, false)
            click(title)
            val recovered = checkNotNull(waitForMonitorWithTimeout(reopened, 8_000)) as NamedEditorActivity
            waitSaved(recovered)
            main {
                val reopenedSheet = recovered.findViewById<EditorSheet>(R.id.sheet)
                check(reopenedSheet.page.document?.strokeCount == 2)
                for (y in listOf(210, 310)) check(pixel(reopenedSheet, 125, y) != Color.WHITE)
                check(pixel(reopenedSheet, 125, 110) == Color.WHITE)
            }
        } finally { main { selectDirectPen = factory } }
    }

    private fun org.sketchfield.core.document.StrokeDocument.singleStrokeXs(): List<Double> {
        check(strokeCount == 1)
        return this[0].samples.map { it.x }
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

    private fun dispatch(sheet: EditorSheet, at: Long, action: Int, tool: Int, points: List<Pair<Float, Float>>,
            batchX: Float? = null, palmFirst: Boolean = false) {
        val props = Array(points.size) { i -> MotionEvent.PointerProperties().apply {
            id = if (palmFirst) 1 - i else i
            toolType = if (palmFirst && i == 1) MotionEvent.TOOL_TYPE_STYLUS else tool
        } }
        val coords = Array(points.size) { i -> MotionEvent.PointerCoords().apply {
            x = points[i].first; y = points[i].second; pressure = 0.5f; size = 1f
        } }
        val event = MotionEvent.obtain(at, SystemClock.uptimeMillis(), action, points.size, props, coords, 0, 0,
            1f, 1f, 0, 0, if (tool == MotionEvent.TOOL_TYPE_STYLUS) InputDevice.SOURCE_STYLUS else InputDevice.SOURCE_TOUCHSCREEN, 0)
        if (batchX != null) {
            coords.single().x = batchX
            event.addBatch(event.eventTime + 1, coords, 0)
        }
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
