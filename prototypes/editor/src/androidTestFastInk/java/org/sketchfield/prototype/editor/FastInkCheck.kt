package org.sketchfield.prototype.editor

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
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
import org.sketchfield.core.document.Stroke
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.ink.InkColor
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.StrokeSample
import org.sketchfield.prototype.editor.InkStageTimings.Stage

/** Real named editor and storage; a synchronous recording edge, not a simulated panel. */
class FastInkCheck : Instrumentation() {
    private var panel: String? = null
    private var timing: String? = null

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        panel = arguments?.getString("panel")
        timing = arguments?.getString("timing")
        start()
    }

    override fun onStart() {
        try {
            val benchmark = timing
            check(panel == null || benchmark == null) { "Select only one experiment" }
            val result = if (benchmark != null) checkDenseTimings(benchmark) else when (panel) {
                null -> {
                    checkBatchCapture()
                    checkFlow()
                    if (BuildConfig.BOOX_RETAINED_INK) checkRetainedInk()
                    "PASS: SDK linkage; pressure history; color patch buffers; recontact on isolated ink surface; all native brush requests; incremental fallback preview; Saved during ownership; partial replay; lifecycle/error cleanup; SQLite reopen; retained=${BuildConfig.BOOX_RETAINED_INK} (no panel)"
                }
                "sheet", "overlay" -> {
                    checkPanelPatch(separate = panel == "overlay")
                    "PASS: Android patch buffers verified ($panel); review the physical panel recording separately"
                }
                else -> error("Use -e panel sheet or -e panel overlay")
            }
            finish(Activity.RESULT_OK, Bundle().apply { putString("stream", "$result\n") })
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

    private class Edge(override var supportsDryMediaPreview: Boolean = true) : DirectEdge {
        val calls = mutableListOf<String>()
        var failPoint = false
        var started = false
        val colors = mutableListOf<Int>()
        val styles = mutableListOf<BooxStrokeStyle>()
        var width = 0f
        override fun start(host: View, width: Float, argb: Int, style: BooxStrokeStyle) {
            check(!started && host is BooxSceneSurface && host.hasWindowFocus() && width > 0f)
            this.width = width
            colors.add(argb)
            styles.add(style)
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
        var lastRepaint: Rect? = null
        override fun repaint(host: View, region: Rect?) {
            check(!started && calls.last() == "stop")
            lastRepaint = region?.let(::Rect)
            repaints++
        }
        var repaints = 0
    }

    private fun ready(sheet: EditorSheet) = waitFor { main {
        sheet.hasWindowFocus() && sheet.penDiagnostics()?.contains("active=false contact=false frameReady=true") == true
    } }

    private fun openDisposable(title: String, launch: Boolean = true): NamedEditorActivity {
        if (launch) {
            val launcher = checkNotNull(targetContext.packageManager.getLaunchIntentForPackage(targetContext.packageName))
            check(launcher.component?.className == SketchbookActivity::class.java.name)
            startActivitySync(launcher.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        val named = addMonitor(NamedEditorActivity::class.java.name, null, false)
        click(R.string.sketchbook_new)
        val field = awaitNode { it.className == "android.widget.EditText" }
        check(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, title)
        }))
        click(R.string.sketchbook_create)
        return (checkNotNull(waitForMonitorWithTimeout(named, 8_000)) as NamedEditorActivity).also { editor ->
            waitFor { main { editor.findViewById<EditorSheet>(R.id.sheet).page.document != null } }
        }
    }

    private fun verifyPatch(patch: PanelPatch, index: Int) {
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        try {
            waitFor(2_000) {
                val copied = CountDownLatch(1)
                var matching = false
                main { patch.copy(bitmap) { matching = it && patch.matches(bitmap, index); copied.countDown() } }
                check(copied.await(1, TimeUnit.SECONDS)) { "PixelCopy did not respond" }
                matching
            }
        } finally { bitmap.recycle() }
    }

    private fun panelNote(message: String) { Log.i("SketchfieldPanelPatch", message) }

    private fun checkPanelPatch(separate: Boolean) {
        val editor = openDisposable("Panel patch ${if (separate) "overlay" else "sheet"} ${System.currentTimeMillis()}")
        val sheet = editor.findViewById<EditorSheet>(R.id.sheet)
        fun state() = checkNotNull(sheet.penDiagnostics())
        main {
            check(state().contains("backend=boox-direct")) { "Requires the actual BOOX direct backend: ${state()}" }
            // Use the same contact in both arms without writing the user's tool preferences.
            sheet.page.apply {
                penStyle = InkStyle.FINELINER
                inkColor = InkColor.BLACK
                penSize = PenSize.MEDIUM
                lineTool = false
                recognizeShapes = false
                eraseWithNib = false
                partialErase = false
            }
        }
        ready(sheet)
        val patch = main { PanelPatch(sheet, separate) }
        try {
            waitFor { main { patch.ready } }
            ready(sheet)
            fun pulse(phase: String, index: Int, ownership: String, epoch: String? = null) {
                val (start, end) = main {
                    val before = state()
                    check(ownership in before && (epoch == null || " $epoch " in before)) {
                        "Contact or ownership changed during $phase; discard trial: $before"
                    }
                    patch.post(index)
                }
                panelNote("phase=$phase frame=$index lockStartMs=$start postedMs=$end")
                verifyPatch(patch, index)
                panelNote("phase=$phase frame=$index pixelCopy=match atMs=${SystemClock.uptimeMillis()}")
            }
            val idle = "active=false contact=false"
            val drawing = "active=true contact=true"
            panelNote("BASELINE: film the upper-left patch; keep the pen off the sheet")
            for (i in 0..2) {
                pulse("idle", i % 2, idle)
                SystemClock.sleep(850)
            }
            panelNote("DRAW NOW: keep the pen moving in the lower half for about five seconds, away from the patch")
            waitFor(45_000) { main { drawing in state() } }
            val epoch = main { state().split(' ').single { it.startsWith("epoch=") } }
            repeat(4) { i ->
                SystemClock.sleep(850)
                pulse("drawing", (i + 1) % 2, drawing, epoch)
            }
            panelNote("LIFT NOW: keep filming through lift and the idle STOP; no more patches are posted")
            waitFor(30_000) { main { idle in state() } }
            main {
                check("reason=idle" in state() && " $epoch " in state()) { "Not a normal STOP: ${state()}" }
                check(sheet.page.document?.strokeCount == 1) { "Expected one committed stroke" }
            }
            panelNote("STOP observed atMs=${SystemClock.uptimeMillis()}")
            waitSaved(editor)
            SystemClock.sleep(1_000)
        } finally { main { sheet.cancelGesture(); patch.close() } }
    }

    private fun checkFlow() {
        val edge = Edge()
        val factory = selectDirectPen
        main { selectDirectPen = { DirectSelection("injected", edge) } }
        try {
            val title = "Direct pen check"
            val editor = openDisposable(title)
            val sheet = editor.findViewById<EditorSheet>(R.id.sheet)
            for (separate in listOf(false, true)) {
                ready(sheet)
                val patch = main { PanelPatch(sheet, separate) }
                try {
                    waitFor { main { patch.ready } }
                    repeat(2) { i ->
                        main { patch.post(i) }
                        verifyPatch(patch, i)
                    }
                } finally { main { patch.close() } }
            }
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
                    start(sheet, 4f, Color.BLACK, BooxStrokeStyle.BRUSH); first(sheet, 90f, 110f, 4f, 0.25f)
                    point(sheet, 100f, 110f, 0.75f); up(); pause(); stop()
                }
            }
            val down = SystemClock.uptimeMillis()
            val traversal = CountDownLatch(1)
            val priorDraws = main {
                tip(sheet, down, MotionEvent.ACTION_DOWN, 90f, 110f, pressure = 0.25f)
                dispatch(sheet, down, MotionEvent.ACTION_MOVE, MotionEvent.TOOL_TYPE_STYLUS,
                    listOf(110f to 110f), batchX = 140f, pressure = 0.5f, batchPressure = 1.25f)
                check(edge.styles.single() == BooxStrokeStyle.BRUSH && edge.colors.single() == Color.BLACK && edge.width == 4f)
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
                check(edge.styles.last() == BooxStrokeStyle.FIXED_BRUSH)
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
            for ((style, width, nativeBrush) in listOf(
                Triple(InkStyle.HIGHLIGHTER, 14f, BooxStrokeStyle.MARKER),
                Triple(InkStyle.PENCIL, 3.2f, BooxStrokeStyle.CHARCOAL),
                Triple(InkStyle.BRUSH, 7.4f, BooxStrokeStyle.NEO_BRUSH),
            )) {
                main {
                    edge.calls.clear()
                    sheet.page.penStyle = style
                    val at = SystemClock.uptimeMillis()
                    tip(sheet, at, MotionEvent.ACTION_DOWN, 90f, 140f, pressure = .1f)
                    tip(sheet, at, MotionEvent.ACTION_MOVE, 140f, 140f, pressure = .7f)
                    tip(sheet, at, MotionEvent.ACTION_UP, 140f, 140f, pressure = .9f)
                    check(edge.calls == listOf("start", "first:90.0", "point:140.0", "up"))
                    check(edge.width == width && edge.styles.last() == nativeBrush)
                    check(edge.colors.last() == (0xff000000.toInt() or InkColor.RED.rgb))
                    val previewPressure = if (nativeBrush.followsPressure) listOf(.1f, .7f) else listOf(.5f, .5f)
                    check(edge.pressures.takeLast(2) == previewPressure)
                    val saved = sheet.page.document!![0]
                    check(saved.style == style && saved.color == InkColor.RED)
                    check(saved.samples.map { it.pressure } == listOf(.1f, .7f, .9f))
                }
                waitSaved(editor)
                ready(sheet)
                main {
                    val region = checkNotNull(edge.lastRepaint)
                    check(region.contains(90, 140) && region.contains(140, 140) && region.width() < sheet.width)
                }
                val replayed = surfacePixel(sheet, 115, 140)
                check(Color.red(replayed) > Color.blue(replayed) + 25)
                main { editor.findViewById<View>(R.id.undo).performClick() }
                waitSaved(editor)
                ready(sheet)
            }
            val draft = main {
                edge.supportsDryMediaPreview = false
                edge.calls.clear()
                sheet.page.penStyle = InkStyle.HIGHLIGHTER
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
                check(edge.calls.isEmpty()) { "This edge opted out of dry-media preview" }
                edge.supportsDryMediaPreview = true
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
                // A palm arrives at index zero. The stylus has moved to index one and keeps firmware ink.
                tip(sheet, at, MotionEvent.ACTION_DOWN, 90f, 140f)
                dispatch(sheet, at, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.TOOL_TYPE_FINGER,
                    listOf(410f to 250f, 90f to 140f), palmFirst = true)
                dispatch(sheet, at, MotionEvent.ACTION_MOVE, MotionEvent.TOOL_TYPE_FINGER,
                    listOf(420f to 250f, 110f to 140f), palmFirst = true)
                dispatch(sheet, at, MotionEvent.ACTION_POINTER_UP, MotionEvent.TOOL_TYPE_FINGER,
                    listOf(425f to 250f, 120f to 140f), palmFirst = true)
                tip(sheet, at, MotionEvent.ACTION_UP, 140f, 140f)
                check(sheet.page.document!!.singleStrokeXs() == listOf(90.0, 90.0, 110.0, 120.0, 140.0))
                check(edge.calls == listOf("start", "first:90.0", "point:110.0", "point:120.0", "point:140.0", "up"))
                editor.findViewById<View>(R.id.undo).performClick()
            }
            waitSaved(editor)
            ready(sheet)
            main {
                edge.calls.clear()
                val at = SystemClock.uptimeMillis()
                // A palm is already resting on screen before the stylus touches down.
                dispatch(sheet, at, MotionEvent.ACTION_DOWN, MotionEvent.TOOL_TYPE_FINGER, listOf(410f to 250f))
                dispatch(sheet, at, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    MotionEvent.TOOL_TYPE_FINGER, listOf(410f to 250f, 95f to 145f), palmFirst = true)
                dispatch(sheet, at, MotionEvent.ACTION_MOVE, MotionEvent.TOOL_TYPE_FINGER,
                    listOf(412f to 250f, 135f to 145f), palmFirst = true)
                dispatch(sheet, at, MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    MotionEvent.TOOL_TYPE_FINGER, listOf(412f to 250f, 155f to 145f), palmFirst = true)
                dispatch(sheet, at, MotionEvent.ACTION_UP, MotionEvent.TOOL_TYPE_FINGER, listOf(412f to 250f))
                check(sheet.page.document!!.singleStrokeXs() == listOf(95.0, 135.0, 155.0))
                check(edge.calls == listOf("start", "first:95.0", "point:135.0", "point:155.0", "up"))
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
                // Only the historical point's cap crosses the top toolbar edge; send neither point.
                dispatch(sheet, at + 1, MotionEvent.ACTION_MOVE, MotionEvent.TOOL_TYPE_STYLUS,
                    listOf(90f to 2.5f), batchX = 130f, pressure = 1f)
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
            val postsBeforeColor = main {
                scene(sheet).posts.also { check(editor.findViewById<View>(R.id.ink_color).performClick()) }
            }
            awaitNode { it.contentDescription == targetContext.getText(R.string.ink_yellow) }
            main { check(sheet.hasWindowFocus() && scene(sheet).ready) }
            val blackSwatch = awaitNode { it.contentDescription == targetContext.getText(R.string.ink_black) }
            check(blackSwatch.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            main {
                check(sheet.hasWindowFocus() && scene(sheet).ready && scene(sheet).posts == postsBeforeColor)
                check(sheet.page.inkColor == InkColor.BLACK)
            }
            val postsBeforePopup = main {
                scene(sheet).posts.also { check(editor.findViewById<View>(R.id.drawing_tool).performClick()) }
            }
            awaitNode { it.text == targetContext.getText(R.string.sketchbook_eraser) }
            sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            waitFor { main { sheet.hasWindowFocus() } }
            main {
                check(scene(sheet).ready && scene(sheet).posts == postsBeforePopup) {
                    "Closing a tool popup must not invalidate an unchanged scene"
                }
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

    /** Reproducible app-work comparison. Synthetic input cannot measure Android delivery or the panel. */
    private fun checkDenseTimings(brush: String): String {
        check(BuildConfig.BOOX_INK_TIMINGS) { "Build with -PbooxInkTimings=true" }
        val style = when (brush) {
            "highlighter" -> InkStyle.HIGHLIGHTER
            "pencil" -> InkStyle.PENCIL
            else -> error("Use -e timing highlighter or -e timing pencil")
        }
        val factory = selectDirectPen
        val edge = Edge(supportsDryMediaPreview = false)
        main { selectDirectPen = { DirectSelection("timing-injected", edge) } }
        try {
            val editor = openDisposable("Dense $brush timing ${System.currentTimeMillis()}")
            val sheet = editor.findViewById<EditorSheet>(R.id.sheet)
            ready(sheet)
            val (w, h) = main { sheet.width.toFloat() to sheet.height.toFloat() }
            val count = 768
            val random = kotlin.random.Random(8317)
            val dry = List(count) { i ->
                val x = w * (.20 + .60 * random.nextDouble())
                val y = h * (.36 + .24 * random.nextDouble())
                val samples = List(5) { k ->
                    StrokeSample(x + (k - 2) * w * .009, y + h * (.08 * random.nextDouble() - .04),
                        k.toLong(), (1 + k) * .15f)
                }
                val oldStyle = if (i % 8 == 0) InkStyle.PENCIL else InkStyle.PEN
                Stroke(i + 1L, samples, style = oldStyle, color = InkColor.entries[i % InkColor.entries.size])
            }
            val fixture = StrokeDocument(count.toLong(), count + 1L, dry)
            val timings = main {
                // This synthetic document is intentionally in memory. Do not enqueue fake rows in SQLite.
                sheet.display(fixture)
                sheet.page.commitEdit = { edit -> edit(fixture) }
                sheet.page.penStyle = InkStyle.PEN // Start preparation explicitly after the fixture has posted.
                sheet.page.inkColor = if (style == InkStyle.PENCIL) InkColor.RED else InkColor.YELLOW
                checkNotNull(scene(sheet).timings)
            }
            ready(sheet)
            val retained = BuildConfig.BOOX_RETAINED_INK
            fun contact(row: Int, interruptPreparation: Boolean) {
                val y = h * (.40f + row * .018f)
                var at = 0L
                var priorPosts = 0L
                var initialSteps = 0L
                waitFor { main {
                    val host = scene(sheet)
                    val steps = host.retained?.steps ?: 0L
                    if (interruptPreparation && steps == 0L) false else {
                        if (retained) check(host.retainedReady != interruptPreparation)
                        if (interruptPreparation) timings.reset()
                        initialSteps = steps
                        at = SystemClock.uptimeMillis()
                        priorPosts = host.posts
                        tip(sheet, at, MotionEvent.ACTION_DOWN, w * .20f, y - 4f, .3f)
                        true
                    }
                } }
                waitFor { main { scene(sheet).posts > priorPosts } }
                for (point in 1..8) {
                    priorPosts = main {
                        val posts = scene(sheet).posts
                        tip(sheet, at, MotionEvent.ACTION_MOVE,
                            w * (.20f + point * .07f), y + if (point % 2 == 0) -4f else 4f, .3f + point * .06f)
                        posts
                    }
                    waitFor { main { scene(sheet).posts > priorPosts } }
                }
                main {
                    check((scene(sheet).retained?.steps ?: 0L) == initialSteps)
                    tip(sheet, at, MotionEvent.ACTION_UP, w * .76f, y - 4f, .78f)
                }
                ready(sheet)
            }
            return buildString {
                appendLine("PASS: dense surface timings, synthetic input, no panel")
                appendLine("retained=${BuildConfig.BOOX_RETAINED_INK} brush=$brush seed_strokes=$count width=$w height=$h")
                main {
                    sheet.page.penStyle = style
                    scene(sheet).schedulePreparation()
                }
                for ((phase, rows) in listOf("early" to 0..0, "prepared_first" to 1..1, "warm" to 2..9)) {
                    val early = phase == "early"
                    if (!early && retained) waitFor { main { scene(sheet).retainedReady } }
                    if (phase == "prepared_first" && retained) {
                        appendLine("phase=idle_preparation")
                        append(main {
                            check(timings.count(Stage.RETAINED_BUILD) > 1L)
                            val report = timings.report().lineSequence().filter {
                                it.startsWith("stage ") || it.startsWith("retained_build ")
                            }
                            report.joinToString("\n", postfix = "\n")
                        })
                    }
                    main { timings.reset() }
                    rows.forEach { contact(it, interruptPreparation = early && retained) }
                    appendLine("phase=$phase contacts=${rows.count()}")
                    append(main {
                        check(timings.count(Stage.PAGE_INPUT) == rows.count() * 10L)
                        check(timings.count(Stage.FRAME_DRAW) >= rows.count() * 9L && timings.count(Stage.HOLDER_POST) > 0L)
                        val usesCache = retained && !early
                        check(timings.count(Stage.VECTOR_REPLAY) == if (usesCache) 0L else timings.count(Stage.FRAME_DRAW))
                        if (usesCache) {
                            check(timings.count(Stage.RETAINED_BUILD) == 0L)
                            check(timings.count(Stage.RETAINED_LIFT) == rows.count().toLong())
                        }
                        check(edge.calls.isEmpty())
                        timings.report()
                    })
                }
                main {
                    check(fixture.strokeCount == count + 10)
                    if (retained) check(scene(sheet).retained?.builds == 1L && scene(sheet).retained?.promotions == 9L)
                }
            }
        } finally { main { selectDirectPen = factory } }
    }

    private fun checkRetainedInk() {
        // The preceding check demonstrates reopening the real sketch. Return to the launcher.
        sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        val factory = selectDirectPen
        val edge = Edge(supportsDryMediaPreview = false)
        main { selectDirectPen = { DirectSelection("injected", edge) } }
        try {
            val title = "Retained pixels check"
            val editor = openDisposable(title, launch = false)
            val sheet = editor.findViewById<EditorSheet>(R.id.sheet)
            fun cache() = checkNotNull(scene(sheet).retained)
            fun down(x: Float, y: Float, pressure: Float = .5f): Long = SystemClock.uptimeMillis().also {
                tip(sheet, it, MotionEvent.ACTION_DOWN, x, y, pressure)
            }
            ready(sheet)
            main {
                sheet.page.inkColor = InkColor.RED
                val at = down(130f, 95f)
                tip(sheet, at, MotionEvent.ACTION_UP, 130f, 250f)
            }
            waitSaved(editor)
            ready(sheet)
            val crossing = surfacePixel(sheet, 130, 140)
            main { check(editor.findViewById<View>(R.id.brush_highlighter).performClick()) }
            waitFor { main { scene(sheet).retainedReady } }
            val contact = main {
                check(sheet.page.penStyle == InkStyle.HIGHLIGHTER && cache().steps > 1L)
                sheet.page.inkColor = InkColor.BLACK
                down(90f, 140f).also { tip(sheet, it, MotionEvent.ACTION_MOVE, 170f, 140f) }
            }
            ready(sheet)
            val live = surfacePixel(sheet, 110, 140)
            check(live != Color.WHITE && surfacePixel(sheet, 130, 140) != crossing)
            val beforeLift = main {
                check(cache().builds == 1L)
                // Cross the same pass and fully cover the eventual lift cap, including its
                // antialiased edges. Merely repeating an edge sample can change its coverage.
                tip(sheet, contact, MotionEvent.ACTION_MOVE, 170f, 138f)
                tip(sheet, contact, MotionEvent.ACTION_MOVE, 90f, 138f)
                tip(sheet, contact, MotionEvent.ACTION_MOVE, 90f, 142f)
                tip(sheet, contact, MotionEvent.ACTION_MOVE, 170f, 142f)
                tip(sheet, contact, MotionEvent.ACTION_MOVE, 110f, 140f)
                scene(sheet).posts
            }
            ready(sheet)
            check(surfacePixel(sheet, 110, 140) == live)
            main {
                check(cache().builds == 1L && scene(sheet).posts > beforeLift)
                val posts = scene(sheet).posts
                tip(sheet, contact, MotionEvent.ACTION_UP, 110f, 140f)
                check(scene(sheet).ready && scene(sheet).posts == posts && cache().unchangedLifts == 1L) {
                    "Stationary lift: ${sheet.penDiagnostics()} beforePosts=$posts " +
                        "promotions=${cache().promotions} unchanged=${cache().unchangedLifts}"
                }
                check(cache().promotions == 1L && sheet.page.document!![1].samples.size == 8)
            }
            waitSaved(editor)
            assertReplayPixels(sheet, android.graphics.Rect(80, 125, 180, 155))

            val pencil = main {
                sheet.page.penStyle = InkStyle.PENCIL
                sheet.page.inkColor = InkColor.RED
                down(90f, 210f, .8f).also {
                    tip(sheet, it, MotionEvent.ACTION_MOVE, 170f, 210f, .2f)
                    tip(sheet, it, MotionEvent.ACTION_MOVE, 125f, 210f, .6f)
                }
            }
            ready(sheet)
            val pencilBefore = surfacePixel(sheet, 110, 210)
            check(pencilBefore != Color.WHITE && surfacePixel(sheet, 190, 210) == Color.WHITE)
            main {
                tip(sheet, pencil, MotionEvent.ACTION_UP, 195f, 210f, .4f)
                check(!scene(sheet).ready && cache().promotions == 2L && cache().builds == 1L)
                check(sheet.page.document!![2].samples.map { it.pressure } == listOf(.8f, .2f, .6f, .4f))
            }
            ready(sheet)
            waitSaved(editor)
            check(surfacePixel(sheet, 110, 210) == pencilBefore && surfacePixel(sheet, 190, 210) != Color.WHITE)
            assertReplayPixels(sheet, android.graphics.Rect(80, 203, 201, 217))

            val cancel = main { down(90f, 190f).also { tip(sheet, it, MotionEvent.ACTION_MOVE, 170f, 190f) } }
            ready(sheet)
            check(surfacePixel(sheet, 110, 190) != Color.WHITE)
            main { tip(sheet, cancel, MotionEvent.ACTION_CANCEL, 170f, 190f) }
            ready(sheet)
            check(surfacePixel(sheet, 110, 190) == Color.WHITE && surfacePixel(sheet, 110, 210) == pencilBefore)
            main {
                editor.findViewById<View>(R.id.undo).performClick()
                check(!scene(sheet).retainedReady)
            }
            ready(sheet)
            waitSaved(editor)
            check(surfacePixel(sheet, 110, 210) == Color.WHITE && surfacePixel(sheet, 110, 140) == live)
            waitFor { main { scene(sheet).retainedReady && cache().builds == 2L } }
            main { pan(sheet, 295f, 125f); check(!scene(sheet).retainedReady) }
            waitFor { main { scene(sheet).retainedReady && cache().builds == 3L } }
            main { pan(sheet, 125f, 295f) }
            ready(sheet)
            sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            val reopened = addMonitor(NamedEditorActivity::class.java.name, null, false)
            click(title)
            val recovered = checkNotNull(waitForMonitorWithTimeout(reopened, 8_000)) as NamedEditorActivity
            waitSaved(recovered)
            val newSheet = recovered.findViewById<EditorSheet>(R.id.sheet)
            ready(newSheet)
            check(main { newSheet.page.document?.strokeCount == 2 && newSheet.page.document?.get(1)?.style == InkStyle.HIGHLIGHTER })
            assertReplayPixels(newSheet, android.graphics.Rect(80, 125, 180, 155))
            check(surfacePixel(newSheet, 110, 140) == live)
        } finally { main { selectDirectPen = factory } }
    }

    private fun assertReplayPixels(sheet: EditorSheet, region: android.graphics.Rect) {
        val actual = Bitmap.createBitmap(region.width(), region.height(), Bitmap.Config.ARGB_8888)
        val expected = Bitmap.createBitmap(region.width(), region.height(), Bitmap.Config.ARGB_8888)
        val copied = CountDownLatch(1)
        var result = -1
        try {
            main {
                val reference = Canvas(expected)
                reference.drawColor(Color.WHITE)
                reference.translate(-region.left.toFloat(), -region.top.toFloat())
                sheet.page.draw(reference, showDraft = false)
                PixelCopy.request(scene(sheet), region, actual, { result = it; copied.countDown() }, Handler(sheet.context.mainLooper))
            }
            check(copied.await(3, TimeUnit.SECONDS) && result == PixelCopy.SUCCESS)
            for (y in 0 until region.height()) for (x in 0 until region.width()) {
                val a = actual.getPixel(x, y)
                val e = expected.getPixel(x, y)
                fun within(channel: (Int) -> Int) = kotlin.math.abs(channel(a) - channel(e)) <= 8
                check(within(Color::red) && within(Color::green) && within(Color::blue)) {
                    "Retained pixel differs from vector replay at (${region.left + x}, ${region.top + y}): ${a.toUInt().toString(16)} != ${e.toUInt().toString(16)}"
                }
            }
        } finally { actual.recycle(); expected.recycle() }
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
            val matches = it.text?.toString().equals(label, ignoreCase = true) ||
                it.contentDescription?.toString().equals(label, ignoreCase = true)
            if (!matches || !it.isVisibleToUser) return@awaitNode false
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
    private fun waitFor(timeoutMs: Long = 8_000, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (!predicate()) {
            check(SystemClock.uptimeMillis() < deadline) { "Timed out waiting for Sketchbook state" }
            SystemClock.sleep(25)
        }
    }
    private fun <T> main(action: () -> T): T = FutureTask(action).also { runOnMainSync(it) }.get()
}
