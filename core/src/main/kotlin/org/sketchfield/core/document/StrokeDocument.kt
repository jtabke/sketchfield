package org.sketchfield.core.document

import org.sketchfield.core.ink.StrokeSample
import java.util.Collections

/** Stable identity within one document. Only the list needs a snapshot: its samples are values. */
class Stroke internal constructor(val id: Long, input: List<StrokeSample>) {
    val samples: List<StrokeSample> = Collections.unmodifiableList(ArrayList(input))
}

/** Add-only edits: the visible prefix is painter order; the suffix is the redo branch. */
class StrokeDocument {
    private val history = ArrayList<Stroke>()
    private var nextId = 1L
    var strokeCount = 0
        private set

    val canUndo: Boolean get() = strokeCount > 0
    val canRedo: Boolean get() = strokeCount < history.size

    operator fun get(index: Int): Stroke {
        if (index !in 0 until strokeCount) throw IndexOutOfBoundsException("No visible stroke at $index")
        return history[index]
    }

    /** Commit once at lift. The caller can immediately clear and reuse its input buffer. */
    fun addStroke(samples: List<StrokeSample>): Stroke {
        require(samples.isNotEmpty()) { "An empty gesture is not a stroke" }
        val stroke = Stroke(nextId++, samples)
        if (canRedo) history.subList(strokeCount, history.size).clear()
        history.add(stroke)
        strokeCount++
        return stroke
    }

    fun undo() {
        if (canUndo) strokeCount--
    }

    fun redo() {
        if (canRedo) strokeCount++
    }
}
