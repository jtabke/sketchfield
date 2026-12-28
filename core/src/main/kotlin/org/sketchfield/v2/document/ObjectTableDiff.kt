package org.sketchfield.v2.document

/**
 * Pure-Kotlin incremental persistence diff planner for [SceneDocument.objects].
 * Compares the previously persisted `(zOrder, CanvasObject)` table against the next snapshot
 * using immutable object identity (`===`) so unchanged strokes/fills skip BLOB re-encoding.
 */
object ObjectTableDiff {
    data class Entry(val zOrder: Int, val ref: CanvasObject)

    data class Plan(
        val upserts: List<Entry>,
        val reorders: List<Pair<Long, Int>>,
        val deletes: List<Long>,
        val nextTracked: HashMap<Long, Entry>,
    )

    fun track(objects: List<CanvasObject>): HashMap<Long, Entry> =
        HashMap<Long, Entry>(objects.size * 2).apply {
            objects.forEachIndexed { idx, obj -> put(obj.id, Entry(idx, obj)) }
        }

    fun compute(prev: Map<Long, Entry>, next: List<CanvasObject>): Plan {
        val upserts = ArrayList<Entry>()
        val reorders = ArrayList<Pair<Long, Int>>()
        val deletes = ArrayList<Long>()
        val nextTracked = HashMap<Long, Entry>(next.size * 2)

        next.forEachIndexed { idx, obj ->
            val entry = Entry(idx, obj)
            nextTracked[obj.id] = entry
            val old = prev[obj.id]
            when {
                old != null && old.ref === obj && old.zOrder == idx -> Unit
                old != null && old.ref === obj -> reorders.add(obj.id to idx)
                else -> upserts.add(entry)
            }
        }
        for (oldId in prev.keys) {
            if (oldId !in nextTracked) deletes.add(oldId)
        }
        return Plan(upserts, reorders, deletes, nextTracked)
    }
}
