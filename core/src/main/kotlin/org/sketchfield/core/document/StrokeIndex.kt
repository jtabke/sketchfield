package org.sketchfield.core.document

import kotlin.math.floor

/** Two-level world-space grid with primitive packed cell keys. Giant strokes/queries fall back cleanly. */
internal class StrokeIndex {
    private val order = HashMap<Stroke, Long>()
    private val wide = HashSet<Stroke>()
    private val fine = LongCellMap()
    private val coarse = LongCellMap()
    private val scratch = HashSet<Stroke>()

    fun key(stroke: Stroke): Long = order.getValue(stroke)
    fun keyOrNull(stroke: Stroke): Long? = order[stroke]
    fun restoreKey(stroke: Stroke, key: Long) { order[stroke] = key }

    fun add(stroke: Stroke, key: Long) {
        order[stroke] = key
        val b = stroke.inkBounds
        if (visit(b.left, b.top, b.right, b.bottom, FINE_CELL, MAX_STROKE_CELLS) {
                fine.getOrPut(it).add(stroke)
            }) return
        if (visit(b.left, b.top, b.right, b.bottom, COARSE_CELL, MAX_STROKE_CELLS) {
                coarse.getOrPut(it).add(stroke)
            }) return
        wide.add(stroke)
    }

    fun remove(stroke: Stroke) {
        order.remove(stroke)
        if (wide.remove(stroke)) return
        val b = stroke.inkBounds
        if (visit(b.left, b.top, b.right, b.bottom, FINE_CELL, MAX_STROKE_CELLS) {
                fine.removeStroke(it, stroke)
            }) return
        visit(b.left, b.top, b.right, b.bottom, COARSE_CELL, MAX_STROKE_CELLS) {
            coarse.removeStroke(it, stroke)
        }
    }

    /** Null requests a linear traversal of the document's already ordered list. */
    fun query(left: Double, top: Double, right: Double, bottom: Double): List<Stroke>? {
        scratch.clear()
        val matches = scratch
        fun consider(stroke: Stroke) {
            if (stroke.inkBounds.intersects(left, top, right, bottom)) matches.add(stroke)
        }
        val fineOk = if (fine.isEmpty()) true else visit(left, top, right, bottom, FINE_CELL, MAX_FINE_QUERY_CELLS) {
            fine.get(it)?.forEach(::consider)
        }
        if (!fineOk) {
            matches.clear()
            return null
        }
        val coarseOk = if (coarse.isEmpty()) true else visit(left, top, right, bottom, COARSE_CELL, MAX_COARSE_QUERY_CELLS) {
            coarse.get(it)?.forEach(::consider)
        }
        if (!coarseOk) {
            matches.clear()
            return null
        }
        if (wide.isNotEmpty()) wide.forEach(::consider)
        if (matches.isEmpty()) return emptyList()
        val result = ArrayList<Stroke>(matches.size)
        result.addAll(matches)
        matches.clear()
        if (result.size > 1) result.sortWith(compareBy(::key))
        return result
    }

    private inline fun visit(
        left: Double, top: Double, right: Double, bottom: Double,
        cellSize: Double, maxCells: Int, action: (Long) -> Unit,
    ): Boolean {
        val x0 = floor(left / cellSize)
        val y0 = floor(top / cellSize)
        val x1 = floor(right / cellSize)
        val y1 = floor(bottom / cellSize)
        // Stay within signed 32-bit cell coordinates so (x, y) packs losslessly into one Long.
        if (x0 < MIN_COORD || y0 < MIN_COORD || x1 > MAX_COORD || y1 > MAX_COORD ||
            !(x1 >= x0 && y1 >= y0) || (x1 - x0 + 1) * (y1 - y0 + 1) > maxCells) return false
        val ix0 = x0.toInt(); val ix1 = x1.toInt()
        val iy0 = y0.toInt(); val iy1 = y1.toInt()
        for (y in iy0..iy1) {
            val low = y.toLong() and 0xFFFF_FFFFL
            for (x in ix0..ix1) action((x.toLong() shl 32) or low)
        }
        return true
    }

    /** Open-addressed primitive Long -> HashSet<Stroke> table: zero boxed-key allocations on lookup. */
    private class LongCellMap {
        private var keys = LongArray(16)
        private var values = arrayOfNulls<HashSet<Stroke>>(16)
        private var size = 0

        fun isEmpty(): Boolean = size == 0

        fun get(key: Long): HashSet<Stroke>? {
            if (size == 0) return null
            val mask = keys.size - 1
            var slot = mix(key) and mask
            while (true) {
                val entry = values[slot] ?: return null
                if (keys[slot] == key) return entry
                slot = (slot + 1) and mask
            }
        }

        fun getOrPut(key: Long): HashSet<Stroke> {
            if ((size + 1) * 4 >= keys.size * 3) rehash(keys.size * 2)
            val mask = keys.size - 1
            var slot = mix(key) and mask
            while (true) {
                val entry = values[slot]
                if (entry == null) {
                    val created = HashSet<Stroke>(4)
                    keys[slot] = key
                    values[slot] = created
                    size++
                    return created
                }
                if (keys[slot] == key) return entry
                slot = (slot + 1) and mask
            }
        }

        fun removeStroke(key: Long, stroke: Stroke) {
            if (size == 0) return
            val mask = keys.size - 1
            var slot = mix(key) and mask
            while (true) {
                val entry = values[slot] ?: return
                if (keys[slot] == key) {
                    entry.remove(stroke)
                    if (entry.isEmpty()) deleteSlot(slot)
                    return
                }
                slot = (slot + 1) and mask
            }
        }

        // Backward-shift deletion keeps probe chains short with no tombstones.
        private fun deleteSlot(removed: Int) {
            val mask = keys.size - 1
            var hole = removed
            var next = (hole + 1) and mask
            while (true) {
                val entry = values[next]
                if (entry == null) {
                    values[hole] = null
                    size--
                    return
                }
                val ideal = mix(keys[next]) and mask
                if (((next - ideal) and mask) >= ((next - hole) and mask)) {
                    keys[hole] = keys[next]
                    values[hole] = entry
                    hole = next
                }
                next = (next + 1) and mask
            }
        }

        private fun rehash(capacity: Int) {
            val oldKeys = keys
            val oldValues = values
            keys = LongArray(capacity)
            values = arrayOfNulls(capacity)
            val mask = capacity - 1
            for (i in oldValues.indices) {
                val entry = oldValues[i] ?: continue
                val k = oldKeys[i]
                var slot = mix(k) and mask
                while (values[slot] != null) slot = (slot + 1) and mask
                keys[slot] = k
                values[slot] = entry
            }
        }

        private fun mix(key: Long): Int {
            var h = key xor (key ushr 33)
            h *= -0xae502812aa7333L
            h = h xor (h ushr 33)
            return h.toInt()
        }
    }

    private companion object {
        const val FINE_CELL = 256.0
        const val COARSE_CELL = 2048.0
        const val MAX_STROKE_CELLS = 64
        const val MAX_FINE_QUERY_CELLS = 1024
        const val MAX_COARSE_QUERY_CELLS = 256
        const val MIN_COORD = Int.MIN_VALUE.toDouble()
        const val MAX_COORD = Int.MAX_VALUE.toDouble()
    }
}
