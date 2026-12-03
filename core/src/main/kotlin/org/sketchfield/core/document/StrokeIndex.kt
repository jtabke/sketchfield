package org.sketchfield.core.document

import org.sketchfield.core.ink.InkBounds
import kotlin.math.floor

/** Bounded world-space grid. Very long strokes and very wide queries retain an exact scan path. */
internal class StrokeIndex {
    private data class Cell(val x: Long, val y: Long)
    private val order = HashMap<Stroke, Long>()
    private val wide = HashSet<Stroke>()
    private val cells = HashMap<Cell, MutableSet<Stroke>>()

    fun key(stroke: Stroke): Long = order.getValue(stroke)
    fun keyOrNull(stroke: Stroke): Long? = order[stroke]
    fun restoreKey(stroke: Stroke, key: Long) { order[stroke] = key }

    fun add(stroke: Stroke, key: Long) {
        order[stroke] = key
        val b = stroke.inkBounds
        if (!visit(b.left, b.top, b.right, b.bottom, 64) { cells.getOrPut(it, ::HashSet).add(stroke) }) {
            wide.add(stroke)
        }
    }

    fun remove(stroke: Stroke) {
        order.remove(stroke)
        if (wide.remove(stroke)) return
        val b = stroke.inkBounds
        visit(b.left, b.top, b.right, b.bottom, 64) { cell ->
            val entries = cells.getValue(cell)
            entries.remove(stroke)
            if (entries.isEmpty()) cells.remove(cell)
        }
    }

    /** Null requests a linear traversal of the document's already ordered list. */
    fun query(left: Double, top: Double, right: Double, bottom: Double): List<Stroke>? {
        val matches = HashSet<Stroke>()
        fun consider(stroke: Stroke) {
            if (stroke.inkBounds.intersects(left, top, right, bottom)) matches.add(stroke)
        }
        if (!visit(left, top, right, bottom, 256) { cells[it]?.forEach(::consider) }) return null
        wide.forEach(::consider)
        return matches.sortedBy(::key)
    }

    private inline fun visit(left: Double, top: Double, right: Double, bottom: Double,
        maxCells: Int, action: (Cell) -> Unit): Boolean {
        val x0 = floor(left / 256.0)
        val y0 = floor(top / 256.0)
        val x1 = floor(right / 256.0)
        val y1 = floor(bottom / 256.0)
        // Stay in an exactly representable integer range and bound both dimensions before loops.
        if (x0 < -LIMIT || y0 < -LIMIT || x1 > LIMIT || y1 > LIMIT ||
            !(x1 >= x0 && y1 >= y0) || (x1 - x0 + 1) * (y1 - y0 + 1) > maxCells) return false
        for (y in y0.toLong()..y1.toLong()) for (x in x0.toLong()..x1.toLong()) action(Cell(x, y))
        return true
    }

    private companion object { const val LIMIT = 4_503_599_627_370_496.0 }
}
