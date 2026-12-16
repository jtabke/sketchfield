package org.sketchfield.prototype.editor

import org.sketchfield.core.canvas.Viewport
import org.sketchfield.core.ink.InkColor
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.PressureCurve
import org.sketchfield.core.ink.StrokeSample

/** Immutable copy of an SDK TouchPoint in view-local pixels. Never retain the mutable vendor object. */
internal data class RawSample(val x: Float, val y: Float, val force: Float, val timeMs: Long)

/** Brush metadata frozen at raw contact BEGIN so a mid-stroke setting change cannot corrupt the stroke. */
internal data class RawBrush(
    val size: PenSize,
    val style: InkStyle,
    val color: InkColor,
    val widthScale: Float = 1f,
    val pressureCurve: PressureCurve = PressureCurve.LINEAR,
    val smoothing: Float = 0f,
)

/** Completed raw contact ready to commit as one editable stroke or hardware-eraser sweep. */
internal data class CompletedRawStroke(
    val samples: List<StrokeSample>,
    val brush: RawBrush,
    val eraserRadius: Double?,
    val fromList: Boolean,
)

/**
 * Pure-Kotlin raw callback reconciler for TouchHelper.
 * Freezes the full Viewport (including rotation) and brush at BEGIN, keeps cumulative LIST
 * authoritative without concatenating MOVEs, and preserves stroke boundaries across rapid
 * recontacts (including a missed END on stroke A).
 */
internal class RawStrokeCollector(
    private val camera: Viewport,
    private val brushProvider: () -> RawBrush,
    private val pressureMax: Float,
    private val inside: (Float, Float) -> Boolean,
    private val began: () -> Unit,
    private val lifted: (CompletedRawStroke) -> Unit,
) {
    init { require(pressureMax.isFinite() && pressureMax > 0f) }

    private class Draft(
        val erase: Boolean,
        val pose: Viewport,
        val brush: RawBrush,
        val first: RawSample?,
    ) {
        val moves = ArrayList<RawSample>()
        var list: List<RawSample>? = null
        var invalid = false
        var sawContactUp = false
        var afterUpBegin: Draft? = null
        var recontactBeforeBegin = false

        inline fun includingPossibleNext(record: (Draft) -> Unit) {
            record(this)
            afterUpBegin?.let(record)
        }
    }

    private var accepting = false
    private var draft: Draft? = null
    private val liveDraft get() = draft?.takeUnless { it.recontactBeforeBegin }
    private var contactHoldsPost = false
    val down get() = liveDraft != null
    val holdsPost get() = contactHoldsPost || down

    fun arm() { accepting = true }
    fun retire() { accepting = false; draft = null; contactHoldsPost = false }

    fun contactUp() { contactHoldsPost = false; draft?.sawContactUp = true }

    fun contactDown() {
        if (!accepting) return
        contactHoldsPost = true
        val old = draft ?: return
        if (!old.sawContactUp) return
        val next = old.afterUpBegin
        if (next == null) old.recontactBeforeBegin = true else draft = next
    }

    private fun freezeViewport(): Viewport =
        Viewport(camera.worldX(0.0, 0.0), camera.worldY(0.0, 0.0), camera.scale, camera.angle)

    fun begin(erase: Boolean, p: RawSample?) {
        if (!accepting) return
        fun fresh() = Draft(erase, freezeViewport(), brushProvider(), p)
        val d = liveDraft ?: fresh().also { draft = it; began() }
        if (d.sawContactUp && d.afterUpBegin == null) d.afterUpBegin = fresh()
        d.record(erase, p)
    }

    fun move(erase: Boolean, p: RawSample) { draft?.record(erase, p) }

    private fun Draft.record(erase: Boolean, p: RawSample?) {
        val malformed = p != null && !valid(p)
        includingPossibleNext { d ->
            if (erase != d.erase || malformed) d.invalid = true
            if (!d.invalid && p != null && p != d.moves.lastOrNull()) d.moves.add(p)
        }
    }

    fun list(erase: Boolean, points: Iterable<RawSample>) {
        val d = draft ?: return
        val copy = points.toList()
        val malformed = copy.any { !valid(it) }
        d.includingPossibleNext {
            if (erase != it.erase || malformed) it.invalid = true
            if (copy.isNotEmpty()) it.list = copy
        }
    }

    fun end(erase: Boolean, p: RawSample?, outside: Boolean = false) {
        val d = draft ?: return
        draft = null
        if (!d.recontactBeforeBegin) contactHoldsPost = false
        val list = d.list
        val samples = ArrayList<StrokeSample>()
        if (!d.invalid && !outside && erase == d.erase && (p == null || valid(p))) {
            fun append(q: RawSample) {
                val wx = d.pose.worldX(q.x.toDouble(), q.y.toDouble())
                val wy = d.pose.worldY(q.y.toDouble(), q.x.toDouble())
                val rawPressure = q.force / pressureMax
                if (!wx.isFinite() || !wy.isFinite() || !rawPressure.isFinite()) return
                val pressure = if (erase) rawPressure else d.brush.pressureCurve.shape(rawPressure)
                val s = StrokeSample(wx, wy, q.timeMs, pressure)
                if (s != samples.lastOrNull()) samples.add(s)
            }
            d.first?.let(::append)
            (list ?: d.moves).forEach(::append)
            p?.let(::append)
        }
        lifted(CompletedRawStroke(samples, d.brush, if (erase) 8.0 / d.pose.scale else null, list != null))
    }

    private fun valid(p: RawSample) =
        p.x.isFinite() && p.y.isFinite() && inside(p.x, p.y) && (p.force / pressureMax).isFinite()
}
