package org.sketchfield.core.document

import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.ink.InkBounds
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.core.ink.InkColor
import org.sketchfield.core.ink.StrokeSample
import java.util.Collections

/** Stable identity within one document. Only the list needs a snapshot: its samples are values. */
class Stroke(val id: Long, input: List<StrokeSample>, val size: PenSize = PenSize.MEDIUM,
    contourBreaks: Set<Int> = emptySet(), val style: InkStyle = InkStyle.PEN,
    val color: InkColor = InkColor.BLACK) {
    val samples: List<StrokeSample> = Collections.unmodifiableList(ArrayList(input))
    val breaks: Set<Int> = if (contourBreaks.isEmpty()) emptySet()
        else Collections.unmodifiableSet(LinkedHashSet(contourBreaks.sorted()))
    init { require(breaks.all { it in 1 until samples.size }) }
    val inkBounds = BasicPen.bounds(samples, size, style)
}

/** A stable painter-order key, not the current list index and not the stroke ID. */
data class PlacedStroke(val order: Long, val stroke: Stroke)

/** One completed revision. Undo and Redo describe the effect actually applied, not its history entry. */
class StrokeDelta internal constructor(
    val base: Long, val revision: Long, val nextId: Long,
    val inserts: Boolean, touched: List<PlacedStroke>, removed: List<PlacedStroke> = emptyList(),
) {
    val touched: List<PlacedStroke> = Collections.unmodifiableList(ArrayList(touched))
    val removed: List<PlacedStroke> = if (removed.isEmpty()) emptyList()
        else Collections.unmodifiableList(ArrayList(removed))
}

