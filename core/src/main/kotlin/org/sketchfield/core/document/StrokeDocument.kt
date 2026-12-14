package org.sketchfield.core.document

import org.sketchfield.core.geometry.LassoSelection
import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.ink.InkBounds
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.core.ink.InkColor
import org.sketchfield.core.ink.StrokeSample
import java.util.Collections

/** Stable identity within one document. Stores packed primitive arrays (~28 B/sample) to avoid GC churn. */
class Stroke private constructor(
    val id: Long,
    private val xs: DoubleArray,
    private val ys: DoubleArray,
    private val times: LongArray,
    private val pressures: FloatArray,
    val size: PenSize,
    val breaks: Set<Int>,
    val style: InkStyle,
    val color: InkColor,
    val layerId: Long,
    val widthScale: Float,
) {
    constructor(
        id: Long,
        input: List<StrokeSample>,
        size: PenSize = PenSize.MEDIUM,
        contourBreaks: Set<Int> = emptySet(),
        style: InkStyle = InkStyle.PEN,
        color: InkColor = InkColor.BLACK,
        layerId: Long = DocumentLayer.BASE_ID,
        widthScale: Float = 1f,
    ) : this(
        id = id,
        xs = DoubleArray(input.size) { input[it].x },
        ys = DoubleArray(input.size) { input[it].y },
        times = LongArray(input.size) { input[it].timeMs },
        pressures = FloatArray(input.size) { input[it].pressure },
        size = size,
        breaks = if (contourBreaks.isEmpty()) emptySet()
            else Collections.unmodifiableSet(LinkedHashSet(contourBreaks.sorted())),
        style = style,
        color = color,
        layerId = layerId,
        widthScale = widthScale,
    )

    init {
        require(xs.isNotEmpty() && ys.size == xs.size && times.size == xs.size && pressures.size == xs.size)
        require(widthScale.isFinite() && widthScale > 0f) { "Stroke width scale must be positive and finite" }
        for (i in xs.indices) require(xs[i].isFinite() && ys[i].isFinite() && pressures[i].isFinite())
        require(breaks.all { it in 1 until xs.size })
    }

    val sampleCount: Int get() = xs.size
    fun x(index: Int): Double = xs[index]
    fun y(index: Int): Double = ys[index]
    fun timeMs(index: Int): Long = times[index]
    fun pressure(index: Int): Float = pressures[index]

    /** Zero-copy RandomAccess list view over the packed primitive arrays. */
    val samples: List<StrokeSample> = object : AbstractList<StrokeSample>(), RandomAccess {
        override val size: Int get() = xs.size
        override fun get(index: Int): StrokeSample = StrokeSample(xs[index], ys[index], times[index], pressures[index])
    }

    val inkBounds: InkBounds = BasicPen.bounds(xs, ys, size, style, widthScale)

    companion object {
        const val MIN_WIDTH_SCALE = 1f / 64f
        const val MAX_WIDTH_SCALE = 16f

        /** Build directly from freshly owned primitive arrays without boxing StrokeSamples. */
        fun fromArrays(
            id: Long,
            xs: DoubleArray,
            ys: DoubleArray,
            times: LongArray,
            pressures: FloatArray,
            size: PenSize = PenSize.MEDIUM,
            contourBreaks: Set<Int> = emptySet(),
            style: InkStyle = InkStyle.PEN,
            color: InkColor = InkColor.BLACK,
            layerId: Long = DocumentLayer.BASE_ID,
            widthScale: Float = 1f,
        ): Stroke = Stroke(
            id, xs, ys, times, pressures, size,
            if (contourBreaks.isEmpty()) emptySet() else Collections.unmodifiableSet(LinkedHashSet(contourBreaks.sorted())),
            style, color, layerId, widthScale,
        )
    }
}

/** A stable painter-order key, not the current list index and not the stroke ID. */
data class PlacedStroke(val order: Long, val stroke: Stroke)

/** One completed revision. Undo and Redo describe the effect actually applied, not its history entry. */
class StrokeDelta internal constructor(
    val base: Long, val revision: Long, val nextId: Long,
    val inserts: Boolean, touched: List<PlacedStroke>, removed: List<PlacedStroke> = emptyList(),
    val layers: List<DocumentLayer>? = null,
    val images: ImageDelta? = null,
) {
    val touched: List<PlacedStroke> = Collections.unmodifiableList(ArrayList(touched))
    val removed: List<PlacedStroke> = if (removed.isEmpty()) emptyList()
        else Collections.unmodifiableList(ArrayList(removed))
}

