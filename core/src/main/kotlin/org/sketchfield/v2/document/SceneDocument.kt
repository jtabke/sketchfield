package org.sketchfield.v2.document

import org.sketchfield.v2.ink.LineStyle
import org.sketchfield.v2.ink.PackedSamples
import org.sketchfield.v2.ink.PaletteColor
import org.sketchfield.v2.ink.ProductBrush
import org.sketchfield.v2.tools.PackedMask

/** Double-precision world-space bounding rectangle including painted stroke radius. */
data class WorldBounds(val left: Double, val top: Double, val right: Double, val bottom: Double) {
    init {
        require(left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite())
        require(left <= right && top <= bottom)
    }

    val width: Double get() = right - left
    val height: Double get() = bottom - top

    fun intersects(other: WorldBounds): Boolean =
        left <= other.right && right >= other.left && top <= other.bottom && bottom >= other.top

    fun intersects(l: Double, t: Double, r: Double, b: Double): Boolean =
        left <= r && right >= l && top <= b && bottom >= t

    fun union(other: WorldBounds): WorldBounds =
        WorldBounds(minOf(left, other.left), minOf(top, other.top), maxOf(right, other.right), maxOf(bottom, other.bottom))

    fun expand(pad: Double): WorldBounds =
        WorldBounds(left - pad, top - pad, right + pad, bottom + pad)

    companion object {
        fun ofPoints(samples: PackedSamples, radius: Double): WorldBounds {
            var l = samples.xs[0]; var r = l
            var t = samples.ys[0]; var b = t
            for (i in 1 until samples.size) {
                val x = samples.xs[i]; val y = samples.ys[i]
                if (x < l) l = x
                if (x > r) r = x
                if (y < t) t = y
                if (y > b) b = y
            }
            val pad = radius.coerceAtLeast(0.5)
            return WorldBounds(l - pad, t - pad, r + pad, b + pad)
        }
    }
}

/** One drawing layer with visibility, lock, and opacity [0.1..1.0]. */
data class Layer(
    val id: Long,
    val name: String,
    val visible: Boolean = true,
    val locked: Boolean = false,
    val opacity: Float = 1f,
) {
    companion object {
        const val LIMIT = 12
        const val MIN_OPACITY = 0.1f

        fun sanitizeName(raw: String): String? =
            raw.trim().takeIf { it.isNotEmpty() }?.take(32)
    }
}

/**
 * Unified Scene Graph object. Every stroke, image, and text label shares one ID space,
 * one layer membership, one Z-order, one spatial query, and one Undo/Redo pipeline.
 */
sealed interface CanvasObject {
    val id: Long
    val layerId: Long
    val bounds: WorldBounds

    fun withLayer(newLayerId: Long): CanvasObject
    fun withId(newId: Long): CanvasObject
    fun translated(dx: Double, dy: Double): CanvasObject
    fun transformed(dx: Double, dy: Double, pivotX: Double, pivotY: Double, scale: Double, angleRad: Double): CanvasObject
}

class StrokeObject(
    override val id: Long,
    override val layerId: Long,
    val brush: ProductBrush,
    val color: PaletteColor,
    val widthScale: Float,
    val samples: PackedSamples,
    val lineStyle: LineStyle = LineStyle.SOLID,
) : CanvasObject {
    override val bounds: WorldBounds = WorldBounds.ofPoints(samples, brush.maxRadius(widthScale))

    override fun withLayer(newLayerId: Long): StrokeObject =
        StrokeObject(id, newLayerId, brush, color, widthScale, samples, lineStyle)

    override fun withId(newId: Long): StrokeObject =
        StrokeObject(newId, layerId, brush, color, widthScale, samples, lineStyle)

    fun withColor(newColor: PaletteColor): StrokeObject =
        StrokeObject(id, layerId, brush, newColor, widthScale, samples, lineStyle)

    override fun translated(dx: Double, dy: Double): StrokeObject =
        StrokeObject(id, layerId, brush, color, widthScale, samples.translated(dx, dy), lineStyle)

    override fun transformed(dx: Double, dy: Double, pivotX: Double, pivotY: Double, scale: Double, angleRad: Double): StrokeObject =
        StrokeObject(
            id, layerId, brush, color, (widthScale * scale.toFloat()).coerceIn(0.25f, 6f),
            samples.transformed(dx, dy, pivotX, pivotY, scale, angleRad),
            lineStyle,
        )

    fun hitTest(wx: Double, wy: Double, tolerance: Double): Boolean {
        val pad = tolerance + brush.maxRadius(widthScale)
        if (wx < bounds.left - pad || wx > bounds.right + pad || wy < bounds.top - pad || wy > bounds.bottom + pad) {
            return false
        }
        return samples.distanceTo(wx, wy) <= tolerance + brush.widthAt(0.5f, widthScale) * 0.5
    }
}

