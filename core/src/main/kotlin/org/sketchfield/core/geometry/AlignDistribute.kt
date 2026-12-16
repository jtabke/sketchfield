package org.sketchfield.core.geometry

import org.sketchfield.core.document.Stroke
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.ink.InkBounds

enum class AlignOp {
    LEFT, CENTER_X, RIGHT,
    TOP, CENTER_Y, BOTTOM,
    DISTRIBUTE_H, DISTRIBUTE_V,
}

/**
 * Pure-Kotlin Align & Distribute engine for selected strokes and stroke groups.
 * Strokes sharing a positive groupId move together as a single rigid object.
 */
object AlignDistribute {

    private data class Unit(val strokes: List<Stroke>, val bounds: InkBounds) {
        val width get() = bounds.right - bounds.left
        val height get() = bounds.bottom - bounds.top
        val centerX get() = (bounds.left + bounds.right) * 0.5
        val centerY get() = (bounds.top + bounds.bottom) * 0.5
    }

    /** Compute per-stroke (dx, dy) deltas for [op] over [selectedIds] on the active layer. */
    fun computeShifts(doc: StrokeDocument, selectedIds: Set<Long>, op: AlignOp): Map<Long, Pair<Double, Double>> {
        val activeLayer = doc.activeLayerId
        val selected = ArrayList<Stroke>()
        for (i in 0 until doc.strokeCount) {
            val s = doc[i]
            if (s.layerId == activeLayer && s.id in selectedIds) selected.add(s)
        }
        val units = buildUnits(selected)
        val minRequired = if (op == AlignOp.DISTRIBUTE_H || op == AlignOp.DISTRIBUTE_V) 3 else 2
        if (units.size < minRequired) return emptyMap()

        val shifts = LinkedHashMap<Long, Pair<Double, Double>>(selected.size)
        fun emit(u: Unit, dx: Double, dy: Double) {
            if (kotlin.math.abs(dx) < 1e-6 && kotlin.math.abs(dy) < 1e-6) return
            for (s in u.strokes) shifts[s.id] = dx to dy
        }

        when (op) {
            AlignOp.LEFT -> {
                val target = units.minOf { it.bounds.left }
                for (u in units) emit(u, target - u.bounds.left, 0.0)
            }
            AlignOp.RIGHT -> {
                val target = units.maxOf { it.bounds.right }
                for (u in units) emit(u, target - u.bounds.right, 0.0)
            }
            AlignOp.CENTER_X -> {
                val minL = units.minOf { it.bounds.left }
                val maxR = units.maxOf { it.bounds.right }
                val target = (minL + maxR) * 0.5
                for (u in units) emit(u, target - u.centerX, 0.0)
            }
            AlignOp.TOP -> {
                val target = units.minOf { it.bounds.top }
                for (u in units) emit(u, 0.0, target - u.bounds.top)
            }
            AlignOp.BOTTOM -> {
                val target = units.maxOf { it.bounds.bottom }
                for (u in units) emit(u, 0.0, target - u.bounds.bottom)
            }
            AlignOp.CENTER_Y -> {
                val minT = units.minOf { it.bounds.top }
                val maxB = units.maxOf { it.bounds.bottom }
                val target = (minT + maxB) * 0.5
                for (u in units) emit(u, 0.0, target - u.centerY)
            }
            AlignOp.DISTRIBUTE_H -> {
                val sorted = units.sortedBy { it.centerX }
                val totalSpan = sorted.last().bounds.right - sorted.first().bounds.left
                val sumWidths = sorted.sumOf { it.width }
                val gap = (totalSpan - sumWidths) / (sorted.size - 1)
                var cursor = sorted.first().bounds.right + gap
                for (i in 1 until sorted.lastIndex) {
                    val u = sorted[i]
                    emit(u, cursor - u.bounds.left, 0.0)
                    cursor += u.width + gap
                }
            }
            AlignOp.DISTRIBUTE_V -> {
                val sorted = units.sortedBy { it.centerY }
                val totalSpan = sorted.last().bounds.bottom - sorted.first().bounds.top
                val sumHeights = sorted.sumOf { it.height }
                val gap = (totalSpan - sumHeights) / (sorted.size - 1)
                var cursor = sorted.first().bounds.bottom + gap
                for (i in 1 until sorted.lastIndex) {
                    val u = sorted[i]
                    emit(u, 0.0, cursor - u.bounds.top)
                    cursor += u.height + gap
                }
            }
        }
        return shifts
    }

    fun apply(doc: StrokeDocument, selectedIds: Set<Long>, op: AlignOp): Boolean {
        val shifts = computeShifts(doc, selectedIds, op)
        if (shifts.isEmpty()) return false
        return doc.translateStrokesById(shifts)
    }

    /** Count distinct alignable units (groups count as 1 unit). */
    fun unitCount(doc: StrokeDocument, selectedIds: Set<Long>): Int {
        val activeLayer = doc.activeLayerId
        val selected = (0 until doc.strokeCount).map { doc[it] }.filter { it.layerId == activeLayer && it.id in selectedIds }
        return buildUnits(selected).size
    }

    private fun buildUnits(strokes: List<Stroke>): List<Unit> {
        val grouped = LinkedHashMap<Long, MutableList<Stroke>>()
        val units = ArrayList<Unit>()
        for (s in strokes) {
            if (s.groupId > 0L) {
                grouped.getOrPut(s.groupId) { ArrayList() }.add(s)
            } else {
                units.add(Unit(listOf(s), s.inkBounds))
            }
        }
        for ((_, list) in grouped) {
            var b = list[0].inkBounds
            for (i in 1 until list.size) b = b.union(list[i].inkBounds)
            units.add(Unit(list, b))
        }
        return units
    }
}
