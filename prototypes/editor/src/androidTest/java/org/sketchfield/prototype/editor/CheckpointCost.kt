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
import android.view.ViewTreeObserver
import android.view.Window
import android.widget.TextView
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.ink.StrokeSample
import org.sketchfield.fixtures.checkReplayPrefix
import org.sketchfield.fixtures.populateReplayScene
import org.sketchfield.prototype.checkpoint.PrototypeCheckpoint
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CompletableFuture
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

private fun <T> List<T>.ranks(select: (T) -> Long): String {
    val sorted = map(select).sorted()
    fun rank(p: Double) = ms(sorted[ceil(size * p).toInt() - 1])
    return "${rank(0.50)}/${rank(0.95)}"
}

private class Lift {
    var inject = 0L
    var enter = 0L
    var exit = 0L
    var upCpu = 0L
    var queuedCpu = 0L
    var begin = 0L
    var end = 0L
    var captureCpu = 0L
    var label = 0L
    var commit = 0L
}

private data class Status(val label: String, val acknowledged: Long?, val time: Long, val frame: CompletableFuture<Long>?) {
    fun awaitFrame(): Long = checkNotNull(frame) { "No frame armed for $label revision $acknowledged" }
        .get(TIMEOUT_MS, TimeUnit.MILLISECONDS).also { check(it >= time) }
}