/** Image rows written and removed by one revision, including layer deletion and its undo. */
class ImageDelta internal constructor(upsert: List<DocumentImage>, delete: List<Long>) {
    val upsert: List<DocumentImage> = Collections.unmodifiableList(ArrayList(upsert))
    val delete: List<Long> = Collections.unmodifiableList(ArrayList(delete))
}

/** Committed strokes are in painter order. History keeps edit deltas, never copies of the samples. */
class StrokeDocument() {
    private val strokes = ArrayList<Stroke>()
    private val imageRows = sortedMapOf<Long, DocumentImage>()
    val hasImages: Boolean get() = imageRows.isNotEmpty()
    val images: List<DocumentImage> get() = imageRows.values.toList()
    // Live rows have a tighter limit. Bound undo's raster assets too, even after deletions.
    private var importedAssets = 0
    val canAddImage: Boolean get() = imageRows.size < ImageAsset.MAX_IMAGES && importedAssets < 2 * ImageAsset.MAX_IMAGES
    private val spatial = StrokeIndex()
    var lastEditBounds: InkBounds? = null
        private set
    private val history = ArrayList<Edit>()
    private var cursor = 0 // Next edit to redo.
    private var historyBytes = 0L
    private var maxHistoryEdits = DEFAULT_MAX_HISTORY_EDITS
    private var maxHistoryBytes = DEFAULT_MAX_HISTORY_BYTES
    val historyCount: Int get() = history.size
    val historyMemoryBytes: Long get() = historyBytes

    /** Configure session Undo retention bounds. Always keeps at least the latest applied edit. */
    fun setHistoryBounds(maxEdits: Int, maxBytes: Long) {
        require(maxEdits >= 1 && maxBytes >= 64L)
        maxHistoryEdits = maxEdits
        maxHistoryBytes = maxBytes
        trimHistory()
    }

    private fun trimHistory() {
        while (cursor > 1 && (history.size > maxHistoryEdits || historyBytes > maxHistoryBytes)) {
            historyBytes -= history.removeAt(0).estimatedBytes()
            cursor--
        }
    }

    private fun truncateRedo() {
        if (!canRedo) return
        for (i in cursor until history.size) historyBytes -= history[i].estimatedBytes()
        history.subList(cursor, history.size).clear()
    }

    private fun pushHistory(edit: Edit) {
        history.add(edit)
        historyBytes += edit.estimatedBytes()
        cursor++
    }
    private var nextId = 1L
    private var order: MutableMap<Stroke, Long>? = null // Only an ordered store needs persistent keys.
    private var recording: Recording? = null

    var layers: List<DocumentLayer> = DocumentLayer.DEFAULT
        private set
    var activeLayerId: Long = DocumentLayer.BASE_ID
        private set
    private var ranks = mapOf(DocumentLayer.BASE_ID to 0)
    private var visibleRanks = mapOf(DocumentLayer.BASE_ID to 0)
    val activeLayer: DocumentLayer get() = if (layers.size == 1) layers[0] else layers[ranks.getValue(activeLayerId)]
    val canEditActive: Boolean get() = activeLayer.visible && !activeLayer.locked
    val flatVisible: Boolean get() = layers.size == 1 && layers[0].visible
    val topDraft: Boolean get() = canEditActive && (layers.size == 1 || layers.lastOrNull { it.visible }?.id == activeLayerId)

    var revision = 0L
        private set

    /** Capture on the document's owning thread. Copy painter-order references, not sample lists. */
    class Snapshot internal constructor(document: StrokeDocument) {
        val revision = document.revision
        val nextId = document.nextId
        val strokes: List<Stroke> = Collections.unmodifiableList(ArrayList(document.strokes))
        val layers = document.layers
        val images: List<DocumentImage> = Collections.unmodifiableList(document.images)
        fun visibleStrokes(): List<Stroke> = inLayerOrder(strokes, layers)
    }

    fun snapshot() = Snapshot(this)