data class TextObject(
    override val id: Long,
    override val layerId: Long,
    val x: Double,
    val y: Double,
    val fontSize: Float,
    val color: PaletteColor,
    val text: String,
) : CanvasObject {
    override val bounds: WorldBounds = run {
        val lines = text.split('\n')
        val maxCols = lines.maxOfOrNull { it.length }?.coerceAtLeast(1) ?: 1
        val w = maxCols * fontSize * 0.62
        val h = lines.size * fontSize * 1.35
        WorldBounds(x, y, x + w, y + h)
    }

    override fun withLayer(newLayerId: Long): TextObject = copy(layerId = newLayerId)
    override fun withId(newId: Long): TextObject = copy(id = newId)
    override fun translated(dx: Double, dy: Double): TextObject = copy(x = x + dx, y = y + dy)
    override fun transformed(dx: Double, dy: Double, pivotX: Double, pivotY: Double, scale: Double, angleRad: Double): TextObject {
        val c = kotlin.math.cos(angleRad); val s = kotlin.math.sin(angleRad)
        val rx = (x - pivotX) * scale; val ry = (y - pivotY) * scale
        return copy(
            x = pivotX + rx * c - ry * s + dx,
            y = pivotY + rx * s + ry * c + dy,
            fontSize = (fontSize * scale.toFloat()).coerceIn(8f, 160f),
        )
    }
}

class FillObject(
    override val id: Long,
    override val layerId: Long,
    /** Unrotated local box centered at the fill's center; equals [bounds] when [angleRad] is 0. */
    val localBounds: WorldBounds,
    val color: PaletteColor,
    val mask: PackedMask,
    val angleRad: Double = 0.0,
) : CanvasObject {
    override val bounds: WorldBounds = if (angleRad == 0.0) {
        localBounds
    } else {
        val cx = (localBounds.left + localBounds.right) * 0.5
        val cy = (localBounds.top + localBounds.bottom) * 0.5
        val hw = localBounds.width * 0.5
        val hh = localBounds.height * 0.5
        val ac = kotlin.math.abs(kotlin.math.cos(angleRad))
        val as_ = kotlin.math.abs(kotlin.math.sin(angleRad))
        val rhW = hw * ac + hh * as_
        val rhH = hw * as_ + hh * ac
        WorldBounds(cx - rhW, cy - rhH, cx + rhW, cy + rhH)
    }

    override fun withLayer(newLayerId: Long): FillObject =
        FillObject(id, newLayerId, localBounds, color, mask, angleRad)

    override fun withId(newId: Long): FillObject =
        FillObject(newId, layerId, localBounds, color, mask, angleRad)

    fun withColor(newColor: PaletteColor): FillObject =
        FillObject(id, layerId, localBounds, newColor, mask, angleRad)

    override fun translated(dx: Double, dy: Double): FillObject =
        FillObject(
            id, layerId,
            WorldBounds(localBounds.left + dx, localBounds.top + dy, localBounds.right + dx, localBounds.bottom + dy),
            color, mask, angleRad,
        )

    override fun transformed(dx: Double, dy: Double, pivotX: Double, pivotY: Double, scale: Double, angleRad: Double): FillObject {
        val cx = (localBounds.left + localBounds.right) * 0.5
        val cy = (localBounds.top + localBounds.bottom) * 0.5
        val c = kotlin.math.cos(angleRad); val s = kotlin.math.sin(angleRad)
        val rx = (cx - pivotX) * scale; val ry = (cy - pivotY) * scale
        val ncx = pivotX + rx * c - ry * s + dx
        val ncy = pivotY + rx * s + ry * c + dy
        val hw = localBounds.width * 0.5 * scale
        val hh = localBounds.height * 0.5 * scale
        return FillObject(
            id, layerId,
            WorldBounds(ncx - hw, ncy - hh, ncx + hw, ncy + hh),
            color, mask, this.angleRad + angleRad,
        )
    }

    fun hitTest(wx: Double, wy: Double): Boolean {
        val cx = (localBounds.left + localBounds.right) * 0.5
        val cy = (localBounds.top + localBounds.bottom) * 0.5
        val lx: Double
        val ly: Double
        if (angleRad == 0.0) {
            lx = wx; ly = wy
        } else {
            val c = kotlin.math.cos(-angleRad); val s = kotlin.math.sin(-angleRad)
            val dx = wx - cx; val dy = wy - cy
            lx = cx + dx * c - dy * s
            ly = cy + dx * s + dy * c
        }
        val w = localBounds.width; val h = localBounds.height
        if (w <= 1e-6 || h <= 1e-6) return false
        val u = (lx - localBounds.left) / w
        val v = (ly - localBounds.top) / h
        return mask.isOpaqueAt(u, v)
    }
}

/**
 * Editable scene document with unified CanvasObjects, Layers, and bounded Undo/Redo snapshots.
 * All mutations increment [revision] and publish [lastDamageBounds] for tight tile invalidation.
 */
