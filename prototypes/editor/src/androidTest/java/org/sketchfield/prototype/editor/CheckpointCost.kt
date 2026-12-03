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
import org.sketchfield.prototype.checkpoint.EditorSession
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
private fun now() = SystemClock.elapsedRealtimeNanos()
private fun ms(ns: Long) = String.format(Locale.ROOT, "%.3f", ns / 1e6)
private fun <T> RedrawCheck.main(block: () -> T): T = FutureTask(block).also { runOnMainSync(it) }.get()

private fun <T> List<T>.ranks(select: (T) -> Long): String {
    val sorted = map(select).sorted()
    fun rank(p: Double) = ms(sorted[ceil(size * p).toInt() - 1])
    return "${rank(0.50)}/${rank(0.95)}"
}

private class Lift(val write: WriteEdges? = null) {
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

private data class Status(val label: String, val acknowledged: Long?, val revision: Long?, val time: Long,
                          val frame: CompletableFuture<Long>?) {
    fun awaitFrame(): Long = checkNotNull(frame) { "No frame armed for $label revision $acknowledged" }
        .get(TIMEOUT_MS, TimeUnit.MILLISECONDS).also { check(it >= time) }
}

/** Observe the window and the selected session's toolbar and frame, not the unselected app session. */
private class Meter(val activity: Activity, private val selected: () -> EditorSession) {
    private val statuses = LinkedBlockingQueue<Status>()
    private val handler = Handler(Looper.getMainLooper())
    private val status = activity.findViewById<TextView>(R.id.status)
    val sheet = activity.findViewById<View>(R.id.sheet)
    val page get() = (sheet as EditorPane).page
    private val original = activity.window.callback
    var lift: Lift? = null // main thread only
    private val saved = activity.getString(R.string.saved)
    private val opening = activity.getString(R.string.opening)
    var frameRevision: Long? = null // Arm on main before the dot or its setup Undo.
    private var forFrame: Status? = null
    private val beforeDraw = ViewTreeObserver.OnPreDrawListener {
        forFrame?.let { candidate ->
            forFrame = null
            // Join this label's next draw only while that exact saved document is still displayed.
            if (status.text.toString() == saved && page.document?.revision == candidate.revision &&
                selected().acknowledged == candidate.acknowledged) {
                val frame = checkNotNull(candidate.frame)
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
            val ack = if (label == opening) null else selected().acknowledged
            val revision = page.document?.revision
            val frame = if (label == saved && ack != null && ack == revision && ack == frameRevision)
                CompletableFuture<Long>() else null
            val observed = Status(label, ack, revision, at, frame)
            // Drop an undrawn candidate if the toolbar changes again before pre-draw.
            forFrame = observed.takeIf { frame != null }
            statuses.add(observed)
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
                if (t.write != null) {
                    // The matched arms stamp the actual executors, without adding marker posts.
                    t.enter = now()
                    return original.dispatchTouchEvent(event).also { t.exit = now() }
                }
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
            check(opening && next.label == this.opening) { "Expected $expected; saw $next" }
        }
    }

    fun expect(label: Int, ack: Long, live: Long) = await(label).also {
        check(it.acknowledged == ack && it.revision == live) { "Expected live=$live ack=$ack; saw $it" }
    }

    fun live(arm: ActivityCostArm, revision: Long, dot: OfferedDot?, redo: Boolean): StrokeDocument {
        val doc = checkNotNull(page.document)
        check(doc === arm.loaded && selected() === arm.session && selected().acknowledged == revision &&
            doc.revision == revision && doc.strokeCount == arm.size + (if (dot == null) 0 else 1) &&
            doc.canUndo == (dot != null) && doc.canRedo == redo && sheet.hasWindowFocus() &&
            activity.findViewById<View>(R.id.undo).isEnabled == doc.canUndo) {
            "Attached Activity did not settle at r$revision"
        }
        check(page.camera.scale == 1.0 && page.camera.worldX(0.0) == 0.0 && page.camera.worldY(0.0) == 0.0)
        dot?.check(doc[arm.size])
        return doc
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
        mark.samples.all { it.x == DOT_X.toDouble() && it.y == DOT_Y.toDouble() && it.pressure == 1f })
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

    return measureActivityCost(phase, size, app, null, report)
}

internal fun RedrawCheck.measureActivityCost(phase: String, size: Int, app: UiCheckApplication,
                                             arm: ActivityCostArm?, report: (String) -> Unit): String {
    // Do not wait for startActivitySync's animation/idle barrier before trying the first mark.
    val monitor = addMonitor(EditorActivity::class.java.name, null, false)
    targetContext.startActivity(Intent(targetContext, EditorActivity::class.java).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    })
    val activity = checkNotNull(waitForMonitorWithTimeout(monitor, TIMEOUT_MS))
    val meter = main { Meter(activity) { arm?.session ?: app.session } }
    try { return timeActivityCost(phase, size, app, arm, meter, report) }
    finally { main { meter.remove(); activity.finish() } }
}

private fun RedrawCheck.timeActivityCost(phase: String, size: Int, app: UiCheckApplication, arm: ActivityCostArm?,
                                         meter: Meter, report: (String) -> Unit): String {
    val activity = meter.activity
    val cold = phase == "cost-cold"
    val processStart = Process.getStartElapsedRealtime() * 1_000_000 // Same clock, ms resolution.
    val initial = meter.await(R.string.saved, opening = true)
    var base = checkNotNull(initial.acknowledged)
    check(initial.revision == base)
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
    val point = Point(xy[0] + DOT_X, xy[1] + DOT_Y)
    val viewport = main {
        // All 100 home strokes fit; even the nearest offscreen stroke starts at x >= 1024.
        check(meter.sheet.width in (DOT_X + 1)..1000 && meter.sheet.height > DOT_Y)
        val label = activity.findViewById<TextView>(R.id.status)
        check(label.isShown && label.isHardwareAccelerated && label.width >= label.paint.measureText(label.text.toString()))
        check(!activity.findViewById<View>(R.id.undo).isEnabled)
        "${meter.sheet.width}x${meter.sheet.height}"
    }
    if (arm != null) {
        val hash = main {
            check(app.editDispatchTrial === arm.session && base == size.toLong())
            val doc = meter.live(arm, base, null, redo = false) // Same object recovered on the writer.
            val digest = arm.audit(doc, base, base + 1, null)
            val ink = (0 until size).map { doc[it] }
            val visible = ink.filter { it.inkBounds.intersects(-1.0, -1.0, meter.sheet.width + 1.0, meter.sheet.height + 1.0) }
            check(visible.map { it.id } == replayHomeIds)
            check(ink.none { it.inkBounds.intersects(DOT_X - 3.0, DOT_Y - 3.0, DOT_X + 3.0, DOT_Y + 3.0) })
            digest
        }
        report("ACTIVITY_FIXTURE backend=${arm.name} size=$size viewport=$viewport@${xy[0]},${xy[1]} " +
            "camera=0,0,1 visible=100 sha256=$hash startRevision=$base startNextId=${base + 1}")
        arm.settings?.let { report("ACTIVITY_SQLITE size=$size sqlite=${it.version} journal=${it.journal} synchronous=${it.synchronous}") }
    }
    val lifts = ArrayList<Lift>()
    val awaitResetFrame = arm != null || phase == "cost-save-settled"
    val observeReset = awaitResetFrame || phase == "cost-save-label"
    val count = if (cold) 1 else WARMUPS + RUNS
    repeat(count) { i ->
        val t = Lift(arm?.let { WriteEdges() })
        main {
            meter.lift = t
            meter.frameRevision = base + 1
            arm?.clock?.step = t.write
        }
        val stamp = { t.inject = now() }
        val offered = if (arm == null) contact(MotionEvent.TOOL_TYPE_STYLUS, point, beforeLift = stamp)
            else contact(MotionEvent.TOOL_TYPE_STYLUS, point, beforeInjectUp = stamp)
        meter.expect(R.string.unsaved, ack = base, live = base + 1)
        val saved = meter.expect(R.string.saved, ack = base + 1, live = base + 1)
        t.label = saved.time
        t.commit = saved.awaitFrame()
        check(t.inject > 0 && t.inject <= t.enter && t.enter <= t.exit)
        val dot = OfferedDot(size + i + 1L, offered)
        if (arm == null) check(t.exit <= t.begin && t.begin <= t.end && t.end <= t.label)
        else {
            val write = checkNotNull(t.write)
            write.verify(base, dot, add = true, sqlite = arm.sqlite, label = t.label)
            check(write.capturePost in t.enter..t.exit && t.exit <= write.captureEnter)
            main {
                val doc = meter.live(arm, base + 1, dot, redo = false)
                if (i == count - 1) arm.audit(doc, base + 1, dot.id + 1, dot)
            }
            if (i == count - 1) arm.auditStore(base + 1, dot.id + 1, dot)
        }
        if (cold) {
            // Stop at UP return; the changed revision and exact post-save records prove it took.
            report("COLD pid=${Process.myPid()} startMs=${processStart / 1_000_000} " +
                "viewport=$viewport readyMs=${ms(ready - processStart)} usableMs=${ms(t.exit - processStart)}")
        } else if (i >= WARMUPS) lifts.add(t)
        if (arm == null && i == count - 1) verifyMark(app, size, base + 1) // Outside both clocks; before Undo.
        val undo = arm?.let { WriteEdges() }
        main {
            meter.lift = null
            arm?.clock?.step = undo
            // Both dispatch conditions arm the callback. Historical cost-save and cold do not.
            meter.frameRevision = if (observeReset) base + 2 else null
            check(activity.findViewById<View>(R.id.undo).performClick())
        }
        meter.expect(R.string.unsaved, ack = base + 1, live = base + 2)
        base += 2
        val reset = meter.expect(R.string.saved, ack = base, live = base)
        if (awaitResetFrame) reset.awaitFrame() // Setup only; joins the matching Undo draw before the next DOWN.
        if (arm != null) {
            checkNotNull(undo).verify(base - 1, dot, add = false, sqlite = arm.sqlite, label = reset.time)
            main {
                val doc = meter.live(arm, base, null, redo = true)
                if (i == count - 1) arm.audit(doc, base, dot.id + 1, null)
            }
            if (i == count - 1) arm.auditStore(base, dot.id + 1, null)
        }
    }
    if (arm != null) {
        reportActivityTimes(arm, lifts, report)
        report("ACTIVITY_AUDIT backend=${arm.name} size=$size exactSeedAddUndo=true finalRevision=$base " +
            "finalNextId=${size + count + 1} joinedUndoFrames=$count")
        return "$phase backend=${arm.name} size=$size finalAcknowledged=$base"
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
    return "$phase size=$size finalAcknowledged=$base"
}

private fun reportActivityTimes(arm: ActivityCostArm, lifts: List<Lift>, report: (String) -> Unit) {
    check(lifts.size == RUNS)
    val key = "backend=${arm.name} size=${arm.size}"
    val overlaps = lifts.count { checkNotNull(it.write).let { w -> w.workerEnter < w.captureExit } }
    fun span(edge: (Lift, WriteEdges) -> Long) = lifts.ranks { edge(it, checkNotNull(it.write)) }
    report("ACTIVITY_SAVE $key warmups=$WARMUPS n=${lifts.size} workerInsideCapture=$overlaps p50/p95 ms: " +
        "injectToUP=${span { t, _ -> t.enter - t.inject }} UP=${span { t, _ -> t.exit - t.enter }} " +
        "upToCapture=${span { t, w -> w.captureEnter - t.exit }} captureToSubmit=${span { _, w -> w.submit - w.captureEnter }} " +
        "submitToWorker=${span { _, w -> w.workerEnter - w.submit }} worker=${span { _, w -> w.writeReturn - w.workerEnter }} " +
        "writeCall=${span { _, w -> w.writeReturn - w.writeEnter }} returnToPost=${span { _, w -> w.receiptPost - w.writeReturn }} " +
        "postToDispatch=${span { _, w -> w.receiptDispatch - w.receiptPost }} " +
        "dispatchToSaved=${span { t, w -> t.label - w.receiptDispatch }} liftToSaved=${span { t, _ -> t.label - t.inject }} " +
        "savedToFrame=${span { t, _ -> t.commit - t.label }} liftToFrame=${span { t, _ -> t.commit - t.inject }}")
    // Emit raw paired edges only after the last audit. Offsets are ns on the same clock, not ranked separately.
    lifts.forEachIndexed { i, t ->
        val w = checkNotNull(t.write)
        val edges = linkedMapOf("upEnter" to t.enter, "upExit" to t.exit, "capturePost" to w.capturePost,
            "captureEnter" to w.captureEnter, "submit" to w.submit, "captureExit" to w.captureExit, "workerEnter" to w.workerEnter,
            "writeEnter" to w.writeEnter, "writeReturn" to w.writeReturn, "receiptPost" to w.receiptPost,
            "receiptDispatch" to w.receiptDispatch, "saved" to t.label, "frame" to t.commit)
        report("ACTIVITY_EDGES $key trial=${i + 1} revision=${checkNotNull(w.written).revision} injectNs=${t.inject} " +
            edges.entries.joinToString(" ") { "${it.key}=${it.value - t.inject}" })
    }
}