    /** Rebuild committed ink, not session history. The allocator includes IDs no longer visible. */
    constructor(revision: Long, nextId: Long, restored: List<Stroke>,
        layers: List<DocumentLayer> = DocumentLayer.DEFAULT, images: List<DocumentImage> = emptyList()) : this() {
        require(nextId >= 1 && revision >= nextId - 1) { "Invalid revision or next stroke ID" }
        val ids = HashSet<Long>()
        require(restored.all { it.id in 1 until nextId && ids.add(it.id) }) { "Invalid or duplicate stroke ID" }
        this.revision = revision
        this.nextId = nextId
        require(layers.all { it.id - 1 <= revision }) { "Invalid layer identity" }
        installLayers(layers, layers.lastOrNull { it.visible && !it.locked }?.id ?: layers.lastOrNull()?.id)
        require(restored.all { it.layerId in ranks }) { "Unknown stroke layer" }
        require(images.size <= ImageAsset.MAX_IMAGES && images.all {
            it.id in 1 until nextId && ids.add(it.id) && it.layerId in ranks
        }) { "Invalid image identity or layer" }
        images.forEach { imageRows[it.id] = it }
        importedAssets = images.size
        restored.forEachIndexed { i, stroke -> insert(i, stroke, i.toLong()) }
    }

