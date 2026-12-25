package org.sketchfield.v2.document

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
) : CanvasObject {
    override val bounds: WorldBounds = WorldBounds.ofPoints(samples, brush.maxRadius(widthScale))

    override fun withLayer(newLayerId: Long): StrokeObject =
        StrokeObject(id, newLayerId, brush, color, widthScale, samples)

    override fun withId(newId: Long): StrokeObject =
        StrokeObject(newId, layerId, brush, color, widthScale, samples)

    fun withColor(newColor: PaletteColor): StrokeObject =
        StrokeObject(id, layerId, brush, newColor, widthScale, samples)

    override fun translated(dx: Double, dy: Double): StrokeObject =
        StrokeObject(id, layerId, brush, color, widthScale, samples.translated(dx, dy))

    override fun transformed(dx: Double, dy: Double, pivotX: Double, pivotY: Double, scale: Double, angleRad: Double): StrokeObject =
        StrokeObject(id, layerId, brush, color, (widthScale * scale.toFloat()).coerceIn(0.25f, 6f),
            samples.transformed(dx, dy, pivotX, pivotY, scale, angleRad))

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
    override val bounds: WorldBounds,
    val color: PaletteColor,
    val mask: PackedMask,
    val angleRad: Double = 0.0,
) : CanvasObject {
    override fun withLayer(newLayerId: Long): FillObject =
        FillObject(id, newLayerId, bounds, color, mask, angleRad)

    override fun withId(newId: Long): FillObject =
        FillObject(newId, layerId, bounds, color, mask, angleRad)

    fun withColor(newColor: PaletteColor): FillObject =
        FillObject(id, layerId, bounds, newColor, mask, angleRad)

    override fun translated(dx: Double, dy: Double): FillObject =
        FillObject(id, layerId, WorldBounds(bounds.left + dx, bounds.top + dy, bounds.right + dx, bounds.bottom + dy), color, mask, angleRad)

    override fun transformed(dx: Double, dy: Double, pivotX: Double, pivotY: Double, scale: Double, angleRad: Double): FillObject {
        val cx = (bounds.left + bounds.right) * 0.5
        val cy = (bounds.top + bounds.bottom) * 0.5
        val c = kotlin.math.cos(angleRad); val s = kotlin.math.sin(angleRad)
        val rx = (cx - pivotX) * scale; val ry = (cy - pivotY) * scale
        val ncx = pivotX + rx * c - ry * s + dx
        val ncy = pivotY + rx * s + ry * c + dy
        val hw = bounds.width * 0.5 * scale
        val hh = bounds.height * 0.5 * scale
        return FillObject(
            id, layerId,
            WorldBounds(ncx - hw, ncy - hh, ncx + hw, ncy + hh),
            color, mask, this.angleRad + angleRad,
        )
    }

    fun hitTest(wx: Double, wy: Double): Boolean {
        val cx = (bounds.left + bounds.right) * 0.5
        val cy = (bounds.top + bounds.bottom) * 0.5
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
        val w = bounds.width; val h = bounds.height
        if (w <= 1e-6 || h <= 1e-6) return false
        val u = (lx - bounds.left) / w
        val v = (ly - bounds.top) / h
        return mask.isOpaqueAt(u, v)
    }
}

