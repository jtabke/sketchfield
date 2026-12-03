package org.sketchfield.prototype.editor

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PixelCopy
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
            checkBatchCapture()
            checkFlow()
            finish(Activity.RESULT_OK, Bundle().apply {
                putString("stream", "PASS: SDK linkage; pressure history; recontact on isolated ink surface; colored native requests; incremental translucent preview; Saved during ownership; partial replay; lifecycle/error cleanup; SQLite reopen (no panel)\n")
            })
        } catch (e: Throwable) {
            finish(Activity.RESULT_CANCELED, Bundle().apply { putString("stream", "FAIL: ${e.stackTraceToString()}\n") })
        }
    }

    private fun checkBatchCapture() {
        val captured = StylusSampleBatch()
        val at = SystemClock.uptimeMillis()
        val prop = MotionEvent.PointerProperties().apply { id = 3; toolType = MotionEvent.TOOL_TYPE_STYLUS }
        val p = MotionEvent.PointerCoords().apply { x = 10f; y = 20f; pressure = .25f }
        val point = arrayOf(p)
        val event = MotionEvent.obtain(at, at, MotionEvent.ACTION_MOVE, 1, arrayOf(prop), point, 0, 0,
            1f, 1f, 0, 0, InputDevice.SOURCE_STYLUS, 0)
        try {
            for (i in 1..16) {
                p.x = 10f + i
                p.y = 20f + i
                p.pressure = i / 8f // Above 1 must survive capture for the document.
                event.addBatch(at + i, point, 0)
            }
            check(captured.capture(event, 1f, 80, 80) && captured.size == 17)
            for (i in 0..16) {
                check(captured.x(i) == 10f + i && captured.y(i) == 20f + i)
                check(captured.time(i) == at + i && captured.pressure(i) == if (i == 0) .25f else i / 8f)
            }
            check(!captured.capture(event, 12f, 80, 80)) // Invalid first history, valid current sample.
            check(captured.size == 17 && captured.x(0) == 10f && captured.pressure(16) == 2f)
            captured.clear()
            check(captured.size == 0)
        } finally { event.recycle() }
    }

    private class Edge : DirectEdge {
        val calls = mutableListOf<String>()
        var failPoint = false
        var started = false
        val colors = mutableListOf<Int>()
        var width = 0f
        override fun start(host: View, width: Float, argb: Int) {
            check(!started && host is BooxSceneSurface && host.hasWindowFocus() && width > 0f)
            this.width = width
            colors.add(argb)
            started = true
            calls.add("start")
        }
        val pressures = mutableListOf<Float>()
        override fun first(host: View, x: Float, y: Float, width: Float, pressure: Float) {
            check(started && host is BooxSceneSurface && width == this.width)
            calls.add("first:$x")
            pressures.add(pressure)
        }
        override fun point(host: View, x: Float, y: Float, pressure: Float) {
            check(started && host is BooxSceneSurface)
            calls.add("point:$x")
            pressures.add(pressure)
            check(!failPoint)
        }
        override fun up() { check(started); calls.add("up"); check(!failPoint) }
        override fun pause() { check(started); calls.add("pause") }
        override fun stop() { check(started); started = false; calls.add("stop") }
        override fun repaint(host: View) { check(!started && calls.last() == "stop"); repaints++ }
        var repaints = 0
    }

    private fun ready(sheet: EditorSheet) = waitFor { main {
        sheet.hasWindowFocus() && sheet.penDiagnostics()?.contains("active=false contact=false frameReady=true") == true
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
                // A stock Android image must not try to install any exemptions.
                check(factory().capability == "not-boox")
                check(BooxHandwritingAccess.unavailable == "no-boox-view-update-helper")
                // Resolve and execute the actual packaged family on the emulator's known no-op
                // BaseDevice. This can detect a missing runtime dependency, not a working panel.
                check(sdkDirectSelection().capability == "unsupported-BaseDevice")
                BooxDirectEdge().apply {
                    start(sheet, 4f, Color.BLACK); first(sheet, 90f, 110f, 4f, 0.25f)
                    point(sheet, 100f, 110f, 0.75f); up(); pause(); stop()
                }
            }
            val down = SystemClock.uptimeMillis()
            val traversal = CountDownLatch(1)
            val priorDraws = main {
                tip(sheet, down, MotionEvent.ACTION_DOWN, 90f, 110f, pressure = 0.25f)
                dispatch(sheet, down, MotionEvent.ACTION_MOVE, MotionEvent.TOOL_TYPE_STYLUS,
                    listOf(110f to 110f), batchX = 140f, pressure = 0.5f, batchPressure = 1.25f)
                check(edge.colors.single() == Color.BLACK && edge.width == 4f)
                check(edge.calls == listOf("start", "first:90.0", "point:110.0", "point:140.0"))
                check(sheet.page.document?.strokeCount == 0)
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
            val recontact = main {
                check(sheet.sceneDraws == priorDraws && edge.started)
                tip(sheet, down, MotionEvent.ACTION_UP, 190f, 110f, pressure = 0f)
                val a = listOf("start", "first:90.0", "point:110.0", "point:140.0", "point:190.0", "up")
                check(edge.calls == a && edge.started)
                check(edge.pressures == listOf(0.25f, 0.5f, 1f, 0f))
                val doc = checkNotNull(sheet.page.document)
                check(doc.singleStrokeXs() == listOf(90.0, 110.0, 140.0, 190.0))
                check(doc[0].samples.map { it.pressure } == listOf(0.25f, 0.5f, 1.25f, 0f))
                // A 250 ms pause crossed the old handoff window. B must still use firmware.
                val next = FutureTask {
                    val b = SystemClock.uptimeMillis()
                    tip(sheet, b, MotionEvent.ACTION_DOWN, 100f, 180f)
                    check(edge.calls == a + listOf("first:100.0"))
                    check(doc.strokeCount == 1 && edge.repaints == 0 && sheet.sceneDraws == priorDraws)
                    b
                }
                check(sheet.postDelayed(next, 250L))
                next
            }
            val b = recontact.get(3, TimeUnit.SECONDS)
            waitSaved(editor) // A's durable receipt does not need B's lift or a sheet repaint.
            check(surfacePixel(sheet, 120, 110) == Color.WHITE) // The fake firmware never paints.
            main {
                check(edge.started && sheet.sceneDraws == priorDraws)
                tip(sheet, b, MotionEvent.ACTION_MOVE, 160f, 180f, pressure = .8f)
                val pointsBeforeLift = edge.pressures.size
                tip(sheet, b, MotionEvent.ACTION_UP, 160f, 180f, pressure = 0f)
                val doc = checkNotNull(sheet.page.document)
                check(edge.calls.takeLast(2) == listOf("point:160.0", "up"))
                check(edge.pressures.size == pointsBeforeLift && edge.pressures.last() == .8f)
                check(doc.strokeCount == 2 && doc[1].samples.map { it.x } == listOf(100.0, 160.0, 160.0))
                check(doc[1].samples.last().pressure == 0f)
            }
            ready(sheet)
            waitSaved(editor)
            check(surfacePixel(sheet, 120, 110) != Color.WHITE)
            check(surfacePixel(sheet, 120, 180) != Color.WHITE)
            main {
                check(scene(sheet).partialRequests == 1L && sheet.sceneDraws == priorDraws + 1)
                check(!edge.started && edge.repaints == 1 && edge.calls.takeLast(2) == listOf("pause", "stop"))
                check(pixel(sheet, 120, 110) != Color.WHITE && pixel(sheet, 120, 180) != Color.WHITE)
                editor.findViewById<View>(R.id.undo).performClick()
                check(sheet.page.document?.strokeCount == 1 && pixel(sheet, 120, 180) == Color.WHITE)
                pan(sheet, 295f, 125f); check(pixel(sheet, 120, 110) == Color.WHITE)
                pan(sheet, 125f, 295f); check(pixel(sheet, 120, 110) != Color.WHITE)
                editor.findViewById<View>(R.id.undo).performClick()
                check(sheet.page.document?.strokeCount == 0 && pixel(sheet, 120, 110) == Color.WHITE)
            }
            waitSaved(editor)
            ready(sheet)
            main {
                edge.calls.clear()
                sheet.page.inkColor = org.sketchfield.core.ink.InkColor.RED
                sheet.page.penStyle = org.sketchfield.core.ink.InkStyle.FINELINER
                val at = SystemClock.uptimeMillis()
                tip(sheet, at, MotionEvent.ACTION_DOWN, 90f, 140f, pressure = .1f)
                tip(sheet, at, MotionEvent.ACTION_UP, 140f, 140f, pressure = .9f)
                check(edge.calls == listOf("start", "first:90.0", "point:140.0", "up"))
                check(edge.colors.last() == (0xff000000.toInt() or org.sketchfield.core.ink.InkColor.RED.rgb))
                check(edge.width == 2.6f && edge.pressures.takeLast(2) == listOf(.5f, .5f))
                check(sheet.page.document!![0].samples.map { it.pressure } == listOf(.1f, .9f))
            }
            waitSaved(editor)
            ready(sheet)
            val red = surfacePixel(sheet, 115, 140)
            check(Color.red(red) > Color.blue(red) + 90)
            main { editor.findViewById<View>(R.id.undo).performClick() }
            waitSaved(editor)
            ready(sheet)
            val draft = main {
                edge.calls.clear()
                sheet.page.penStyle = org.sketchfield.core.ink.InkStyle.HIGHLIGHTER
                val repairs = scene(sheet).partialRequests
                val at = SystemClock.uptimeMillis()
                tip(sheet, at, MotionEvent.ACTION_DOWN, 90f, 140f)
                tip(sheet, at, MotionEvent.ACTION_MOVE, 140f, 140f)
                at to repairs
            }
            waitFor { main { scene(sheet).partialRequests > draft.second } }
            check(main { sheet.page.document?.strokeCount == 0 })
            val liveRed = surfacePixel(sheet, 115, 140)
            check(Color.red(liveRed) > Color.blue(liveRed) + 40)
            val repairs = main {
                check(sheet.page.translucentPreviewSamples == 2L)
                tip(sheet, draft.first, MotionEvent.ACTION_MOVE, 165f, 140f)
                scene(sheet).partialRequests
            }
            waitFor { main { scene(sheet).partialRequests > repairs } }
            check(main { sheet.page.translucentPreviewSamples == 3L }) // Only the new sample was rasterized.
            main {
                tip(sheet, draft.first, MotionEvent.ACTION_UP, 165f, 140f)
                check(edge.calls.isEmpty()) { "Native brush must not approximate translucent ink" }
            }
            waitSaved(editor)
            ready(sheet)
            check(surfacePixel(sheet, 115, 140) == liveRed)
            main {
                editor.findViewById<View>(R.id.undo).performClick()
                sheet.page.penStyle = org.sketchfield.core.ink.InkStyle.PEN
                sheet.page.inkColor = org.sketchfield.core.ink.InkColor.BLACK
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
                // Only the historical point's cap crosses the sheet boundary; send neither point.
                dispatch(sheet, at + 1, MotionEvent.ACTION_MOVE, MotionEvent.TOOL_TYPE_STYLUS,
                    listOf(2.5f to 150f), batchX = 130f, pressure = 1f)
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
                check(editor.findViewById<View>(R.id.drawing_tool).performClick())
                tip(sheet, at, MotionEvent.ACTION_UP, 180f, 250f)
                tip(sheet, at + 1, MotionEvent.ACTION_DOWN, 100f, 260f)
                tip(sheet, at + 1, MotionEvent.ACTION_UP, 180f, 260f)
                check(sheet.page.document?.strokeCount == 1)
                check(edge.calls == listOf("start", "first:100.0", "up", "pause", "stop"))
            }
            awaitNode { it.text == targetContext.getText(R.string.sketchbook_eraser) }
            sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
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

    private fun tip(sheet: EditorSheet, at: Long, action: Int, x: Float, y: Float, pressure: Float = 0.5f) =
        dispatch(sheet, at, action, MotionEvent.TOOL_TYPE_STYLUS, listOf(x to y), pressure = pressure)

    private fun dispatch(sheet: EditorSheet, at: Long, action: Int, tool: Int, points: List<Pair<Float, Float>>,
            batchX: Float? = null, palmFirst: Boolean = false, pressure: Float = 0.5f, batchPressure: Float = pressure) {
        val props = Array(points.size) { i -> MotionEvent.PointerProperties().apply {
            id = if (palmFirst) 1 - i else i
            toolType = if (palmFirst && i == 1) MotionEvent.TOOL_TYPE_STYLUS else tool
        } }
        val coords = Array(points.size) { i -> MotionEvent.PointerCoords().apply {
            x = points[i].first; y = points[i].second; this.pressure = pressure; size = 1f
        } }
        val event = MotionEvent.obtain(at, SystemClock.uptimeMillis(), action, points.size, props, coords, 0, 0,
            1f, 1f, 0, 0, if (tool == MotionEvent.TOOL_TYPE_STYLUS) InputDevice.SOURCE_STYLUS else InputDevice.SOURCE_TOUCHSCREEN, 0)
        if (batchX != null) {
            coords.single().apply { x = batchX; this.pressure = batchPressure }
            event.addBatch(event.eventTime + 1, coords, 0)
        }
        try { check(sheet.dispatchTouchEvent(event)) } finally { event.recycle() }
    }

    private fun scene(sheet: EditorSheet) = sheet.getChildAt(0) as BooxSceneSurface

    private fun surfacePixel(sheet: EditorSheet, x: Int, y: Int): Int {
        val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        val thread = HandlerThread("surface-copy").apply { start() }
        val done = CountDownLatch(1)
        var result = -1
        try {
            val source = main { scene(sheet) }
            PixelCopy.request(source, android.graphics.Rect(x, y, x + 1, y + 1), bitmap,
                { result = it; done.countDown() }, Handler(thread.looper))
            check(done.await(3, TimeUnit.SECONDS) && result == PixelCopy.SUCCESS)
            return bitmap.getPixel(0, 0)
        } finally { thread.quitSafely(); bitmap.recycle() }
    }

    private fun pixel(sheet: EditorSheet, x: Int, y: Int): Int {
        val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        try {
            sheet.page.draw(Canvas(bitmap).apply { drawColor(Color.WHITE); translate(-x.toFloat(), -y.toFloat()) })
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