    companion object {
        const val DEFAULT_MAX_HISTORY_EDITS = 500
        const val DEFAULT_MAX_HISTORY_BYTES = 16L * 1024 * 1024

        /** Recover keys from the ordered store. Gaps from removed strokes are significant. */
        fun restoreOrdered(revision: Long, nextId: Long, rows: List<PlacedStroke>,
            layers: List<DocumentLayer> = DocumentLayer.DEFAULT, images: List<DocumentImage> = emptyList()): StrokeDocument {
            val doc = StrokeDocument(revision, nextId, rows.map { it.stroke }, layers, images)
            var previous = -1L
            doc.order = rows.associateTo(HashMap()) { row ->
                require(row.order > previous && row.order < revision) { "Invalid painter order" }
                previous = row.order
                row.stroke to row.order
            }
            rows.forEach { doc.spatial.restoreKey(it.stroke, it.order) }
            return doc
        }

        private fun inLayerOrder(
            strokes: List<Stroke>,
            layers: List<DocumentLayer>,
            cachedVisibleRanks: Map<Long, Int>? = null,
        ): List<Stroke> {
            if (layers.size == 1) return if (layers[0].visible) strokes else emptyList()
            val rank = cachedVisibleRanks ?: layers.mapIndexedNotNull { i, layer -> if (layer.visible) layer.id to i else null }.toMap()
            if (rank.isEmpty() || strokes.isEmpty()) return emptyList()
            val out = ArrayList<Stroke>(strokes.size)
            for (i in strokes.indices) {
                val s = strokes[i]
                if (s.layerId in rank) out.add(s)
            }
            if (out.size > 1) out.sortWith(compareBy { rank.getValue(it.layerId) })
            return out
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

    fun visibleStrokes(): List<Stroke> = inLayerOrder(strokes, layers, visibleRanks)

    fun visibleStrokesIn(left: Double, top: Double, right: Double, bottom: Double): List<Stroke> =
        inLayerOrder(strokesIn(left, top, right, bottom), layers, visibleRanks)

    fun isAboveActive(id: Long): Boolean = ranks.getValue(id) > ranks.getValue(activeLayerId)

    fun selectLayer(id: Long) { if (id in ranks) activeLayerId = id }

    fun layer(id: Long): DocumentLayer? = ranks[id]?.let(layers::get)

    fun editableImage(id: Long): DocumentImage? = imageRows[id]?.takeIf { image ->
        layer(image.layerId)?.let { it.visible && !it.locked } == true
    }

    fun addImage(layerId: Long, asset: ImageAsset, bounds: ImageBounds): DocumentImage {
        require(layer(layerId)?.let { it.visible && !it.locked } == true && canAddImage)
        check(nextId < Long.MAX_VALUE)
        val image = DocumentImage(nextId, layerId, asset, bounds)
        commit(ImageEdit(null, image), nextId + 1)
        importedAssets++
        return image
    }

    fun moveImage(id: Long, bounds: ImageBounds) {
        val image = editableImage(id) ?: return
        if (image.bounds != bounds) commit(ImageEdit(image, image.copy(bounds = bounds)))
    }

    fun deleteImage(id: Long) {
        val image = editableImage(id) ?: return
        commit(ImageEdit(image, null))
    }

    fun sceneBounds(): InkBounds? {
        var bounds = inkBounds()
        for (image in imageRows.values) if (layer(image.layerId)?.visible == true) {
            bounds = bounds?.union(image.bounds.extent()) ?: image.bounds.extent()
        }
        return bounds
    }

    fun addLayer(name: String) {
        if (layers.size >= DocumentLayer.LIMIT) return
        check(revision < Long.MAX_VALUE - 1)
        val added = DocumentLayer(revision + 2, name)
        editLayers(layers + added, added.id)
    }

    fun renameLayer(id: Long, name: String) = editLayers(layers.map { if (it.id == id) it.copy(name = name) else it })
    fun setLayerVisible(id: Long, visible: Boolean) = editLayers(layers.map { if (it.id == id) it.copy(visible = visible) else it })
    fun setLayerLocked(id: Long, locked: Boolean) = editLayers(layers.map { if (it.id == id) it.copy(locked = locked) else it })
    fun setLayerOpacity(id: Long, opacity: Float) {
        if (opacity.isNaN()) return
        val clamped = opacity.coerceIn(DocumentLayer.MIN_OPACITY, 1f)
        editLayers(layers.map { if (it.id == id) it.copy(opacity = clamped) else it })
    }

    fun moveLayer(id: Long, step: Int) {
        require(step == -1 || step == 1)
        val index = ranks[id] ?: return
        val target = index + step
        if (target !in layers.indices) return
        editLayers(layers.toMutableList().apply { add(target, removeAt(index)) })
    }

    fun deleteLayer(id: Long) {
        if (id !in ranks || layers.size == 1 || layers[ranks.getValue(id)].locked) return
        val removed = strokes.mapIndexedNotNull { index, stroke ->
            if (stroke.layerId == id) Removed(index, stroke, spatial.key(stroke)) else null
        }
        editLayers(layers.filterNot { it.id == id }, removed = removed,
            removedImages = imageRows.values.filter { it.layerId == id })
    }

    private fun editLayers(next: List<DocumentLayer>, selected: Long? = null, removed: List<Removed> = emptyList(),
        removedImages: List<DocumentImage> = emptyList()) {
        if (next != layers) commit(LayerEdit(layers, next, selected, removed, removedImages))
    }

    private fun installLayers(next: List<DocumentLayer>, preferred: Long? = null) {
        require(next.size in 1..DocumentLayer.LIMIT && next.map { it.id }.toSet().size == next.size)
        layers = Collections.unmodifiableList(ArrayList(next))
        ranks = next.mapIndexed { i, layer -> layer.id to i }.toMap()
        visibleRanks = next.mapIndexedNotNull { i, layer -> if (layer.visible) layer.id to i else null }.toMap()
        if (preferred in ranks) activeLayerId = checkNotNull(preferred)
        if (activeLayerId !in ranks) activeLayerId = next.last().id
    }

    /** On-demand extent of visible ink, including off-screen strokes. */
    fun inkBounds(): InkBounds? {
        val visible = visibleStrokes()
        val first = visible.firstOrNull()?.inkBounds ?: return null
        var left = first.left
        var top = first.top
        var right = first.right
        var bottom = first.bottom
        for (i in 1 until visible.size) {
            val b = visible[i].inkBounds
            left = minOf(left, b.left)
            top = minOf(top, b.top)
            right = maxOf(right, b.right)
            bottom = maxOf(bottom, b.bottom)
        }
        return InkBounds(left, top, right, bottom)
    }

    /** Commit once at lift. The caller can immediately clear and reuse its input buffer. */
    fun addStroke(samples: List<StrokeSample>, size: PenSize = PenSize.MEDIUM,
        style: InkStyle = InkStyle.PEN, color: InkColor = InkColor.BLACK,
        breaks: Set<Int> = emptySet(), widthScale: Float = 1f): Stroke {
        require(canEditActive) { "The active layer is hidden or locked" }
        require(samples.isNotEmpty()) { "An empty gesture is not a stroke" }
        check(nextId < Long.MAX_VALUE) { "Stroke IDs exhausted" }
        val stroke = Stroke(nextId, samples, size, breaks, style, color, activeLayerId, widthScale)
        // Seed keys are below the seed revision. A newly appended mark uses its *base* revision.
        commit(Add(stroke, revision), nextId + 1)
        return stroke
    }

    /** Translate, uniformly scale, and/or rotate selected strokes on the active layer as one Undo step. */
    fun transformStrokes(
        ids: Set<Long>,
        dx: Double,
        dy: Double,
        pivotX: Double = 0.0,
        pivotY: Double = 0.0,
        scale: Double = 1.0,
        angleRad: Double = 0.0,
    ): Boolean {
        if (!canEditActive || ids.isEmpty()) return false
        if (dx == 0.0 && dy == 0.0 && scale == 1.0 && angleRad == 0.0) return false
        val replacements = LinkedHashMap<Stroke, Stroke?>()
        for (stroke in strokes) {
            if (stroke.id in ids && stroke.layerId == activeLayerId) {
                val moved = LassoSelection.transform(stroke, dx, dy, pivotX, pivotY, scale, angleRad) ?: return false
                replacements[stroke] = moved
            }
        }
        return clip(replacements)
    }

    /** Restyle color, width, or move selected strokes to another visible unlocked layer as one Undo step. */
    fun restyleStrokes(
        ids: Set<Long>,
        color: InkColor? = null,
        size: PenSize? = null,
        targetLayerId: Long? = null,
    ): Boolean {
        if (!canEditActive || ids.isEmpty()) return false
        if (targetLayerId != null) {
            val target = layer(targetLayerId) ?: return false
            if (!target.visible || target.locked) return false
        }
        val replacements = LinkedHashMap<Stroke, Stroke?>()
        for (stroke in strokes) {
            if (stroke.id in ids && stroke.layerId == activeLayerId) {
                val nextColor = color ?: stroke.color
                val nextSize = size ?: stroke.size
                val nextLayer = targetLayerId ?: stroke.layerId
                if (nextColor == stroke.color && nextSize == stroke.size && nextLayer == stroke.layerId) continue
                replacements[stroke] = Stroke(stroke.id, stroke.samples, nextSize, stroke.breaks, stroke.style, nextColor, nextLayer, stroke.widthScale)
            }
        }
        return clip(replacements)
    }

    /** Remove selected strokes on the active layer as one Undo step. */
    fun deleteStrokes(ids: Set<Long>): Boolean {
        if (!canEditActive || ids.isEmpty()) return false
        val hits = HashSet<Stroke>()
        for (stroke in strokes) {
            if (stroke.id in ids && stroke.layerId == activeLayerId) hits.add(stroke)
        }
        return erase(hits)
    }

    /** Duplicate selected strokes offset by (dx, dy), preserving painter order, breaks, and SQLite invariants. */
    fun duplicateStrokes(ids: Set<Long>, dx: Double, dy: Double): List<Stroke> {
        if (!canEditActive || ids.isEmpty() || !dx.isFinite() || !dy.isFinite()) return emptyList()
        val sources = strokes.filter { it.id in ids && it.layerId == activeLayerId }
        if (sources.isEmpty()) return emptyList()
        val copies = ArrayList<Stroke>(sources.size)
        for (source in sources) {
            val shifted = LassoSelection.transform(source, dx, dy) ?: continue
            copies.add(addStroke(shifted.samples, shifted.size, shifted.style, shifted.color, shifted.breaks, shifted.widthScale))
        }
        return copies
    }

    /** One persisted add; session Undo steps back through the original ink, then removes it. */
    fun addRecognizedStroke(original: List<StrokeSample>, fitted: List<StrokeSample>, size: PenSize = PenSize.MEDIUM,
        style: InkStyle = InkStyle.PEN, color: InkColor = InkColor.BLACK, widthScale: Float = 1f) {
        require(canEditActive && original.isNotEmpty() && fitted.isNotEmpty())
        check(nextId < Long.MAX_VALUE)
        val raw = Stroke(nextId, original, size, style = style, color = color, layerId = activeLayerId, widthScale = widthScale)
        val shape = Stroke(nextId, fitted, size, style = style, color = color, layerId = activeLayerId, widthScale = widthScale)
        val key = revision
        change(Add(shape, key), true, nextId + 1) {
            truncateRedo()
            pushHistory(Add(raw, key))
            pushHistory(Substitute(raw, shape, key))
            trimHistory()
        }
    }

    internal fun erase(hits: Set<Stroke>): Boolean {
        if (hits.isEmpty()) return false
        val removed = ArrayList<Removed>(hits.size)
        for (stroke in hits) {
            if (!canEditActive || stroke.layerId != activeLayerId) continue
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
            if (!canEditActive || original.layerId != activeLayerId) return@mapNotNull null
            val key = spatial.keyOrNull(original) ?: return@mapNotNull null
            val index = strokes.binarySearchBy(key, selector = spatial::key)
            check(index >= 0 && strokes[index] === original &&
                (clipped == null || (clipped.id == original.id && clipped.layerId in ranks)))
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
        val layerChange = edit.layerState(inserts)
        val imageChange = edit.imageState(inserts)
        val delta = recorder?.let {
            StrokeDelta(revision, revision + 1, allocated, edit.writesRows(inserts), touched, replaced, layerChange, imageChange)
        }
        if (delta != null && !recorder.admit(delta)) throw Refused()
        edit.apply(this, inserts)
        if (imageChange != null) {
            imageChange.delete.forEach(imageRows::remove)
            imageChange.upsert.forEach { imageRows[it.id] = it }
        }
        lastEditBounds = if (layerChange != null || imageChange != null) null else {
            var damage = (touched.firstOrNull() ?: replaced.first()).stroke.inkBounds
            for (i in 1 until touched.size) damage = damage.union(touched[i].stroke.inkBounds)
            for (i in (if (touched.isEmpty()) 1 else 0) until replaced.size) damage = damage.union(replaced[i].stroke.inkBounds)
            damage
        }
        advanceHistory()
        nextId = allocated
        revision++
        if (delta != null) recorder.applied(delta)
    }

    private fun commit(edit: Edit, allocated: Long = nextId) = change(edit, edit.forwardInserts, allocated) {
        truncateRedo()
        pushHistory(edit)
        trimHistory()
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
        fun layerState(inserts: Boolean): List<DocumentLayer>? = null
        fun imageState(inserts: Boolean): ImageDelta? = null
        fun estimatedBytes(): Long = 64L
    }

    private class ImageEdit(private val before: DocumentImage?, private val after: DocumentImage?) : Edit {
        override val forwardInserts = true
        override fun apply(document: StrokeDocument, inserts: Boolean) = Unit
        override fun touched(inserts: Boolean): List<PlacedStroke> = emptyList()
        override fun estimatedBytes(): Long = 64L + (before?.asset?.byteCount ?: 0) + (after?.asset?.byteCount ?: 0)
        override fun imageState(inserts: Boolean): ImageDelta {
            val image = if (inserts) after else before
            return if (image != null) ImageDelta(listOf(image), emptyList())
            else ImageDelta(emptyList(), listOf(checkNotNull(before ?: after).id))
        }
    }

    private class LayerEdit(before: List<DocumentLayer>, after: List<DocumentLayer>, private val selected: Long?,
        removed: List<Removed>, private val removedImages: List<DocumentImage>) : Edit {
        private val old = Collections.unmodifiableList(ArrayList(before))
        private val next = Collections.unmodifiableList(ArrayList(after))
        private val erase = Erase(removed)
        override val forwardInserts = false
        override fun estimatedBytes(): Long = 64L + erase.estimatedBytes() + removedImages.sumOf { it.asset.byteCount.toLong() }
        override fun layerState(inserts: Boolean) = if (inserts) old else next
        override fun apply(document: StrokeDocument, inserts: Boolean) {
            erase.apply(document, inserts)
            document.installLayers(layerState(inserts), if (inserts) null else selected)
        }
        override fun touched(inserts: Boolean) = erase.touched(inserts)
        override fun imageState(inserts: Boolean) = when {
            removedImages.isEmpty() -> null
            inserts -> ImageDelta(removedImages, emptyList())
            else -> ImageDelta(emptyList(), removedImages.map { it.id })
        }
    }

    private class Add(val stroke: Stroke, val order: Long) : Edit {
        override val forwardInserts get() = true
        override fun estimatedBytes(): Long = strokeBytes(stroke)
        override fun apply(document: StrokeDocument, inserts: Boolean) {
            val size = document.strokeCount
            if (inserts) document.insert(size, stroke, order) else document.remove(size - 1)
        }

        override fun touched(inserts: Boolean) = listOf(PlacedStroke(order, stroke))
    }

    private class Substitute(val raw: Stroke, val shape: Stroke, val order: Long) : Edit {
        override val forwardInserts get() = true
        override fun estimatedBytes(): Long = strokeBytes(raw) + strokeBytes(shape)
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
        private val bytes: Long
        init {
            var deleted = 0
            var total = 64L
            rows.forEachIndexed { i, row ->
                clippedIndices[i] = row.index - deleted
                if (row.clipped == null) deleted++
                total += strokeBytes(row.original.stroke) + (row.clipped?.let { strokeBytes(it.stroke) } ?: 0L)
            }
            bytes = total
        }
        override fun estimatedBytes(): Long = bytes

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
        private val bytes = 64L + removed.sumOf { strokeBytes(it.stroke) }
        override fun estimatedBytes(): Long = bytes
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

private fun strokeBytes(stroke: Stroke): Long = 64L + 28L * stroke.sampleCount + 4L * stroke.breaks.size