class ImageObject(
    override val id: Long,
    override val layerId: Long,
    override val bounds: WorldBounds,
    val pixelWidth: Int,
    val pixelHeight: Int,
    val pngBytes: ByteArray,
) : CanvasObject {
    override fun withLayer(newLayerId: Long): ImageObject =
        ImageObject(id, newLayerId, bounds, pixelWidth, pixelHeight, pngBytes)

    override fun withId(newId: Long): ImageObject =
        ImageObject(newId, layerId, bounds, pixelWidth, pixelHeight, pngBytes)

    override fun translated(dx: Double, dy: Double): ImageObject =
        ImageObject(id, layerId, WorldBounds(bounds.left + dx, bounds.top + dy, bounds.right + dx, bounds.bottom + dy), pixelWidth, pixelHeight, pngBytes)

    override fun transformed(dx: Double, dy: Double, pivotX: Double, pivotY: Double, scale: Double, angleRad: Double): ImageObject {
        val cx = (bounds.left + bounds.right) * 0.5
        val cy = (bounds.top + bounds.bottom) * 0.5
        val hw = bounds.width * 0.5 * scale
        val hh = bounds.height * 0.5 * scale
        val ncx = pivotX + (cx - pivotX) * scale + dx
        val ncy = pivotY + (cy - pivotY) * scale + dy
        return ImageObject(id, layerId, WorldBounds(ncx - hw, ncy - hh, ncx + hw, ncy + hh), pixelWidth, pixelHeight, pngBytes)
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

        fun totalBounds(): WorldBounds? {
            var acc: WorldBounds? = null
            for (obj in visibleObjectsInOrder()) {
                acc = acc?.union(obj.bounds) ?: obj.bounds
            }
            return acc
        }
    }

    private data class UndoFrame(
        val layers: List<Layer>,
        val activeLayerId: Long,
        val objects: List<CanvasObject>,
        val damage: WorldBounds?,
    )

    var revision: Long = initialRevision
        private set
    var nextId: Long = maxOf(
        initialNextId,
        (initialLayers.maxOfOrNull { it.id } ?: 0L) + 1L,
        (initialObjects.maxOfOrNull { it.id } ?: 0L) + 1L,
    )
        private set

    private var layerList: List<Layer> = initialLayers.ifEmpty { listOf(Layer(1L, "Layer 1")) }
    private var objectList: List<CanvasObject> = initialObjects.toList()
    var activeLayerId: Long = layerList.last().id
        private set
    var lastDamageBounds: WorldBounds? = null
        private set

    private val undoStack = ArrayDeque<UndoFrame>()
    private val redoStack = ArrayDeque<UndoFrame>()

    enum class LayerEditStatus {
        EDITABLE_RAW_INK_ELIGIBLE,
        EDITABLE_GPU_ONLY,
        READ_ONLY_HIDDEN,
        READ_ONLY_LOCKED,
    }

    val layers: List<Layer> get() = layerList
    val objects: List<CanvasObject> get() = objectList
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

    fun snapshot(): Snapshot = Snapshot(revision, nextId, layerList, activeLayerId, objectList)

    fun selectLayer(layerId: Long): Boolean {
        if (layerList.none { it.id == layerId } || activeLayerId == layerId) return false
        activeLayerId = layerId
        return true
    }

    private fun pushUndo(damage: WorldBounds?) {
        undoStack.addLast(UndoFrame(layerList, activeLayerId, objectList, damage))
        while (undoStack.size > MAX_UNDO) undoStack.removeFirst()
        redoStack.clear()
    }

    private fun bump(damage: WorldBounds?) {
        revision++
        lastDamageBounds = damage
    }

    fun addStroke(
        brush: ProductBrush,
        color: PaletteColor,
        widthScale: Float,
        samples: PackedSamples,
        layerId: Long = activeLayerId,
    ): StrokeObject? {
        val target = layerList.firstOrNull { it.id == layerId } ?: return null
        if (!target.visible || target.locked) return null
        val stroke = StrokeObject(nextId++, layerId, brush, color, widthScale, samples)
        pushUndo(stroke.bounds)
        objectList = objectList + stroke
        bump(stroke.bounds)
        return stroke
    }

    fun addStrokeBatch(
        brush: ProductBrush,
        color: PaletteColor,
        widthScale: Float,
        batches: List<PackedSamples>,
        layerId: Long = activeLayerId,
    ): List<StrokeObject> {
        val target = layerList.firstOrNull { it.id == layerId } ?: return emptyList()
        if (!target.visible || target.locked || batches.isEmpty()) return emptyList()
        val created = batches.map { StrokeObject(nextId++, layerId, brush, color, widthScale, it) }
        val damage = created.fold(created.first().bounds) { acc, s -> acc.union(s.bounds) }
        pushUndo(damage)
        objectList = objectList + created
        bump(damage)
        return created
    }

    fun addFill(bounds: WorldBounds, color: PaletteColor, mask: PackedMask, layerId: Long = activeLayerId): FillObject? {
        val target = layerList.firstOrNull { it.id == layerId } ?: return null
        if (!target.visible || target.locked) return null
        val item = FillObject(nextId++, layerId, bounds, color, mask)
        pushUndo(item.bounds)
        objectList = insertFillsBehindLayerStrokes(objectList, listOf(item), layerId)
        bump(item.bounds)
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
        pushUndo(damage)
        objectList = insertFillsBehindLayerStrokes(objectList, created, layerId)
        bump(damage)
        return created
    }

    /**
     * Place new fills after existing fills on [layerId] but before strokes/text on [layerId] so
     * anti-halo fill bleeds tuck cleanly behind enclosing outlines while nested fills layer properly.
     */
    private fun insertFillsBehindLayerStrokes(
        current: List<CanvasObject>,
        fills: List<FillObject>,
        layerId: Long,
    ): List<CanvasObject> {
        val firstNonFillOnLayer = current.indexOfFirst { it.layerId == layerId && it !is FillObject }
        if (firstNonFillOnLayer < 0) return current + fills
        val out = ArrayList<CanvasObject>(current.size + fills.size)
        out.addAll(current.subList(0, firstNonFillOnLayer))
        out.addAll(fills)
        out.addAll(current.subList(firstNonFillOnLayer, current.size))
        return out
    }

    fun addText(x: Double, y: Double, text: String, fontSize: Float, color: PaletteColor, layerId: Long = activeLayerId): TextObject? {
        val target = layerList.firstOrNull { it.id == layerId } ?: return null
        val clean = text.trim()
        if (!target.visible || target.locked || clean.isEmpty()) return null
        val item = TextObject(nextId++, layerId, x, y, fontSize.coerceIn(10f, 120f), color, clean)
        pushUndo(item.bounds)
        objectList = objectList + item
        bump(item.bounds)
        return item
    }

    fun transformObjects(ids: Set<Long>, dx: Double, dy: Double, pivotX: Double, pivotY: Double, scale: Double = 1.0, angleRad: Double = 0.0): Boolean {
        if (ids.isEmpty()) return false
        val locked = layerList.filter { it.locked }.mapTo(hashSetOf()) { it.id }
        var damage: WorldBounds? = null
        var changed = false
        val next = objectList.map { obj ->
            if (obj.id in ids && obj.layerId !in locked) {
                changed = true
                val moved = obj.transformed(dx, dy, pivotX, pivotY, scale, angleRad)
                damage = (damage?.union(obj.bounds) ?: obj.bounds).union(moved.bounds)
                moved
            } else obj
        }
        if (!changed) return false
        pushUndo(damage)
        objectList = next
        bump(damage)
        return true
    }

    fun recolorObjects(ids: Set<Long>, color: PaletteColor): Boolean {
        if (ids.isEmpty()) return false
        val locked = layerList.filter { it.locked }.mapTo(hashSetOf()) { it.id }
        var damage: WorldBounds? = null
        var changed = false
        val next = objectList.map { obj ->
            if (obj.id in ids && obj.layerId !in locked) {
                when (obj) {
                    is StrokeObject -> { changed = true; damage = damage?.union(obj.bounds) ?: obj.bounds; obj.withColor(color) }
                    is FillObject -> { changed = true; damage = damage?.union(obj.bounds) ?: obj.bounds; obj.withColor(color) }
                    is TextObject -> { changed = true; damage = damage?.union(obj.bounds) ?: obj.bounds; obj.copy(color = color) }
                    else -> obj
                }
            } else obj
        }
        if (!changed) return false
        pushUndo(damage)
        objectList = next
        bump(damage)
        return true
    }

    fun duplicateObjects(ids: Set<Long>, dx: Double, dy: Double): Set<Long> {
        if (ids.isEmpty()) return emptySet()
        val locked = layerList.filter { it.locked }.mapTo(hashSetOf()) { it.id }
        val clones = ArrayList<CanvasObject>()
        var damage: WorldBounds? = null
        for (obj in objectList) {
            if (obj.id in ids && obj.layerId !in locked) {
                val copy = obj.translated(dx, dy).withId(nextId++)
                clones.add(copy)
                damage = damage?.union(copy.bounds) ?: copy.bounds
            }
        }
        if (clones.isEmpty()) return emptySet()
        pushUndo(damage)
        objectList = objectList + clones
        bump(damage)
        return clones.mapTo(linkedSetOf()) { it.id }
    }

    fun reorderObjects(ids: Set<Long>, toFront: Boolean): Boolean {
        if (ids.isEmpty()) return false
        val picked = objectList.filter { it.id in ids }
        if (picked.isEmpty()) return false
        val rest = objectList.filter { it.id !in ids }
        val reordered = if (toFront) rest + picked else picked + rest
        if (reordered == objectList) return false
        val damage = picked.fold(picked.first().bounds) { acc, o -> acc.union(o.bounds) }
        pushUndo(damage)
        objectList = reordered
        bump(damage)
        return true
    }

    fun removeObjects(ids: Set<Long>): Boolean {
        if (ids.isEmpty()) return false
        val lockedLayers = layerList.filter { it.locked }.mapTo(hashSetOf()) { it.id }
        var damage: WorldBounds? = null
        val kept = ArrayList<CanvasObject>(objectList.size)
        for (obj in objectList) {
            if (obj.id in ids && obj.layerId !in lockedLayers) {
                damage = damage?.union(obj.bounds) ?: obj.bounds
            } else {
                kept.add(obj)
            }
        }
        if (kept.size == objectList.size) return false
        pushUndo(damage)
        objectList = kept
        bump(damage)
        return true
    }

    fun clearLayer(layerId: Long): Boolean {
        val target = layerList.firstOrNull { it.id == layerId } ?: return false
        if (target.locked) return false
        var damage: WorldBounds? = null
        val kept = ArrayList<CanvasObject>(objectList.size)
        for (obj in objectList) {
            if (obj.layerId == layerId) {
                damage = damage?.union(obj.bounds) ?: obj.bounds
            } else {
                kept.add(obj)
            }
        }
        if (kept.size == objectList.size) return false
        pushUndo(damage)
        objectList = kept
        bump(damage)
        return true
    }

    fun addLayer(name: String): Layer? {
        if (layerList.size >= Layer.LIMIT) return null
        val clean = Layer.sanitizeName(name) ?: return null
        val created = Layer(nextId++, clean)
        pushUndo(null)
        layerList = layerList + created
        activeLayerId = created.id
        bump(null)
        return created
    }

    fun renameLayer(layerId: Long, name: String): Boolean {
        val clean = Layer.sanitizeName(name) ?: return false
        val idx = layerList.indexOfFirst { it.id == layerId }
        if (idx < 0 || layerList[idx].name == clean) return false
        pushUndo(null)
        layerList = layerList.toMutableList().apply { this[idx] = this[idx].copy(name = clean) }
        bump(null)
        return true
    }

    fun setLayerVisible(layerId: Long, visible: Boolean): Boolean {
        val idx = layerList.indexOfFirst { it.id == layerId }
        if (idx < 0 || layerList[idx].visible == visible) return false
        val damage = boundsOfLayer(layerId)
        pushUndo(damage)
        layerList = layerList.toMutableList().apply { this[idx] = this[idx].copy(visible = visible) }
        bump(damage)
        return true
    }

    fun setLayerLocked(layerId: Long, locked: Boolean): Boolean {
        val idx = layerList.indexOfFirst { it.id == layerId }
        if (idx < 0 || layerList[idx].locked == locked) return false
        pushUndo(null)
        layerList = layerList.toMutableList().apply { this[idx] = this[idx].copy(locked = locked) }
        bump(null)
        return true
    }

    fun setLayerOpacity(layerId: Long, opacity: Float): Boolean {
        val clamped = opacity.coerceIn(Layer.MIN_OPACITY, 1f)
        val idx = layerList.indexOfFirst { it.id == layerId }
        if (idx < 0 || layerList[idx].locked || kotlin.math.abs(layerList[idx].opacity - clamped) < 0.005f) return false
        val damage = boundsOfLayer(layerId)
        pushUndo(damage)
        layerList = layerList.toMutableList().apply { this[idx] = this[idx].copy(opacity = clamped) }
        bump(damage)
        return true
    }

    fun duplicateLayer(layerId: Long): Layer? {
        if (layerList.size >= Layer.LIMIT) return null
        val idx = layerList.indexOfFirst { it.id == layerId }
        if (idx < 0) return null
        val src = layerList[idx]
        val copyName = Layer.sanitizeName("${src.name} copy") ?: "Layer ${layerList.size + 1}"
        val created = Layer(nextId++, copyName, visible = src.visible, locked = false, opacity = src.opacity)
        val clones = objectList.filter { it.layerId == layerId }.map { it.withLayer(created.id).withId(nextId++) }
        val damage = boundsOfLayer(layerId)
        pushUndo(damage)
        layerList = layerList.toMutableList().apply { add(idx + 1, created) }
        objectList = objectList + clones
        activeLayerId = created.id
        bump(damage)
        return created
    }

    fun mergeLayerDown(layerId: Long): Boolean {
        val idx = layerList.indexOfFirst { it.id == layerId }
        if (idx <= 0) return false
        val top = layerList[idx]
        val below = layerList[idx - 1]
        if (top.locked || below.locked) return false
        val damage = boundsOfLayer(layerId)
        pushUndo(damage)
        objectList = objectList.map { if (it.layerId == layerId) it.withLayer(below.id) else it }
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
        pushUndo(damage)
        val next = layerList.toMutableList()
        val moved = next.removeAt(idx)
        next.add(target, moved)
        layerList = next
        bump(damage)
        return true
    }

    fun deleteLayer(layerId: Long): Boolean {
        if (layerList.size <= 1) return false
        val idx = layerList.indexOfFirst { it.id == layerId }
        if (idx < 0 || layerList[idx].locked) return false
        val damage = boundsOfLayer(layerId)
        pushUndo(damage)
        layerList = layerList.toMutableList().apply { removeAt(idx) }
        objectList = objectList.filter { it.layerId != layerId }
        if (activeLayerId == layerId) activeLayerId = layerList[minOf(idx, layerList.lastIndex)].id
        bump(damage)
        return true
    }

    fun undo(): Boolean {
        val prev = undoStack.removeLastOrNull() ?: return false
        redoStack.addLast(UndoFrame(layerList, activeLayerId, objectList, prev.damage))
        layerList = prev.layers
        activeLayerId = prev.activeLayerId
        objectList = prev.objects
        bump(prev.damage)
        return true
    }

    fun redo(): Boolean {
        val next = redoStack.removeLastOrNull() ?: return false
        undoStack.addLast(UndoFrame(layerList, activeLayerId, objectList, next.damage))
        layerList = next.layers
        activeLayerId = next.activeLayerId
        objectList = next.objects
        bump(next.damage)
        return true
    }

    fun queryVisible(area: WorldBounds): List<CanvasObject> {
        val visibleIds = layerList.filter { it.visible }.mapTo(hashSetOf()) { it.id }
        val result = ArrayList<CanvasObject>()
        for (layer in layerList) {
            if (layer.id !in visibleIds) continue
            for (obj in objectList) {
                if (obj.layerId == layer.id && obj.bounds.intersects(area)) result.add(obj)
            }
        }
        return result
    }

    fun boundsOfLayer(layerId: Long): WorldBounds? {
        var acc: WorldBounds? = null
        for (obj in objectList) {
            if (obj.layerId == layerId) acc = acc?.union(obj.bounds) ?: obj.bounds
        }
        return acc
    }

    companion object {
        const val MAX_UNDO = 120
    }
}
