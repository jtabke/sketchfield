package org.sketchfield.core.document

import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.ink.InkBounds
import org.sketchfield.core.ink.StrokeSample
import java.util.Collections

/** Stable identity within one document. Only the list needs a snapshot: its samples are values. */
class Stroke(val id: Long, input: List<StrokeSample>) {
    val samples: List<StrokeSample> = Collections.unmodifiableList(ArrayList(input))
    val inkBounds = BasicPen.bounds(samples)
}

/** Committed strokes are in painter order. History keeps edit deltas, never copies of the samples. */
class StrokeDocument() {
    private val strokes = ArrayList<Stroke>()
    private val history = ArrayList<Edit>()
    private var cursor = 0 // Next edit to redo.
    private var nextId = 1L

    var revision = 0L
        private set

    /** Capture on the document's owning thread. Copy painter-order references, not sample lists. */
    class Snapshot internal constructor(document: StrokeDocument) {
        val revision = document.revision
        val nextId = document.nextId
        val strokes: List<Stroke> = Collections.unmodifiableList(ArrayList(document.strokes))
    }

    fun snapshot() = Snapshot(this)

    /** Rebuild committed ink, not session history. The allocator includes IDs no longer visible. */
    constructor(revision: Long, nextId: Long, restored: List<Stroke>) : this() {
        require(nextId >= 1 && revision >= nextId - 1) { "Invalid revision or next stroke ID" }
        val ids = HashSet<Long>()
        require(restored.all { it.id in 1 until nextId && ids.add(it.id) }) { "Invalid or duplicate stroke ID" }
        this.revision = revision
        this.nextId = nextId
        strokes.addAll(restored)
    }

    val strokeCount: Int get() = strokes.size
    val canUndo: Boolean get() = cursor > 0
    val canRedo: Boolean get() = cursor < history.size

    operator fun get(index: Int): Stroke = strokes[index]

    /** On-demand extent of committed ink, including off-screen strokes but not removed strokes. */
    fun inkBounds(): InkBounds? {
        val first = strokes.firstOrNull()?.inkBounds ?: return null
        var left = first.left
        var top = first.top
        var right = first.right
        var bottom = first.bottom
        for (i in 1 until strokes.size) {
            val b = strokes[i].inkBounds
            left = minOf(left, b.left)
            top = minOf(top, b.top)
            right = maxOf(right, b.right)
            bottom = maxOf(bottom, b.bottom)
        }
        return InkBounds(left, top, right, bottom)
    }

    /** Commit once at lift. The caller can immediately clear and reuse its input buffer. */
    fun addStroke(samples: List<StrokeSample>): Stroke {
        require(samples.isNotEmpty()) { "An empty gesture is not a stroke" }
        check(nextId < Long.MAX_VALUE) { "Stroke IDs exhausted" }
        val stroke = Stroke(nextId, samples)
        commit(Add(stroke))
        nextId++
        return stroke
    }

    internal fun erase(hits: Set<Stroke>): Boolean {
        if (hits.isEmpty()) return false
        val removed = ArrayList<IndexedValue<Stroke>>(hits.size)
        strokes.forEachIndexed { index, stroke ->
            if (stroke in hits) removed.add(IndexedValue(index, stroke))
        }
        if (removed.isEmpty()) return false
        commit(Erase(removed))
        return true
    }

    private inline fun change(apply: () -> Unit) {
        check(revision < Long.MAX_VALUE) { "Document revisions exhausted" }
        apply()
        revision++
    }

    private fun commit(edit: Edit) = change {
        if (canRedo) history.subList(cursor, history.size).clear()
        history.add(edit)
        edit.redo(strokes)
        cursor++
    }

    fun undo() {
        if (canUndo) change {
            cursor--
            history[cursor].undo(strokes)
        }
    }

    fun redo() {
        if (canRedo) change {
            history[cursor].redo(strokes)
            cursor++
        }
    }

    private interface Edit {
        fun undo(strokes: MutableList<Stroke>)
        fun redo(strokes: MutableList<Stroke>)
    }

    private class Add(val stroke: Stroke) : Edit {
        override fun undo(strokes: MutableList<Stroke>) { strokes.removeAt(strokes.lastIndex) }
        override fun redo(strokes: MutableList<Stroke>) { strokes.add(stroke) }
    }

    private class Erase(val removed: List<IndexedValue<Stroke>>) : Edit {
        override fun undo(strokes: MutableList<Stroke>) {
            for ((index, stroke) in removed) strokes.add(index, stroke)
        }

        override fun redo(strokes: MutableList<Stroke>) {
            // Removing back to front keeps each remaining index valid.
            for (i in removed.lastIndex downTo 0) strokes.removeAt(removed[i].index)
        }
    }
}
