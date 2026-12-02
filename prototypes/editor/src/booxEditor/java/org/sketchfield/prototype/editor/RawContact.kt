package org.sketchfield.prototype.editor

import org.sketchfield.core.canvas.Viewport
import org.sketchfield.core.ink.StrokeSample

/** SDK view pixels, device pressure units and SDK timestamp. Never retain a mutable SDK point. */
internal data class PenPoint(val x: Float, val y: Float, val force: Float, val timeMs: Long)

/** One receiver per helper. The pinned SF reader posts callbacks to its host View (editor thread).
 * MOVE/LIST only collect measurements. Only END can call the editor or ask for a surface post. */
internal class RawContact(
    private val camera: Viewport,
    private val pressureMax: Float,
    private val inside: (Float, Float) -> Boolean,
    private val began: () -> Unit,
    private val lifted: (samples: List<StrokeSample>, eraserRadius: Double?, fromList: Boolean) -> Unit,
) {
    init { require(pressureMax.isFinite() && pressureMax > 0f) }

    private class Draft(val erase: Boolean, val left: Double, val top: Double, val scale: Double, val first: PenPoint?) {
        val moves = ArrayList<PenPoint>()
        var list: List<PenPoint>? = null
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

    fun arm() { accepting = true } // Only after open and SDK flag checks succeed.
    fun retire() { accepting = false; draft = null; contactHoldsPost = false } // Before close(), even on a partial open.

    fun contactUp() { contactHoldsPost = false; draft?.sawContactUp = true }
    fun contactDown() {
        if (!accepting) return
        contactHoldsPost = true
        val old = draft ?: return
        if (!old.sawContactUp) return
        // DOWN(B) can precede LIST/END(A). Keep A eligible, but not live. Only replace A
        // when both the Android recontact and the next SDK BEGIN have arrived, in either order.
        val next = old.afterUpBegin
        if (next == null) old.recontactBeforeBegin = true else draft = next
    }

    fun begin(erase: Boolean, p: PenPoint?) {
        if (!accepting) return
        fun fresh() = Draft(erase, camera.worldX(0.0), camera.worldY(0.0), camera.scale, p)
        val d = liveDraft ?: fresh().also { draft = it; began() }
        // Like the standalone reference: keep a repeated BEGIN in this stroke unless Android
        // confirms a second contact. Then only the SDK suffix since that BEGIN belongs to it.
        if (d.sawContactUp && d.afterUpBegin == null) d.afterUpBegin = fresh()
        d.record(erase, p)
    }

    fun move(erase: Boolean, p: PenPoint) { draft?.record(erase, p) }

    private fun Draft.record(erase: Boolean, p: PenPoint?) {
        val malformed = p != null && !valid(p)
        includingPossibleNext { d ->
            if (erase != d.erase || malformed) d.invalid = true
            if (!d.invalid && p != null && p != d.moves.lastOrNull()) d.moves.add(p)
        }
    }

    fun list(erase: Boolean, points: Iterable<PenPoint>) {
        val d = draft ?: return
        val copy = points.toList()
        val malformed = copy.any { !valid(it) }
        d.includingPossibleNext {
            if (erase != it.erase || malformed) it.invalid = true
            if (copy.isNotEmpty()) it.list = copy // cumulative, not appended to earlier lists/MOVEs
        }
    }

    fun end(erase: Boolean, p: PenPoint?, outside: Boolean = false) {
        val d = draft ?: return
        draft = null // duplicate END cannot add another command
        if (!d.recontactBeforeBegin) contactHoldsPost = false // END can release its own contact, not B's.
        val list = d.list
        val samples = ArrayList<StrokeSample>()
        if (!d.invalid && !outside && erase == d.erase && (p == null || valid(p))) {
            fun append(q: PenPoint) {
                val s = StrokeSample(d.left + q.x / d.scale, d.top + q.y / d.scale, q.timeMs, q.force / pressureMax)
                if (s != samples.lastOrNull()) samples.add(s) // equal timestamps alone do not imply a duplicate
            }
            d.first?.let(::append)
            (list ?: d.moves).forEach(::append)
            p?.let(::append)
        }
        lifted(samples, if (erase) 8.0 / d.scale else null, list != null)
    }

    private fun valid(p: PenPoint) = inside(p.x, p.y) && (p.force / pressureMax).isFinite()
}
