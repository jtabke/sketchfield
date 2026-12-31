package org.sketchfield.v2.document

import kotlin.math.floor

/**
 * Pure-Kotlin sparse uniform spatial hash grid for fast viewport culling, eraser sweeps,
 * and lasso hit-testing on dense infinite canvases (2,000–10,000+ strokes).
 *
 * - Small documents (<= [LINEAR_THRESHOLD]) bypass hashing with a direct linear scan.
 * - Oversized objects spanning > [MAX_CELLS_PER_OBJECT] cells live in a small fallback list
 *   so giant strokes never bloat the hash table.
 * - Queries deduplicate via an O(1) generation-stamped IntArray (zero boxed HashSet allocations)
 *   and return matches in exact ascending z-order.
 */
class SpatialIndex(
    private val cellSize: Double = DEFAULT_CELL_SIZE,
) {
    private val cells = HashMap<Long, ArrayList<Int>>(256)
    private val oversized = ArrayList<Int>(16)
    private var indexedRevision: Long = Long.MIN_VALUE
    private var indexedCount: Int = 0
    private var seenStamp = IntArray(0)
    private var matchScratch = IntArray(64)
    private var queryGen: Int = 0

    fun invalidate() {
        indexedRevision = Long.MIN_VALUE
        indexedCount = 0
        cells.clear()
        oversized.clear()
    }

    /** Preserve a warm spatial index across non-geometry edits (layer metadata, recolor). */
    fun advanceRevision(previousRevision: Long, newRevision: Long) {
        if (indexedRevision == previousRevision) {
            indexedRevision = newRevision
        }
    }

    /** Fast O(1) incremental append when objects are added at the tail of an already-warm index. */
    fun onAppended(previousRevision: Long, newRevision: Long, objects: List<CanvasObject>, addedCount: Int) {
        if (indexedRevision != previousRevision) return
        val start = objects.size - addedCount
        if (start != indexedCount || start < 0) {
            invalidate()
            return
        }
        for (i in start until objects.size) {
            insertIndex(i, objects[i].bounds)
        }
        indexedCount = objects.size
        indexedRevision = newRevision
    }

    /** Fast O(k) incremental tail removal when objects are popped from the end of a warm index. */
    fun onTailPopped(removed: List<CanvasObject>, newObjectCount: Int) {
        if (indexedRevision == Long.MIN_VALUE) return
        if (newObjectCount < 0 || newObjectCount + removed.size != indexedCount) {
            invalidate()
            return
        }
        if (newObjectCount <= LINEAR_THRESHOLD) {
            invalidate()
            return
        }
        for (k in removed.lastIndex downTo 0) {
            removeIndex(newObjectCount + k, removed[k].bounds)
        }
        indexedCount = newObjectCount
    }

    /** Revision-checked O(k) incremental tail removal for [SceneDocument] undo of tail strokes. */
    fun onTailPopped(
        previousRevision: Long,
        newRevision: Long,
        removed: List<CanvasObject>,
        newObjectCount: Int,
    ) {
        if (indexedRevision != previousRevision) return
        onTailPopped(removed, newObjectCount)
        if (indexedRevision == previousRevision) {
            indexedRevision = newRevision
        }
    }

    fun ensureBuilt(revision: Long, objects: List<CanvasObject>) {
        if (indexedRevision == revision && indexedCount == objects.size) return
        cells.clear()
        oversized.clear()
        indexedRevision = revision
        indexedCount = objects.size
        if (objects.size <= LINEAR_THRESHOLD) return
        for (i in objects.indices) {
            insertIndex(i, objects[i].bounds)
        }
    }

    /** Return all objects whose bounds intersect [area], preserving exact ascending z-order. */
    fun query(revision: Long, objects: List<CanvasObject>, area: WorldBounds): List<CanvasObject> {
        val n = objects.size
        if (n == 0) return emptyList()
        if (n <= LINEAR_THRESHOLD) {
            val out = ArrayList<CanvasObject>(minOf(n, 32))
            for (i in 0 until n) {
                val obj = objects[i]
                if (obj.bounds.intersects(area)) out.add(obj)
            }
            return out
        }

        ensureBuilt(revision, objects)

        val cx0 = cellCoord(area.left)
        val cx1 = cellCoord(area.right)
        val cy0 = cellCoord(area.top)
        val cy1 = cellCoord(area.bottom)
        val spanX = (cx1 - cx0 + 1L)
        val spanY = (cy1 - cy0 + 1L)
        if (spanX <= 0L || spanY <= 0L || spanX > MAX_QUERY_CELLS || spanY > MAX_QUERY_CELLS ||
            spanX * spanY > MAX_QUERY_CELLS
        ) {
            // Zoomed very far out: direct linear scan beats probing hundreds of hash buckets.
            val out = ArrayList<CanvasObject>(minOf(n, 128))
            for (i in 0 until n) {
                val obj = objects[i]
                if (obj.bounds.intersects(area)) out.add(obj)
            }
            return out
        }

        if (seenStamp.size < n) seenStamp = IntArray(maxOf(n, seenStamp.size * 2))
        var gen = ++queryGen
        if (gen == 0) {
            seenStamp.fill(0)
            gen = 1
            queryGen = 1
        }

        var matchCount = 0
        var matches = matchScratch
        fun visit(idx: Int) {
            if (idx < 0 || idx >= n || seenStamp[idx] == gen) return
            seenStamp[idx] = gen
            if (objects[idx].bounds.intersects(area)) {
                if (matchCount >= matches.size) {
                    matches = matches.copyOf(matches.size * 2)
                    matchScratch = matches
                }
                matches[matchCount++] = idx
            }
        }

        for (k in 0 until oversized.size) visit(oversized[k])
        for (cy in cy0..cy1) {
            for (cx in cx0..cx1) {
                val bucket = cells[packKey(cx, cy)] ?: continue
                for (k in 0 until bucket.size) visit(bucket[k])
            }
        }

        if (matchCount == 0) return emptyList()
        if (matchCount > 1) matches.sort(0, matchCount)
        val out = ArrayList<CanvasObject>(matchCount)
        for (i in 0 until matchCount) out.add(objects[matches[i]])
        return out
    }

    private fun insertIndex(idx: Int, b: WorldBounds) {
        val cx0 = cellCoord(b.left)
        val cx1 = cellCoord(b.right)
        val cy0 = cellCoord(b.top)
        val cy1 = cellCoord(b.bottom)
        val spanX = cx1 - cx0 + 1L
        val spanY = cy1 - cy0 + 1L
        if (spanX <= 0L || spanY <= 0L || spanX > MAX_CELLS_PER_OBJECT || spanY > MAX_CELLS_PER_OBJECT ||
            spanX * spanY > MAX_CELLS_PER_OBJECT
        ) {
            oversized.add(idx)
            return
        }
        for (cy in cy0..cy1) {
            for (cx in cx0..cx1) {
                val key = packKey(cx, cy)
                val bucket = cells[key] ?: ArrayList<Int>(8).also { cells[key] = it }
                bucket.add(idx)
            }
        }
    }

    private fun removeIndex(idx: Int, b: WorldBounds) {
        val cx0 = cellCoord(b.left)
        val cx1 = cellCoord(b.right)
        val cy0 = cellCoord(b.top)
        val cy1 = cellCoord(b.bottom)
        val spanX = cx1 - cx0 + 1L
        val spanY = cy1 - cy0 + 1L
        if (spanX <= 0L || spanY <= 0L || spanX > MAX_CELLS_PER_OBJECT || spanY > MAX_CELLS_PER_OBJECT ||
            spanX * spanY > MAX_CELLS_PER_OBJECT
        ) {
            removeFromEnd(oversized, idx)
            return
        }
        for (cy in cy0..cy1) {
            for (cx in cx0..cx1) {
                val key = packKey(cx, cy)
                val bucket = cells[key] ?: continue
                removeFromEnd(bucket, idx)
                if (bucket.isEmpty()) cells.remove(key)
            }
        }
    }

    private fun removeFromEnd(list: ArrayList<Int>, value: Int) {
        for (i in list.lastIndex downTo 0) {
            if (list[i] == value) {
                list.removeAt(i)
                return
            }
        }
    }

    private fun cellCoord(v: Double): Int =
        floor(v / cellSize).toLong().coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()

    private fun packKey(cx: Int, cy: Int): Long =
        (cx.toLong() shl 32) or (cy.toLong() and 0xFFFF_FFFFL)

    companion object {
        const val DEFAULT_CELL_SIZE = 256.0
        const val LINEAR_THRESHOLD = 64
        const val MAX_CELLS_PER_OBJECT = 64L
        const val MAX_QUERY_CELLS = 512L
    }
}