class SceneDocument(
    initialLayers: List<Layer> = listOf(Layer(1L, "Layer 1")),
    initialObjects: List<CanvasObject> = emptyList(),
    initialRevision: Long = 0L,
    initialNextId: Long = 2L,
) {
    data class Snapshot(
        val revision: Long,
        val nextId: Long,
        val layers: List<Layer>,
        val activeLayerId: Long,
        val objects: List<CanvasObject>,
    ) {
        fun layerMap(): Map<Long, Layer> = layers.associateBy { it.id }

        fun visibleObjectsInOrder(): List<CanvasObject> {
            val byLayer = objects.groupBy { it.layerId }
            val result = ArrayList<CanvasObject>(objects.size)
            for (layer in layers) {
                if (!layer.visible) continue
                byLayer[layer.id]?.let(result::addAll)
            }
            return result
        }

        fun totalBounds(): WorldBounds? = computeTotalBounds(layers, objects)
    }

    private data class IndexedObject(val index: Int, val obj: CanvasObject)

    /** Reversible O(k) delta commands replacing full-list undo snapshots. */
    private sealed interface UndoDelta {
        val damage: WorldBounds?

        class RemoveTail(val count: Int, override val damage: WorldBounds?) : UndoDelta
        class AppendTail(val items: List<CanvasObject>, override val damage: WorldBounds?) : UndoDelta
        class ReplaceAtIndices(val entries: List<IndexedObject>, override val damage: WorldBounds?) : UndoDelta
        class RemoveRange(val startIndex: Int, val count: Int, override val damage: WorldBounds?) : UndoDelta
        class InsertAtIndices(val entries: List<IndexedObject>, override val damage: WorldBounds?) : UndoDelta
        class RemoveAtIndices(val indicesAsc: IntArray, override val damage: WorldBounds?) : UndoDelta
        class LayerStateOnly(
            val layers: List<Layer>,
            val activeLayerId: Long,
            override val damage: WorldBounds?,
        ) : UndoDelta
        class FullState(
            val layers: List<Layer>,
            val activeLayerId: Long,
            val objects: List<CanvasObject>,
            override val damage: WorldBounds?,
        ) : UndoDelta
    }

    var revision: Long = initialRevision
        private set
    var nextId: Long = maxOf(
        initialNextId,
        (initialLayers.maxOfOrNull { it.id } ?: 0L) + 1L,
        (initialObjects.maxOfOrNull { it.id } ?: 0L) + 1L,
    )
        private set

    private var layerList: List<Layer> = initialLayers.ifEmpty { listOf(Layer(1L, "Layer 1")) }
    private val mutableObjects = ArrayList<CanvasObject>(initialObjects)
    private var fillCount: Int = initialObjects.count { it is FillObject }
    private var cachedSnapshotObjects: List<CanvasObject>? = null
    private var cachedBoundsRevision: Long = Long.MIN_VALUE
    private var cachedBoundsValue: WorldBounds? = null
    private val spatialIndex = SpatialIndex()

    var activeLayerId: Long = layerList.last().id
        private set
    var lastDamageBounds: WorldBounds? = null
        private set

    private val undoStack = ArrayDeque<UndoDelta>()
    private val redoStack = ArrayDeque<UndoDelta>()

    enum class LayerEditStatus {
        EDITABLE_RAW_INK_ELIGIBLE,
        EDITABLE_GPU_ONLY,
        READ_ONLY_HIDDEN,
        READ_ONLY_LOCKED,
    }

    val layers: List<Layer> get() = layerList
    val objects: List<CanvasObject> get() = mutableObjects
    val hasFills: Boolean get() = fillCount > 0
    val activeLayer: Layer get() = layerList.firstOrNull { it.id == activeLayerId } ?: layerList.last()
    val activeLayerEditStatus: LayerEditStatus
        get() {
            val layer = activeLayer
            if (!layer.visible) return LayerEditStatus.READ_ONLY_HIDDEN
            if (layer.locked) return LayerEditStatus.READ_ONLY_LOCKED
            val topVisible = layerList.lastOrNull { it.visible }
            return if (topVisible?.id == layer.id && layer.opacity >= 0.999f) {
                LayerEditStatus.EDITABLE_RAW_INK_ELIGIBLE
            } else {
                LayerEditStatus.EDITABLE_GPU_ONLY
            }
        }
    val canEditActive: Boolean
        get() = activeLayerEditStatus == LayerEditStatus.EDITABLE_RAW_INK_ELIGIBLE ||
            activeLayerEditStatus == LayerEditStatus.EDITABLE_GPU_ONLY
    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()
    val topLayerIsActiveOpaque: Boolean
        get() = activeLayerEditStatus == LayerEditStatus.EDITABLE_RAW_INK_ELIGIBLE

    /** Immutable snapshot safe to hand to background threads (fill worker, SQLite autosave, thumbnails). */
    fun snapshot(): Snapshot {
        val snapObjs = cachedSnapshotObjects ?: ArrayList(mutableObjects).also { cachedSnapshotObjects = it }
        return Snapshot(revision, nextId, layerList, activeLayerId, snapObjs)
    }

    /** Fast spatial query returning all objects whose bounds intersect [area] in ascending z-order. */
    fun queryBounds(area: WorldBounds): List<CanvasObject> =
        spatialIndex.query(revision, mutableObjects, area)

    /** Cached visible scene bounds per [revision], computed without allocating a Snapshot or groupBy map. */
    fun cachedTotalBounds(): WorldBounds? {
        if (cachedBoundsRevision == revision) return cachedBoundsValue
        val computed = computeTotalBounds(layerList, mutableObjects)
        cachedBoundsValue = computed
        cachedBoundsRevision = revision
        return computed
    }

    fun selectLayer(layerId: Long): Boolean {
        if (layerList.none { it.id == layerId } || activeLayerId == layerId) return false
        activeLayerId = layerId
        return true
    }

    private fun pushUndo(delta: UndoDelta) {
        undoStack.addLast(delta)
        while (undoStack.size > MAX_UNDO) undoStack.removeFirst()
        redoStack.clear()
    }

    private fun bump(
        damage: WorldBounds?,
        appendedCount: Int = 0,
        preserveSpatial: Boolean = false,
        poppedTail: List<CanvasObject>? = null,
    ) {
        val prevRev = revision
        revision++
        lastDamageBounds = damage
        cachedSnapshotObjects = null
        when {
            appendedCount > 0 -> spatialIndex.onAppended(prevRev, revision, mutableObjects, appendedCount)
            poppedTail != null -> spatialIndex.onTailPopped(prevRev, revision, poppedTail, mutableObjects.size)
            preserveSpatial -> spatialIndex.advanceRevision(prevRev, revision)
            else -> spatialIndex.invalidate()
        }
    }

    fun addStroke(
        brush: ProductBrush,
        color: PaletteColor,
        widthScale: Float,
        samples: PackedSamples,
        layerId: Long = activeLayerId,
        lineStyle: LineStyle = LineStyle.SOLID,
    ): StrokeObject? {
        val target = layerList.firstOrNull { it.id == layerId } ?: return null
        if (!target.visible || target.locked) return null
        val stroke = StrokeObject(nextId++, layerId, brush, color, widthScale, samples, lineStyle)
        pushUndo(UndoDelta.RemoveTail(1, stroke.bounds))
        mutableObjects.add(stroke)
        bump(stroke.bounds, appendedCount = 1)
        return stroke
    }

    fun addStrokeBatch(
        brush: ProductBrush,
        color: PaletteColor,
        widthScale: Float,
        batches: List<PackedSamples>,
        layerId: Long = activeLayerId,
        lineStyle: LineStyle = LineStyle.SOLID,
    ): List<StrokeObject> {
        val target = layerList.firstOrNull { it.id == layerId } ?: return emptyList()
        if (!target.visible || target.locked || batches.isEmpty()) return emptyList()
        val created = batches.map { StrokeObject(nextId++, layerId, brush, color, widthScale, it, lineStyle) }
        val damage = created.fold(created.first().bounds) { acc, s -> acc.union(s.bounds) }
        pushUndo(UndoDelta.RemoveTail(created.size, damage))
        mutableObjects.addAll(created)
        bump(damage, appendedCount = created.size)
        return created
    }

    fun addStyledStrokeBatch(
        brush: ProductBrush,
        color: PaletteColor,
        widthScale: Float,
        items: List<Pair<PackedSamples, LineStyle>>,
        layerId: Long = activeLayerId,
    ): List<StrokeObject> {
        val target = layerList.firstOrNull { it.id == layerId } ?: return emptyList()
        if (!target.visible || target.locked || items.isEmpty()) return emptyList()
        val created = items.map { (samples, style) ->
            StrokeObject(nextId++, layerId, brush, color, widthScale, samples, style)
        }
        val damage = created.fold(created.first().bounds) { acc, s -> acc.union(s.bounds) }
        pushUndo(UndoDelta.RemoveTail(created.size, damage))
        mutableObjects.addAll(created)
        bump(damage, appendedCount = created.size)
        return created
    }

    fun addFill(bounds: WorldBounds, color: PaletteColor, mask: PackedMask, layerId: Long = activeLayerId): FillObject? {
        val target = layerList.firstOrNull { it.id == layerId } ?: return null
        if (!target.visible || target.locked) return null
        val item = FillObject(nextId++, layerId, bounds, color, mask)
        val insertIdx = insertFillsBehindLayerStrokes(listOf(item), layerId)
        fillCount++
        pushUndo(UndoDelta.RemoveRange(insertIdx, 1, item.bounds))
        bump(item.bounds, appendedCount = if (insertIdx == mutableObjects.size - 1) 1 else 0)
        return item
    }

    fun addFillBatch(
        items: List<Pair<WorldBounds, PackedMask>>,
        color: PaletteColor,
        layerId: Long = activeLayerId,
    ): List<FillObject> {
        val target = layerList.firstOrNull { it.id == layerId } ?: return emptyList()
        if (!target.visible || target.locked || items.isEmpty()) return emptyList()
        val created = items.map { (b, m) -> FillObject(nextId++, layerId, b, color, m) }
        val damage = created.fold(created.first().bounds) { acc, f -> acc.union(f.bounds) }
        val insertIdx = insertFillsBehindLayerStrokes(created, layerId)
        fillCount += created.size
        pushUndo(UndoDelta.RemoveRange(insertIdx, created.size, damage))
        bump(damage, appendedCount = if (insertIdx == mutableObjects.size - created.size) created.size else 0)
        return created
    }

    /**
     * Place new fills after existing fills on [layerId] but before strokes/text on [layerId] so
     * anti-halo fill bleeds tuck cleanly behind enclosing outlines while nested fills layer properly.
     */
    private fun insertFillsBehindLayerStrokes(fills: List<FillObject>, layerId: Long): Int {
        val firstNonFillOnLayer = mutableObjects.indexOfFirst { it.layerId == layerId && it !is FillObject }
        return if (firstNonFillOnLayer < 0) {
            val idx = mutableObjects.size
            mutableObjects.addAll(fills)
            idx
        } else {
            mutableObjects.addAll(firstNonFillOnLayer, fills)
            firstNonFillOnLayer
        }
    }

    fun addText(x: Double, y: Double, text: String, fontSize: Float, color: PaletteColor, layerId: Long = activeLayerId): TextObject? {
        val target = layerList.firstOrNull { it.id == layerId } ?: return null
        val clean = text.trim()
        if (!target.visible || target.locked || clean.isEmpty()) return null
        val item = TextObject(nextId++, layerId, x, y, fontSize.coerceIn(10f, 120f), color, clean)
        pushUndo(UndoDelta.RemoveTail(1, item.bounds))
        mutableObjects.add(item)
        bump(item.bounds, appendedCount = 1)
        return item
    }

    fun transformObjects(ids: Set<Long>, dx: Double, dy: Double, pivotX: Double, pivotY: Double, scale: Double = 1.0, angleRad: Double = 0.0): Boolean {
        if (ids.isEmpty()) return false
        val locked = layerList.filter { it.locked }.mapTo(hashSetOf()) { it.id }
        var damage: WorldBounds? = null
        val previous = ArrayList<IndexedObject>()
        for (i in mutableObjects.indices) {
            val obj = mutableObjects[i]
            if (obj.id in ids && obj.layerId !in locked) {
                val moved = obj.transformed(dx, dy, pivotX, pivotY, scale, angleRad)
                previous.add(IndexedObject(i, obj))
                mutableObjects[i] = moved
                damage = (damage?.union(obj.bounds) ?: obj.bounds).union(moved.bounds)
            }
        }
        if (previous.isEmpty()) return false
        pushUndo(UndoDelta.ReplaceAtIndices(previous, damage))
        bump(damage)
        return true
    }

    fun recolorObjects(ids: Set<Long>, color: PaletteColor): Boolean {
        if (ids.isEmpty()) return false
        val locked = layerList.filter { it.locked }.mapTo(hashSetOf()) { it.id }
        var damage: WorldBounds? = null
        val previous = ArrayList<IndexedObject>()
        for (i in mutableObjects.indices) {
            val obj = mutableObjects[i]
            if (obj.id in ids && obj.layerId !in locked) {
                val updated: CanvasObject? = when (obj) {
                    is StrokeObject -> obj.withColor(color)
                    is FillObject -> obj.withColor(color)
                    is TextObject -> obj.copy(color = color)
                    else -> null
                }
                if (updated != null) {
                    previous.add(IndexedObject(i, obj))
                    mutableObjects[i] = updated
                    damage = damage?.union(obj.bounds) ?: obj.bounds
                }
            }
        }
        if (previous.isEmpty()) return false
        pushUndo(UndoDelta.ReplaceAtIndices(previous, damage))
        bump(damage, preserveSpatial = true)
        return true
    }

    fun duplicateObjects(ids: Set<Long>, dx: Double, dy: Double): Set<Long> {
        if (ids.isEmpty()) return emptySet()
        val locked = layerList.filter { it.locked }.mapTo(hashSetOf()) { it.id }
        val clones = ArrayList<CanvasObject>()
        var damage: WorldBounds? = null
        for (obj in mutableObjects) {
            if (obj.id in ids && obj.layerId !in locked) {
                val copy = obj.translated(dx, dy).withId(nextId++)
                clones.add(copy)
                if (copy is FillObject) fillCount++
                damage = damage?.union(copy.bounds) ?: copy.bounds
            }
        }
        if (clones.isEmpty()) return emptySet()
        pushUndo(UndoDelta.RemoveTail(clones.size, damage))
        mutableObjects.addAll(clones)
        bump(damage, appendedCount = clones.size)
        return clones.mapTo(linkedSetOf()) { it.id }
    }

    fun reorderObjects(ids: Set<Long>, toFront: Boolean): Boolean {
        if (ids.isEmpty()) return false
        val picked = mutableObjects.filter { it.id in ids }
        if (picked.isEmpty()) return false
        val rest = mutableObjects.filter { it.id !in ids }
        val reordered = if (toFront) rest + picked else picked + rest
        if (reordered == mutableObjects) return false
        val damage = picked.fold(picked.first().bounds) { acc, o -> acc.union(o.bounds) }
        pushUndo(UndoDelta.FullState(layerList, activeLayerId, ArrayList(mutableObjects), damage))
        mutableObjects.clear()
        mutableObjects.addAll(reordered)
        bump(damage)
        return true
    }

    fun removeObjects(ids: Set<Long>): Boolean {
        if (ids.isEmpty()) return false
        val lockedLayers = layerList.filter { it.locked }.mapTo(hashSetOf()) { it.id }
        var damage: WorldBounds? = null
        val removed = ArrayList<IndexedObject>()
        for (i in mutableObjects.indices) {
            val obj = mutableObjects[i]
            if (obj.id in ids && obj.layerId !in lockedLayers) {
                removed.add(IndexedObject(i, obj))
                damage = damage?.union(obj.bounds) ?: obj.bounds
            }
        }
        if (removed.isEmpty()) return false
        for (k in removed.lastIndex downTo 0) {
            if (removed[k].obj is FillObject) fillCount--
            mutableObjects.removeAt(removed[k].index)
        }
        pushUndo(UndoDelta.InsertAtIndices(removed, damage))
        bump(damage)
        return true
    }

    /**
     * Atomically replace each object ID in [replacements] with 0..K replacement objects at its
     * exact z-order position (preserving layer stacking and supporting single-step Undo/Redo).
     * Used by partial line erasing to split strokes in-place without reordering z-index.
     */
    fun replaceObjects(replacements: Map<Long, List<CanvasObject>>): Boolean {
        if (replacements.isEmpty()) return false
        val lockedLayers = layerList.filter { it.locked }.mapTo(hashSetOf()) { it.id }
        var changed = false
        var fillDelta = 0
        var damage: WorldBounds? = null
        val next = ArrayList<CanvasObject>(mutableObjects.size + 8)
        for (obj in mutableObjects) {
            val rep = replacements[obj.id]
            if (rep != null && obj.layerId !in lockedLayers) {
                changed = true
                if (obj is FillObject) fillDelta--
                damage = damage?.union(obj.bounds) ?: obj.bounds
                for (child in rep) {
                    val assigned = child.withId(nextId++)
                    if (assigned is FillObject) fillDelta++
                    next.add(assigned)
                    damage = damage?.union(assigned.bounds) ?: assigned.bounds
                }
            } else {
                next.add(obj)
            }
        }
        if (!changed) return false
        pushUndo(UndoDelta.FullState(layerList, activeLayerId, ArrayList(mutableObjects), damage))
        mutableObjects.clear()
        mutableObjects.addAll(next)
        fillCount += fillDelta
        bump(damage)
        return true
    }

    fun clearLayer(layerId: Long): Boolean {
        val target = layerList.firstOrNull { it.id == layerId } ?: return false
        if (target.locked) return false
        var damage: WorldBounds? = null
        val removed = ArrayList<IndexedObject>()
        for (i in mutableObjects.indices) {
            val obj = mutableObjects[i]
            if (obj.layerId == layerId) {
                removed.add(IndexedObject(i, obj))
                damage = damage?.union(obj.bounds) ?: obj.bounds
            }
        }
        if (removed.isEmpty()) return false
        for (k in removed.lastIndex downTo 0) {
            if (removed[k].obj is FillObject) fillCount--
            mutableObjects.removeAt(removed[k].index)
        }
        pushUndo(UndoDelta.InsertAtIndices(removed, damage))
        bump(damage)
        return true
    }

    fun addLayer(name: String): Layer? {
        if (layerList.size >= Layer.LIMIT) return null
        val clean = Layer.sanitizeName(name) ?: return null
        val created = Layer(nextId++, clean)
        pushUndo(UndoDelta.LayerStateOnly(layerList, activeLayerId, null))
        layerList = layerList + created
        activeLayerId = created.id
        bump(null, preserveSpatial = true)
        return created
    }

    fun renameLayer(layerId: Long, name: String): Boolean {
        val clean = Layer.sanitizeName(name) ?: return false
        val idx = layerList.indexOfFirst { it.id == layerId }
        if (idx < 0 || layerList[idx].name == clean) return false
        pushUndo(UndoDelta.LayerStateOnly(layerList, activeLayerId, null))
        layerList = layerList.toMutableList().apply { this[idx] = this[idx].copy(name = clean) }
        bump(null, preserveSpatial = true)
        return true
    }

    fun setLayerVisible(layerId: Long, visible: Boolean): Boolean {
        val idx = layerList.indexOfFirst { it.id == layerId }
        if (idx < 0 || layerList[idx].visible == visible) return false
        val damage = boundsOfLayer(layerId)
        pushUndo(UndoDelta.LayerStateOnly(layerList, activeLayerId, damage))
        layerList = layerList.toMutableList().apply { this[idx] = this[idx].copy(visible = visible) }
        bump(damage, preserveSpatial = true)
        return true
    }

    fun setLayerLocked(layerId: Long, locked: Boolean): Boolean {
        val idx = layerList.indexOfFirst { it.id == layerId }
        if (idx < 0 || layerList[idx].locked == locked) return false
        pushUndo(UndoDelta.LayerStateOnly(layerList, activeLayerId, null))
        layerList = layerList.toMutableList().apply { this[idx] = this[idx].copy(locked = locked) }
        bump(null, preserveSpatial = true)
        return true
    }

    fun setLayerOpacity(layerId: Long, opacity: Float): Boolean {
        val clamped = opacity.coerceIn(Layer.MIN_OPACITY, 1f)
        val idx = layerList.indexOfFirst { it.id == layerId }
        if (idx < 0 || layerList[idx].locked || kotlin.math.abs(layerList[idx].opacity - clamped) < 0.005f) return false
        val damage = boundsOfLayer(layerId)
        pushUndo(UndoDelta.LayerStateOnly(layerList, activeLayerId, damage))
        layerList = layerList.toMutableList().apply { this[idx] = this[idx].copy(opacity = clamped) }
        bump(damage, preserveSpatial = true)
        return true
    }

    fun duplicateLayer(layerId: Long): Layer? {
        if (layerList.size >= Layer.LIMIT) return null
        val idx = layerList.indexOfFirst { it.id == layerId }
        if (idx < 0) return null
        val src = layerList[idx]
        val copyName = Layer.sanitizeName("${src.name} copy") ?: "Layer ${layerList.size + 1}"
        val created = Layer(nextId++, copyName, visible = src.visible, locked = false, opacity = src.opacity)
        val clones = mutableObjects.filter { it.layerId == layerId }.map { it.withLayer(created.id).withId(nextId++) }
        val damage = boundsOfLayer(layerId)
        pushUndo(UndoDelta.FullState(layerList, activeLayerId, ArrayList(mutableObjects), damage))
        layerList = layerList.toMutableList().apply { add(idx + 1, created) }
        mutableObjects.addAll(clones)
        for (c in clones) if (c is FillObject) fillCount++
        activeLayerId = created.id
        bump(damage, appendedCount = clones.size)
        return created
    }

    fun mergeLayerDown(layerId: Long): Boolean {
        val idx = layerList.indexOfFirst { it.id == layerId }
        if (idx <= 0) return false
        val top = layerList[idx]
        val below = layerList[idx - 1]
        if (top.locked || below.locked) return false
        val damage = boundsOfLayer(layerId)
        pushUndo(UndoDelta.FullState(layerList, activeLayerId, ArrayList(mutableObjects), damage))
        for (i in mutableObjects.indices) {
            if (mutableObjects[i].layerId == layerId) {
                mutableObjects[i] = mutableObjects[i].withLayer(below.id)
            }
        }
        layerList = layerList.toMutableList().apply { removeAt(idx) }
        if (activeLayerId == layerId) activeLayerId = below.id
        bump(damage)
        return true
    }

    fun moveLayer(layerId: Long, delta: Int): Boolean {
        val idx = layerList.indexOfFirst { it.id == layerId }
        val target = idx + delta
        if (idx < 0 || target !in layerList.indices || target == idx) return false
        val damage = boundsOfLayer(layerId)
        pushUndo(UndoDelta.LayerStateOnly(layerList, activeLayerId, damage))
        val next = layerList.toMutableList()
        val moved = next.removeAt(idx)
        next.add(target, moved)
        layerList = next
        bump(damage, preserveSpatial = true)
        return true
    }

    fun deleteLayer(layerId: Long): Boolean {
        if (layerList.size <= 1) return false
        val idx = layerList.indexOfFirst { it.id == layerId }
        if (idx < 0 || layerList[idx].locked) return false
        val damage = boundsOfLayer(layerId)
        pushUndo(UndoDelta.FullState(layerList, activeLayerId, ArrayList(mutableObjects), damage))
        layerList = layerList.toMutableList().apply { removeAt(idx) }
        var removedFills = 0
        mutableObjects.removeAll { obj ->
            if (obj.layerId == layerId) {
                if (obj is FillObject) removedFills++
                true
            } else {
                false
            }
        }
        fillCount -= removedFills
        if (activeLayerId == layerId) activeLayerId = layerList[minOf(idx, layerList.lastIndex)].id
        bump(damage)
        return true
    }

    fun undo(): Boolean {
        val delta = undoStack.removeLastOrNull() ?: return false
        val inverse = applyDelta(delta)
        redoStack.addLast(inverse)
        bumpForDelta(delta, inverse)
        return true
    }

    fun redo(): Boolean {
        val delta = redoStack.removeLastOrNull() ?: return false
        val inverse = applyDelta(delta)
        undoStack.addLast(inverse)
        bumpForDelta(delta, inverse)
        return true
    }

    private fun bumpForDelta(delta: UndoDelta, inverse: UndoDelta) {
        when (delta) {
            is UndoDelta.RemoveTail -> bump(delta.damage, poppedTail = (inverse as UndoDelta.AppendTail).items)
            is UndoDelta.AppendTail -> bump(delta.damage, appendedCount = delta.items.size)
            is UndoDelta.LayerStateOnly -> bump(delta.damage, preserveSpatial = true)
            else -> bump(delta.damage)
        }
    }

    private fun applyDelta(delta: UndoDelta): UndoDelta = when (delta) {
        is UndoDelta.RemoveTail -> {
            val start = (mutableObjects.size - delta.count).coerceAtLeast(0)
            val removed = ArrayList<CanvasObject>(mutableObjects.size - start)
            for (i in start until mutableObjects.size) {
                val obj = mutableObjects[i]
                if (obj is FillObject) fillCount--
                removed.add(obj)
            }
            mutableObjects.subList(start, mutableObjects.size).clear()
            UndoDelta.AppendTail(removed, delta.damage)
        }
        is UndoDelta.AppendTail -> {
            for (obj in delta.items) if (obj is FillObject) fillCount++
            mutableObjects.addAll(delta.items)
            UndoDelta.RemoveTail(delta.items.size, delta.damage)
        }
        is UndoDelta.ReplaceAtIndices -> {
            val inverse = ArrayList<IndexedObject>(delta.entries.size)
            for (entry in delta.entries) {
                val prev = mutableObjects[entry.index]
                if (prev is FillObject) fillCount--
                if (entry.obj is FillObject) fillCount++
                inverse.add(IndexedObject(entry.index, prev))
                mutableObjects[entry.index] = entry.obj
            }
            UndoDelta.ReplaceAtIndices(inverse, delta.damage)
        }
        is UndoDelta.RemoveRange -> {
            val end = (delta.startIndex + delta.count).coerceAtMost(mutableObjects.size)
            val removed = ArrayList<IndexedObject>(end - delta.startIndex)
            for (i in delta.startIndex until end) {
                val obj = mutableObjects[i]
                if (obj is FillObject) fillCount--
                removed.add(IndexedObject(i, obj))
            }
            mutableObjects.subList(delta.startIndex, end).clear()
            UndoDelta.InsertAtIndices(removed, delta.damage)
        }
        is UndoDelta.InsertAtIndices -> {
            val indices = IntArray(delta.entries.size)
            for (k in delta.entries.indices) {
                val entry = delta.entries[k]
                indices[k] = entry.index
                if (entry.obj is FillObject) fillCount++
                mutableObjects.add(entry.index, entry.obj)
            }
            UndoDelta.RemoveAtIndices(indices, delta.damage)
        }
        is UndoDelta.RemoveAtIndices -> {
            val removed = ArrayList<IndexedObject>(delta.indicesAsc.size)
            for (idx in delta.indicesAsc) {
                val obj = mutableObjects[idx]
                if (obj is FillObject) fillCount--
                removed.add(IndexedObject(idx, obj))
            }
            for (k in delta.indicesAsc.lastIndex downTo 0) {
                mutableObjects.removeAt(delta.indicesAsc[k])
            }
            UndoDelta.InsertAtIndices(removed, delta.damage)
        }
        is UndoDelta.LayerStateOnly -> {
            val inv = UndoDelta.LayerStateOnly(layerList, activeLayerId, delta.damage)
            layerList = delta.layers
            activeLayerId = delta.activeLayerId
            inv
        }
        is UndoDelta.FullState -> {
            val inv = UndoDelta.FullState(layerList, activeLayerId, ArrayList(mutableObjects), delta.damage)
            layerList = delta.layers
            activeLayerId = delta.activeLayerId
            mutableObjects.clear()
            mutableObjects.addAll(delta.objects)
            fillCount = mutableObjects.count { it is FillObject }
            inv
        }
    }

    fun queryVisible(area: WorldBounds): List<CanvasObject> {
        val visibleIds = layerList.filter { it.visible }.mapTo(hashSetOf()) { it.id }
        val candidates = queryBounds(area)
        if (layerList.size == 1) {
            return if (layerList[0].visible) candidates else emptyList()
        }
        val byLayer = candidates.groupBy { it.layerId }
        val result = ArrayList<CanvasObject>(candidates.size)
        for (layer in layerList) {
            if (layer.id !in visibleIds) continue
            byLayer[layer.id]?.let(result::addAll)
        }
        return result
    }

    fun boundsOfLayer(layerId: Long): WorldBounds? {
        var acc: WorldBounds? = null
        for (obj in mutableObjects) {
            if (obj.layerId == layerId) acc = acc?.union(obj.bounds) ?: obj.bounds
        }
        return acc
    }

    companion object {
        const val MAX_UNDO = 120

        private fun computeTotalBounds(layers: List<Layer>, objects: List<CanvasObject>): WorldBounds? {
            if (objects.isEmpty() || layers.isEmpty()) return null
            if (layers.size == 1) {
                val only = layers[0]
                if (!only.visible) return null
                val singleId = only.id
                var any = false
                var l = Double.POSITIVE_INFINITY
                var t = Double.POSITIVE_INFINITY
                var r = Double.NEGATIVE_INFINITY
                var b = Double.NEGATIVE_INFINITY
                for (i in 0 until objects.size) {
                    val obj = objects[i]
                    if (obj.layerId != singleId) continue
                    val ob = obj.bounds
                    if (!any) {
                        l = ob.left; t = ob.top; r = ob.right; b = ob.bottom
                        any = true
                    } else {
                        if (ob.left < l) l = ob.left
                        if (ob.top < t) t = ob.top
                        if (ob.right > r) r = ob.right
                        if (ob.bottom > b) b = ob.bottom
                    }
                }
                return if (any) WorldBounds(l, t, r, b) else null
            }
            val visibleIds = HashSet<Long>(layers.size * 2)
            for (i in 0 until layers.size) {
                val layer = layers[i]
                if (layer.visible) visibleIds.add(layer.id)
            }
            if (visibleIds.isEmpty()) return null
            var any = false
            var l = Double.POSITIVE_INFINITY
            var t = Double.POSITIVE_INFINITY
            var r = Double.NEGATIVE_INFINITY
            var b = Double.NEGATIVE_INFINITY
            for (i in 0 until objects.size) {
                val obj = objects[i]
                if (obj.layerId !in visibleIds) continue
                val ob = obj.bounds
                if (!any) {
                    l = ob.left; t = ob.top; r = ob.right; b = ob.bottom
                    any = true
                } else {
                    if (ob.left < l) l = ob.left
                    if (ob.top < t) t = ob.top
                    if (ob.right > r) r = ob.right
                    if (ob.bottom > b) b = ob.bottom
                }
            }
            return if (any) WorldBounds(l, t, r, b) else null
        }
    }
}
