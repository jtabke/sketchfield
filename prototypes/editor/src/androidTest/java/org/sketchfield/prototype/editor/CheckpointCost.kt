package org.sketchfield.prototype.editor

import android.app.Activity
import android.content.Intent
import android.graphics.Point
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.view.MotionEvent
import android.view.View
import android.view.Window
import android.widget.TextView
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.fixtures.checkReplayPrefix
import org.sketchfield.fixtures.populateReplayScene
import org.sketchfield.prototype.checkpoint.PrototypeCheckpoint
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

private const val WARMUPS = 5
private const val RUNS = 20
private const val TIMEOUT_MS = 15_000L
private const val X = 320
private const val Y = 360
private fun now() = SystemClock.elapsedRealtimeNanos()
private fun ms(ns: Long) = String.format(Locale.ROOT, "%.3f", ns / 1e6)
private fun <T> RedrawCheck.main(block: () -> T): T = FutureTask(block).also { runOnMainSync(it) }.get()

private class Lift {
    var inject = 0L
    var enter = 0L
    var exit = 0L
    var upCpu = 0L
    var begin = 0L
    var end = 0L
    var captureCpu = 0L
    var label = 0L
}

private data class Status(val label: String, val acknowledged: Long?, val time: Long)

/** Observe the *real* session without replacing its Handler, executor, file operations or view. */
private class Meter(val activity: Activity, app: UiCheckApplication) {
    private val statuses = LinkedBlockingQueue<Status>()
    private val handler = Handler(Looper.getMainLooper())
    private val status = activity.findViewById<TextView>(R.id.status)
    val sheet = activity.findViewById<View>(R.id.sheet)
    private val original = activity.window.callback
    var lift: Lift? = null // main thread only
    private val watch = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun afterTextChanged(s: Editable?) {}
        override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {
            val at = now()
            statuses.add(Status(s.toString(), app.session.acknowledged, at))
        }
    }

    init {
        status.addTextChangedListener(watch)
        watch.onTextChanged(status.text, 0, 0, status.length())
        activity.window.callback = object : Window.Callback by original {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                val t = lift
                if (t == null || event.actionMasked != MotionEvent.ACTION_UP ||
                    event.getToolType(0) != MotionEvent.TOOL_TYPE_STYLUS) return original.dispatchTouchEvent(event)
                // The real session posts its capture during UP. Enclose it (including submission to
                // the single writer) in two main-queue markers, not a second call to snapshot().
                var cpu = 0L
                handler.post { t.begin = now(); cpu = Debug.threadCpuTimeNanos() }
                t.enter = now()
                val startCpu = Debug.threadCpuTimeNanos()
                val handled = original.dispatchTouchEvent(event)
                t.upCpu = Debug.threadCpuTimeNanos() - startCpu
                t.exit = now()
                handler.post { t.captureCpu = Debug.threadCpuTimeNanos() - cpu; t.end = now() }
                return handled
            }
        }
    }

    fun await(label: Int, opening: Boolean = false): Status {
        val expected = activity.getString(label)
        val deadline = now() + TIMEOUT_MS * 1_000_000
        while (true) {
            val next = statuses.poll(deadline - now(), TimeUnit.NANOSECONDS) ?: error("Timed out waiting for $expected")
            if (next.label == expected) return next
            check(opening && next.label == activity.getString(R.string.opening)) { "Expected $expected; saw $next" }
        }
    }

    fun remove() {
        status.removeTextChangedListener(watch)
        activity.window.callback = original
    }
}

private fun verifyMark(app: UiCheckApplication, size: Int, revision: Long) {
    val doc = checkNotNull(PrototypeCheckpoint.recover(app.sketchDirectory()))
    check(doc.revision == revision && doc.strokeCount == size + 1)
    checkReplayPrefix(doc, size) // Every original ID and sample still in painter order.
    val mark = doc[size]
    check(mark.id > size && mark.samples.size == 2 &&
        mark.samples.all { it.x == X.toDouble() && it.y == Y.toDouble() && it.pressure == 1f })
}