/** Observe the *real* session without replacing its Handler, executor, file operations or view. */
private class Meter(val activity: Activity, app: UiCheckApplication) {
    private val statuses = LinkedBlockingQueue<Status>()
    private val handler = Handler(Looper.getMainLooper())
    private val status = activity.findViewById<TextView>(R.id.status)
    val sheet = activity.findViewById<View>(R.id.sheet)
    private val original = activity.window.callback
    var lift: Lift? = null // main thread only
    private val saved = activity.getString(R.string.saved)
    var frameRevision: Long? = null // Arm on main before the dot or its setup Undo.
    private var forFrame: CompletableFuture<Long>? = null
    private val beforeDraw = ViewTreeObserver.OnPreDrawListener {
        forFrame?.let { frame ->
            forFrame = null
            if (status.text.toString() == saved) {
                status.viewTreeObserver.registerFrameCommitCallback { frame.complete(now()) }
            }
        }
        true
    }
    private val watch = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun afterTextChanged(s: Editable?) {}
        override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {
            val at = now()
            val label = s.toString()
            // Reading the initial Opening label must not start the session ourselves.
            val ack = if (label == activity.getString(R.string.opening)) null else app.session.acknowledged
            // Drop an undrawn candidate if the toolbar changes again before pre-draw.
            forFrame = if (label == saved && ack != null && ack == frameRevision) CompletableFuture() else null
            statuses.add(Status(label, ack, at, forFrame))
        }
    }

    init {
        status.viewTreeObserver.addOnPreDrawListener(beforeDraw)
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
                var exitCpu = 0L
                handler.post { t.begin = now(); cpu = Debug.threadCpuTimeNanos(); t.queuedCpu = cpu - exitCpu }
                t.enter = now()
                val startCpu = Debug.threadCpuTimeNanos()
                val handled = original.dispatchTouchEvent(event)
                exitCpu = Debug.threadCpuTimeNanos()
                t.upCpu = exitCpu - startCpu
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
        status.viewTreeObserver.removeOnPreDrawListener(beforeDraw)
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

    if (phase == "cost-writer") {
        // Attribution only, separate from the Activity measurement. Replace equal-sized valid ink.
        val dir = app.sketchDirectory()
        val doc = checkNotNull(PrototypeCheckpoint.recover(dir))
        checkReplayPrefix(doc, size)
        var base = doc.revision
        val times = ArrayList<LongArray>()
        repeat(WARMUPS + RUNS) { i ->
            doc.addStroke(listOf(StrokeSample(0.0, 0.0, 0L, 1f)))
            doc.undo()
            val capture = doc.snapshot()
            val edges = LongArray(4)
            edges[0] = now()
            base = PrototypeCheckpoint.save(dir, base, capture, openStage = {
                edges[1] = now()
                Files.newOutputStream(it)
            }, atMove = { fence, _ -> if (fence == PrototypeCheckpoint.MoveFence.BEFORE) edges[2] = now() })
            edges[3] = now()
            if (i >= WARMUPS) times.add(edges)
        }
        report("WRITER size=$size warmups=$WARMUPS n=$RUNS p50/p95 ms: " +
            "lockValidateOldCreateStage=${times.ranks { it[1] - it[0] }} " +
            "writeCloseVerify=${times.ranks { it[2] - it[1] }} moveReturn=${times.ranks { it[3] - it[2] }}")
        return "$phase size=$size"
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
        val label = activity.findViewById<TextView>(R.id.status)
        check(label.isShown && label.isHardwareAccelerated && label.width >= label.paint.measureText(label.text.toString()))
        check(!activity.findViewById<View>(R.id.undo).isEnabled)
        "${meter.sheet.width}x${meter.sheet.height}"
    }
    val lifts = ArrayList<Lift>()
    val awaitResetFrame = phase == "cost-save-settled"
    val observeReset = awaitResetFrame || phase == "cost-save-label"
    val count = if (cold) 1 else WARMUPS + RUNS
    repeat(count) { i ->
        val t = Lift()
        main { meter.lift = t; meter.frameRevision = base + 1 }
        contact(MotionEvent.TOOL_TYPE_STYLUS, point, beforeLift = { t.inject = now() })
        check(meter.await(R.string.unsaved).acknowledged == base)
        val saved = meter.await(R.string.saved)
        check(saved.acknowledged == base + 1)
        t.label = saved.time
        t.commit = saved.awaitFrame()
        check(t.inject <= t.enter && t.enter <= t.exit && t.exit <= t.begin && t.begin <= t.end && t.end <= t.label)
        if (cold) {
            // Stop at UP return; the changed revision and exact post-save records prove it took.
            report("COLD pid=${Process.myPid()} startMs=${processStart / 1_000_000} " +
                "viewport=$viewport readyMs=${ms(ready - processStart)} usableMs=${ms(t.exit - processStart)}")
        } else if (i >= WARMUPS) lifts.add(t)
        if (i == count - 1) verifyMark(app, size, base + 1) // Outside both clocks; before Undo.
        main {
            meter.lift = null
            // Both dispatch conditions arm the callback. Historical cost-save and cold do not.
            meter.frameRevision = if (observeReset) base + 2 else null
            check(activity.findViewById<View>(R.id.undo).performClick())
        }
        check(meter.await(R.string.unsaved).acknowledged == base + 1)
        base += 2
        val reset = meter.await(R.string.saved)
        check(reset.acknowledged == base)
        if (awaitResetFrame) reset.awaitFrame() // Setup only; never pace input in the editor.
    }
    if (!cold) {
        report("SAVE size=$size viewport=$viewport reset=${if (awaitResetFrame) "frame" else "label"} " +
            "warmups=$WARMUPS n=$RUNS p50/p95 ms: " +
            "liftToSaved=${lifts.ranks { it.label - it.inject }} injectToUP=${lifts.ranks { it.enter - it.inject }} " +
            "UP=${lifts.ranks { it.exit - it.enter }} " +
            "upCPU=${lifts.ranks { it.upCpu }} queued=${lifts.ranks { it.begin - it.exit }} " +
            "queuedCPU=${lifts.ranks { it.queuedCpu }} captureBracket=${lifts.ranks { it.end - it.begin }} captureCPU=${lifts.ranks { it.captureCpu }} " +
            "tailToLabel=${lifts.ranks { it.label - it.end }} labelToFrame=${lifts.ranks { it.commit - it.label }} " +
            "liftToFrame=${lifts.ranks { it.commit - it.inject }}")
    }
    main { meter.remove(); activity.finish() }
    return "$phase size=$size finalAcknowledged=$base"
}