/** Committed strokes are in painter order. History keeps edit deltas, never copies of the samples. */
class StrokeDocument() {
    private val strokes = ArrayList<Stroke>()
    private val spatial = StrokeIndex()
    var lastEditBounds: InkBounds? = null
        private set
    private val history = ArrayList<Edit>()
    private var cursor = 0 // Next edit to redo.
    private var nextId = 1L
    private var order: MutableMap<Stroke, Long>? = null // Only an ordered store needs persistent keys.
    private var recording: Recording? = null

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
        restored.forEachIndexed { i, stroke -> insert(i, stroke, i.toLong()) }
    }

    companion object {
        /** Recover keys from the ordered store. Gaps from removed strokes are significant. */
        fun restoreOrdered(revision: Long, nextId: Long, rows: List<PlacedStroke>): StrokeDocument {
            val doc = StrokeDocument(revision, nextId, rows.map { it.stroke })
            var previous = -1L
            doc.order = rows.associateTo(HashMap()) { row ->
                require(row.order > previous && row.order < revision) { "Invalid painter order" }
                previous = row.order
                row.stroke to row.order
            }
            rows.forEach { doc.spatial.restoreKey(it.stroke, it.order) }
            return doc
        }
    }

    private class Recording(val admit: (StrokeDelta) -> Boolean, val applied: (StrokeDelta) -> Unit)
    private class Refused : RuntimeException()

    /** Run an owner action on an ordered document. Ask before mutation; report only applied deltas.
     * A refusal ends the action without changing that edit's ink, cursor, branch, or allocator.
     * Callbacks must not edit the document. A canceled gesture or no-op never calls either. */
    fun recordEdits(
        admit: (StrokeDelta) -> Boolean,
        applied: (StrokeDelta) -> Unit,
        action: (StrokeDocument) -> Unit,
    ): Boolean {
        check(order != null && recording == null)
        recording = Recording(admit, applied)
        return try {
            action(this)
            true
        } catch (_: Refused) {
            false
        } finally {
            recording = null
        }
    }

    val strokeCount: Int get() = strokes.size
    val canUndo: Boolean get() = cursor > 0
    val canRedo: Boolean get() = cursor < history.size

    operator fun get(index: Int): Stroke = strokes[index]

    /** Exact bounds candidates in painter order. Geometry hit tests still belong to the caller. */
    fun strokesIn(left: Double, top: Double, right: Double, bottom: Double): List<Stroke> =
        spatial.query(left, top, right, bottom)
            ?: strokes.filter { it.inkBounds.intersects(left, top, right, bottom) }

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
    fun addStroke(samples: List<StrokeSample>, size: PenSize = PenSize.MEDIUM,
        style: InkStyle = InkStyle.PEN, color: InkColor = InkColor.BLACK): Stroke {
        require(samples.isNotEmpty()) { "An empty gesture is not a stroke" }
        check(nextId < Long.MAX_VALUE) { "Stroke IDs exhausted" }
        val stroke = Stroke(nextId, samples, size, style = style, color = color)
        // Seed keys are below the seed revision. A newly appended mark uses its *base* revision.
        commit(Add(stroke, revision), nextId + 1)
        return stroke
    }

    /** One persisted add; session Undo steps back through the original ink, then removes it. */
    fun addRecognizedStroke(original: List<StrokeSample>, fitted: List<StrokeSample>, size: PenSize = PenSize.MEDIUM,
        style: InkStyle = InkStyle.PEN, color: InkColor = InkColor.BLACK) {
        require(original.isNotEmpty() && fitted.isNotEmpty())
        check(nextId < Long.MAX_VALUE)
        val raw = Stroke(nextId, original, size, style = style, color = color)
        val shape = Stroke(nextId, fitted, size, style = style, color = color)
        val key = revision
        change(Add(shape, key), true, nextId + 1) {
            if (canRedo) history.subList(cursor, history.size).clear()
            history.add(Add(raw, key))
            history.add(Substitute(raw, shape, key))
            cursor += 2
        }
    }

    internal fun erase(hits: Set<Stroke>): Boolean {
        if (hits.isEmpty()) return false
        val removed = ArrayList<Removed>(hits.size)
        for (stroke in hits) {
            val key = spatial.keyOrNull(stroke) ?: continue
            val index = strokes.binarySearchBy(key, selector = spatial::key)
            check(index >= 0 && strokes[index] === stroke)
            removed.add(Removed(index, stroke, key))
        }
        removed.sortBy { it.index }
        if (removed.isEmpty()) return false
        commit(Erase(removed))
        return true
    }

    internal fun clip(replacements: Map<Stroke, Stroke?>): Boolean {
        if (replacements.isEmpty()) return false
        val changes = replacements.mapNotNull { (original, clipped) ->
            val key = spatial.keyOrNull(original) ?: return@mapNotNull null
            val index = strokes.binarySearchBy(key, selector = spatial::key)
            check(index >= 0 && strokes[index] === original && (clipped == null || clipped.id == original.id))
            CutRow(index, PlacedStroke(key, original), clipped?.let { PlacedStroke(key, it) })
        }.sortedBy { it.index }
        if (changes.isEmpty()) return false
        commit(Cut(changes))
        return true
    }

    private inline fun change(edit: Edit, inserts: Boolean, allocated: Long = nextId, advanceHistory: () -> Unit) {
        check(revision < Long.MAX_VALUE) { "Document revisions exhausted" }
        val recorder = recording
        val touched = edit.touched(inserts)
        val replaced = edit.replaced(inserts)
        val delta = recorder?.let {
            StrokeDelta(revision, revision + 1, allocated, edit.writesRows(inserts), touched, replaced)
        }
        if (delta != null && !recorder.admit(delta)) throw Refused()
        edit.apply(this, inserts)
        var damage = (touched.firstOrNull() ?: replaced.first()).stroke.inkBounds
        for (i in 1 until touched.size) damage = damage.union(touched[i].stroke.inkBounds)
        for (i in (if (touched.isEmpty()) 1 else 0) until replaced.size) damage = damage.union(replaced[i].stroke.inkBounds)
        lastEditBounds = damage
        advanceHistory()
        nextId = allocated
        revision++
        if (delta != null) recorder.applied(delta)
    }

    private fun commit(edit: Edit, allocated: Long = nextId) = change(edit, edit.forwardInserts, allocated) {
        if (canRedo) history.subList(cursor, history.size).clear()
        history.add(edit)
        cursor++
    }

    fun undo() {
        if (canUndo) {
            val edit = history[cursor - 1]
            change(edit, !edit.forwardInserts) { cursor-- }
        }
    }

    fun redo() {
        if (canRedo) {
            val edit = history[cursor]
            change(edit, edit.forwardInserts) { cursor++ }
        }
    }

    private fun insert(index: Int, stroke: Stroke, key: Long) {
        strokes.add(index, stroke)
        spatial.add(stroke, key)
        order?.set(stroke, key)
    }

    private fun remove(index: Int) {
        val stroke = strokes.removeAt(index)
        spatial.remove(stroke)
        order?.remove(stroke)
    }

    private interface Edit {
        val forwardInserts: Boolean
        fun apply(document: StrokeDocument, inserts: Boolean)
        fun touched(inserts: Boolean): List<PlacedStroke>
        fun replaced(inserts: Boolean): List<PlacedStroke> = emptyList()
        fun writesRows(inserts: Boolean): Boolean = inserts
    }

    private class Add(val stroke: Stroke, val order: Long) : Edit {
        override val forwardInserts get() = true
        override fun apply(document: StrokeDocument, inserts: Boolean) {
            val size = document.strokeCount
            if (inserts) document.insert(size, stroke, order) else document.remove(size - 1)
        }

        override fun touched(inserts: Boolean) = listOf(PlacedStroke(order, stroke))
    }

    private class Substitute(val raw: Stroke, val shape: Stroke, val order: Long) : Edit {
        override val forwardInserts get() = true
        override fun apply(document: StrokeDocument, inserts: Boolean) {
            val last = document.strokeCount - 1
            check(document[last] === if (inserts) raw else shape)
            document.remove(last)
            document.insert(last, if (inserts) shape else raw, order)
        }

        override fun touched(inserts: Boolean) = listOf(PlacedStroke(order, if (inserts) shape else raw))
        override fun replaced(inserts: Boolean) = touched(!inserts)
        override fun writesRows(inserts: Boolean) = true
    }

    private data class CutRow(val index: Int, val original: PlacedStroke, val clipped: PlacedStroke?)

    private class Cut(val rows: List<CutRow>) : Edit {
        override val forwardInserts = true
        private val clippedIndices = IntArray(rows.size)
        init {
            var deleted = 0
            rows.forEachIndexed { i, row ->
                clippedIndices[i] = row.index - deleted
                if (row.clipped == null) deleted++
            }
        }

        override fun apply(document: StrokeDocument, inserts: Boolean) {
            for (i in rows.indices.reversed()) {
                if (inserts) document.remove(rows[i].index)
                else if (rows[i].clipped != null) document.remove(clippedIndices[i])
            }
            rows.forEachIndexed { i, row ->
                val target = if (inserts) row.clipped else row.original
                if (target != null) document.insert(if (inserts) clippedIndices[i] else row.index, target.stroke, target.order)
            }
        }

        override fun touched(inserts: Boolean) = if (inserts) rows.mapNotNull { it.clipped } else rows.map { it.original }
        override fun replaced(inserts: Boolean) = touched(!inserts)
        override fun writesRows(inserts: Boolean) = true
    }

    // The index is for in-memory reversal; the key belongs to the store, even after other erases.
    private data class Removed(val index: Int, val stroke: Stroke, val order: Long)

    private class Erase(val removed: List<Removed>) : Edit {
        override val forwardInserts get() = false
        override fun apply(document: StrokeDocument, inserts: Boolean) {
            if (inserts) {
                for ((index, stroke, order) in removed) document.insert(index, stroke, order)
            } else {
                // Removing back to front keeps each remaining index valid.
                for (i in removed.lastIndex downTo 0) document.remove(removed[i].index)
            }
        }

        override fun touched(inserts: Boolean) = removed.map { PlacedStroke(it.order, it.stroke) }
    }
}
