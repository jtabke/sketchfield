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
    }

    private var accepting = false
    private var draft: Draft? = null
    val down get() = draft != null

    fun arm() { accepting = true } // Only after open and SDK flag checks succeed.
    fun retire() { accepting = false; draft = null } // Before close(), including a partially opened helper.

    fun begin(erase: Boolean, p: PenPoint?) {
        if (!accepting) return
        if (draft == null) {
            draft = Draft(erase, camera.worldX(0.0), camera.worldY(0.0), camera.scale, p)
            began()
        }
        if (draft?.erase != erase) draft?.invalid = true
        if (p != null) move(erase, p)
    }

    fun move(erase: Boolean, p: PenPoint) {
        val d = draft ?: return
        if (erase != d.erase || !valid(p)) d.invalid = true
        if (!d.invalid && p != d.moves.lastOrNull()) d.moves.add(p)
    }

    fun list(erase: Boolean, points: Iterable<PenPoint>) {
        val d = draft ?: return
        val copy = points.toList()
        if (erase != d.erase || copy.any { !valid(it) }) d.invalid = true
        if (copy.isNotEmpty()) d.list = copy // cumulative, never concatenate with earlier lists/MOVEs
    }

    fun end(erase: Boolean, p: PenPoint?, outside: Boolean = false) {
        val d = draft ?: return
        draft = null // duplicate END cannot add another command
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
