package org.sketchfield.prototype.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Debug
import android.os.SystemClock
import android.view.InputDevice
import android.view.LayoutInflater
import android.view.MotionEvent
import android.widget.FrameLayout
import org.sketchfield.core.ink.StrokeSample
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Locale
import java.util.Random
import kotlin.math.ceil

private const val SIDE = 512
private const val PAN = 256
private const val WARMUPS = 8
private const val RUNS = 30
private val homeIds = (1L..991L step 10).toList()

// Detached so the viewport is exact and no Choreographer frame races the measurement. Use the
// actual editor View, its pan handler and its draw method, not a second implementation of replay.
internal fun replaySheet(context: Context): EditorSheet = LayoutInflater.from(context)
    .inflate(R.layout.editor, FrameLayout(context), false).findViewById<EditorSheet>(R.id.sheet)
    .apply { layout(0, 0, SIDE, SIDE) }

internal fun panHorizontally(sheet: EditorSheet, from: Float, to: Float) {
    val down = SystemClock.uptimeMillis()
    val props = Array(2) { MotionEvent.PointerProperties().apply { id = it; toolType = MotionEvent.TOOL_TYPE_FINGER } }
    fun send(action: Int, x: Float, count: Int) {
        val points = Array(count) { MotionEvent.PointerCoords().apply { this.x = x; y = 128f + it * 64f } }
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, count, props, points,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        try { check(sheet.dispatchTouchEvent(event)) } finally { event.recycle() }
    }
    val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
    send(MotionEvent.ACTION_DOWN, from, 1)
    send(MotionEvent.ACTION_POINTER_DOWN or second, from, 2)
    send(MotionEvent.ACTION_MOVE, to, 2)
    send(MotionEvent.ACTION_POINTER_UP or second, to, 2)
    send(MotionEvent.ACTION_UP, to, 1)
}

private data class Time(val cpu: Long, val elapsed: Long)

private class Scene(context: Context, val size: Int) {
    val sheet = replaySheet(context)
    val returnTimes = ArrayList<Time>()
    val emptyTimes = ArrayList<Time>()
    private val canvas = Canvas(Bitmap.createBitmap(SIDE, SIDE, Bitmap.Config.ARGB_8888))
    private val starts = HashMap<Pair<Float, Float>, Long>()
    val hash: String

    init {
        // v1: W1 is a prefix of W2. The visible marks are interleaved, not simply the first 100.
        val random = Random(31L)
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = ByteBuffer.allocate(8 + 64 * 28) // Big endian: id, then (x, y, timeMs, pressure).
        repeat(size) { i ->
            val home = i < 1000 && i % 10 == 0
            val x = if (home) 8 + i / 10 % 10 * 20 else 1024 + i % 100 * 20
            val y = if (home) 8 + i / 100 * 32 else 8 + i / 100 * 16
            val stroke = sheet.document.addStroke(List(64) { j ->
                StrokeSample(x + j * 0.25, y + random.nextInt(9) * 0.25, i * 100L + j, random.nextInt(17) / 16f)
            })
            val first = stroke.samples.first()
            check(starts.put(first.x.toFloat() to first.y.toFloat(), stroke.id) == null)
            bytes.clear()
            bytes.putLong(stroke.id)
            for (s in stroke.samples) bytes.putDouble(s.x).putDouble(s.y).putLong(s.timeMs).putFloat(s.pressure)
            digest.update(bytes.array())
        }
        hash = digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    // Audit a separate draw, not the timed path. Each stroke emits exactly one uniquely located dot.
    fun audit(left: Int, report: (String) -> Unit) {
        val bitmap = Bitmap.createBitmap(SIDE, SIDE, Bitmap.Config.ARGB_8888)
        val submitted = ArrayList<Long>()
        val visible = ArrayList<Long>()
        var segments = 0
        try {
            sheet.draw(object : Canvas(bitmap) {
                override fun drawCircle(cx: Float, cy: Float, radius: Float, paint: Paint) {
                    val id = starts.getValue(cx + left to cy)
                    submitted.add(id)
                    // Fixture strokes are wholly inside or wholly outside; no edge cases in this count.
                    if (cx >= 0f && cx < SIDE && cy >= 0f && cy < SIDE) visible.add(id)
                }
                override fun drawLine(x0: Float, y0: Float, x1: Float, y1: Float, paint: Paint) { segments++ }
            })
        } finally { bitmap.recycle() }
        val expected = if (left == 0) homeIds else emptyList()
        check(visible == expected) { "size=$size left=$left visible IDs/order: $visible" }
        check(submitted == expected) { "size=$size left=$left unexpected submissions: ${submitted.size}" }
        check(segments == submitted.size * 63)
        report("size=$size left=$left dots=${submitted.size} segments=$segments " +
            "visibleIDs=${if (visible.isEmpty()) "none" else "1..991 step 10 (100)"}")
    }

    fun draw(): Time {
        val start = System.nanoTime()
        val cpu = Debug.threadCpuTimeNanos()
        sheet.draw(canvas)
        return Time(Debug.threadCpuTimeNanos() - cpu, System.nanoTime() - start)
    }
}

private fun List<Time>.percentiles(select: (Time) -> Long): String {
    val sorted = map(select).sorted()
    fun ms(fraction: Double) = sorted[ceil(sorted.size * fraction).toInt() - 1] / 1e6
    return String.format(Locale.ROOT, "%.3f/%.3f", ms(0.5), ms(0.95))
}

/** Opt-in instrumentation only. Report nearest ranks, not a time threshold or a panel result. */
internal fun checkReplay(context: Context, report: (String) -> Unit) {
    val scenes = listOf(Scene(context, 1000), Scene(context, 10000))
    for (scene in scenes) {
        report("v1 seed=31 samples=64 size=${scene.size} sha256=${scene.hash}")
        scene.audit(0, report)
        panHorizontally(scene.sheet, 384f, 128f)
        scene.audit(PAN, report)
        panHorizontally(scene.sheet, 128f, 384f)
        scene.audit(0, report)
    }
    repeat(WARMUPS + RUNS) { i ->
        for (scene in if (i % 2 == 0) scenes else scenes.asReversed()) {
            panHorizontally(scene.sheet, 384f, 128f)
            val empty = scene.draw()
            panHorizontally(scene.sheet, 128f, 384f)
            val returned = scene.draw()
            if (i >= WARMUPS) {
                scene.emptyTimes.add(empty)
                scene.returnTimes.add(returned)
            }
        }
    }
    for (scene in scenes) {
        fun reportTimes(stop: String, times: List<Time>) =
            report("size=${scene.size} $stop warmups=$WARMUPS runs=$RUNS p50/p95 ms: " +
                "UI-thread CPU=${times.percentiles { it.cpu }} elapsed=${times.percentiles { it.elapsed }}")
        reportTimes("returned visible=100", scene.returnTimes)
        reportTimes("away visible=0", scene.emptyTimes)
    }
    checkReplayClipping(context)
    report("Full-replay pixels and stroke order matched at origin and ±1e9 after edits")
}