internal fun RedrawCheck.checkCheckpointCost(phase: String, size: Int, report: (String) -> Unit): String {
    require(size == 1000 || size == 10000)
    val app = targetContext.applicationContext as UiCheckApplication // Fail closed on storage substitution.
    app.workloadSize = size
    if (phase == "cost-seed") {
        val dir = Files.createDirectories(app.sketchDirectory())
        val doc = StrokeDocument()
        val hash = populateReplayScene(doc, size)
        val file = dir.resolve(PrototypeCheckpoint.NAME)
        Files.deleteIfExists(file) // Only this size's test-owned checkpoint.
        check(PrototypeCheckpoint.save(dir, null, doc.snapshot()) == size.toLong())
        return "seed=$size sha256=$hash bytes=${Files.size(file)}"
    }

    val cold = phase == "cost-cold"
    val processStart = Process.getStartElapsedRealtime() * 1_000_000 // Same clock, ms resolution.
    // Do not wait for startActivitySync's animation/idle barrier before trying the first mark.
    val monitor = addMonitor(EditorActivity::class.java.name, null, false)
    targetContext.startActivity(Intent(targetContext, EditorActivity::class.java).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    })
    val activity = checkNotNull(waitForMonitorWithTimeout(monitor, TIMEOUT_MS))
    val meter = main { Meter(activity, app) }
    var base = checkNotNull(meter.await(R.string.saved, opening = true).acknowledged)
    val deadline = now() + TIMEOUT_MS * 1_000_000
    val xy = IntArray(2)
    while (!main {
        val sheet = meter.sheet
        sheet.getLocationOnScreen(xy)
        sheet.isShown && sheet.hasWindowFocus() && sheet.width > 0 && sheet.height > 0
    }) {
        check(now() < deadline) { "Sheet never ready for input" }
        SystemClock.sleep(5)
    }
    val ready = now()
    val point = Point(xy[0] + X, xy[1] + Y)
    val viewport = main {
        // All 100 home strokes fit; even the nearest offscreen stroke starts at x >= 1024.
        check(meter.sheet.width in (X + 1)..1000 && meter.sheet.height > Y)
        check(!activity.findViewById<View>(R.id.undo).isEnabled)
        "${meter.sheet.width}x${meter.sheet.height}"
    }
    val lifts = ArrayList<Lift>()
    val count = if (cold) 1 else WARMUPS + RUNS
    repeat(count) { i ->
        val t = Lift()
        main { meter.lift = t }
        contact(MotionEvent.TOOL_TYPE_STYLUS, point, beforeLift = { t.inject = now() })
        check(meter.await(R.string.unsaved).acknowledged == base)
        val saved = meter.await(R.string.saved)
        check(saved.acknowledged == base + 1)
        t.label = saved.time
        check(t.inject <= t.enter && t.enter <= t.exit && t.exit <= t.begin && t.begin <= t.end && t.end <= t.label)
        if (cold) {
            // Stop at UP return; the changed revision and exact post-save records prove it took.
            report("COLD pid=${Process.myPid()} startMs=${processStart / 1_000_000} " +
                "viewport=$viewport readyMs=${ms(ready - processStart)} usableMs=${ms(t.exit - processStart)}")
        } else if (i >= WARMUPS) lifts.add(t)
        if (i == count - 1) verifyMark(app, size, base + 1) // Outside both clocks; before Undo.
        main {
            meter.lift = null
            check(activity.findViewById<View>(R.id.undo).performClick())
        }
        check(meter.await(R.string.unsaved).acknowledged == base + 1)
        base += 2
        check(meter.await(R.string.saved).acknowledged == base) // Same 100 visible before each lift/start.
    }
    if (!cold) {
        fun ranks(select: (Lift) -> Long): String {
            val values = lifts.map(select).sorted()
            fun rank(p: Double) = ms(values[ceil(values.size * p).toInt() - 1])
            return "${rank(0.50)}/${rank(0.95)}"
        }
        report("SAVE size=$size viewport=$viewport warmups=$WARMUPS n=$RUNS p50/p95 ms: " +
            "liftToSaved=${ranks { it.label - it.inject }} UP=${ranks { it.exit - it.enter }} " +
            "upCPU=${ranks { it.upCpu }} queued=${ranks { it.begin - it.exit }} " +
            "captureBracket=${ranks { it.end - it.begin }} captureCPU=${ranks { it.captureCpu }} " +
            "tailToLabel=${ranks { it.label - it.end }}")
    }
    main { meter.remove(); activity.finish() }
    return "$phase size=$size finalAcknowledged=$base"
}
