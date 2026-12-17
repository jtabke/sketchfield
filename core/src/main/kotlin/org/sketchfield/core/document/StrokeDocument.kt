package org.sketchfield.core.document

import org.sketchfield.core.geometry.LassoSelection
import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.ink.InkBounds
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.core.ink.InkColor
import org.sketchfield.core.ink.StrokeSample
import java.util.Collections

/** Committed strokes are in painter order. History keeps edit deltas, never copies of the samples. */
class StrokeDocument() {
    private val strokes = ArrayList<Stroke>()
    private val imageRows = sortedMapOf<Long, DocumentImage>()
    private val textRows = sortedMapOf<Long, DocumentText>()
    val hasImages: Boolean get() = imageRows.isNotEmpty()
    val images: List<DocumentImage> get() = imageRows.values.toList()
    // Live rows have a tighter limit. Bound undo's raster assets too, even after deletions.
    private var importedAssets = 0
    val canAddImage: Boolean get() = imageRows.size < ImageAsset.MAX_IMAGES && importedAssets < 2 * ImageAsset.MAX_IMAGES
    val textCount: Int get() = textRows.size
    val canAddText: Boolean get() = textRows.size < DocumentText.MAX_TEXTS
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
    class Snapshot internal constructor(
        val revision: Long,
        val nextId: Long,
        val strokes: List<Stroke>,
        val layers: List<DocumentLayer>,
        val images: List<DocumentImage>,
        val texts: List<DocumentText>,
    ) {
        internal constructor(document: StrokeDocument) : this(
            revision = document.revision,
            nextId = document.nextId,
            strokes = Collections.unmodifiableList(ArrayList(document.strokes)),
            layers = document.layers,
            images = Collections.unmodifiableList(document.images),
            texts = Collections.unmodifiableList(document.texts()),
        )
        fun visibleStrokes(): List<Stroke> = inLayerOrder(strokes, layers)
    }

    fun snapshot() = Snapshot(this)

    /**
     * Snapshot a sketch for "Use as template".
     * When [keepOnlyLockedLayers] is true, every layer definition is preserved while only
     * strokes, images, and text labels on locked layers are carried over so unlocked ink layers start fresh.
     */
    fun templateSnapshot(keepOnlyLockedLayers: Boolean = false): Snapshot {
        if (!keepOnlyLockedLayers) return snapshot()
        val lockedIds = layers.filter { it.locked }.mapTo(HashSet()) { it.id }
        return Snapshot(
            revision = 0L,
            nextId = nextId,
            strokes = Collections.unmodifiableList(ArrayList(strokes.filter { it.layerId in lockedIds })),
            layers = layers,
            images = Collections.unmodifiableList(ArrayList(images.filter { it.layerId in lockedIds })),
            texts = Collections.unmodifiableList(ArrayList(texts().filter { it.layerId in lockedIds })),
        )
    }

    /** Rebuild committed ink, not session history. The allocator includes IDs no longer visible. */
    constructor(revision: Long, nextId: Long, restored: List<Stroke>,
        layers: List<DocumentLayer> = DocumentLayer.DEFAULT, images: List<DocumentImage> = emptyList(),
        texts: List<DocumentText> = emptyList()) : this() {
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
        require(texts.size <= DocumentText.MAX_TEXTS && texts.all {
            it.id in 1 until nextId && ids.add(it.id) && it.layerId in ranks
        }) { "Invalid text identity or layer" }
        images.forEach { imageRows[it.id] = it }
        texts.forEach { textRows[it.id] = it }
        importedAssets = images.size
        restored.forEachIndexed { i, stroke -> insert(i, stroke, i.toLong()) }
    }

    companion object {
        const val DEFAULT_MAX_HISTORY_EDITS = 500
        const val DEFAULT_MAX_HISTORY_BYTES = 16L * 1024 * 1024
        const val MAX_STROKES = 20_000

        /** Recover keys from the ordered store. Gaps from removed strokes are significant. */
        fun restoreOrdered(revision: Long, nextId: Long, rows: List<PlacedStroke>,
            layers: List<DocumentLayer> = DocumentLayer.DEFAULT, images: List<DocumentImage> = emptyList(),
            texts: List<DocumentText> = emptyList()): StrokeDocument {
            val doc = StrokeDocument(revision, nextId, rows.map { it.stroke }, layers, images, texts)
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

    fun texts(): List<DocumentText> = textRows.values.toList()

    fun text(id: Long): DocumentText? = textRows[id]

    fun editableText(id: Long): DocumentText? = textRows[id]?.takeIf { item ->
        layer(item.layerId)?.let { it.visible && !it.locked } == true
    }

    fun visibleTexts(left: Double, top: Double, right: Double, bottom: Double): List<DocumentText> {
        if (textRows.isEmpty() || visibleRanks.isEmpty()) return emptyList()
        val out = ArrayList<DocumentText>()
        for (item in textRows.values) {
            if (item.layerId in visibleRanks && item.inkBounds.intersects(left, top, right, bottom)) {
                out.add(item)
            }
        }
        if (out.size > 1 && layers.size > 1) {
            out.sortWith(compareBy { visibleRanks.getValue(it.layerId) })
        }
        return out
    }

    /** Topmost visible editable active-layer text label within [margin] world units of [(x, y)]. */
    fun textAt(x: Double, y: Double, margin: Double = 8.0): DocumentText? {
        if (!canEditActive || !x.isFinite() || !y.isFinite() || !margin.isFinite() || margin < 0.0) return null
        var hit: DocumentText? = null
        for (item in textRows.values) {
            if (item.layerId != activeLayerId) continue
            if (item.inkBounds.intersects(x - margin, y - margin, x + margin, y + margin)) {
                hit = item
            }
        }
        return hit
    }

    fun addText(
        x: Double,
        y: Double,
        text: String,
        fontSize: Float = 20f,
        color: InkColor = InkColor.BLACK,
    ): DocumentText? {
        if (!canEditActive || !canAddText) return null
        if (!x.isFinite() || !y.isFinite()) return null
        if (!fontSize.isFinite() || fontSize !in DocumentText.MIN_FONT_SIZE..DocumentText.MAX_FONT_SIZE) return null
        if (text.isBlank() || text.length > DocumentText.MAX_LENGTH) return null
        check(nextId < Long.MAX_VALUE) { "Stroke IDs exhausted" }
        val item = DocumentText(nextId, activeLayerId, x, y, text, fontSize, color)
        commit(TextEdit(null, item), nextId + 1)
        return item
    }

    fun updateText(
        id: Long,
        text: String? = null,
        fontSize: Float? = null,
        color: InkColor? = null,
    ): Boolean {
        val current = editableText(id) ?: return false
        val nextText = text ?: current.text
        val nextSize = fontSize ?: current.fontSize
        val nextColor = color ?: current.color
        if (nextText.isBlank() || nextText.length > DocumentText.MAX_LENGTH) return false
        if (!nextSize.isFinite() || nextSize !in DocumentText.MIN_FONT_SIZE..DocumentText.MAX_FONT_SIZE) return false
        if (nextText == current.text && nextSize == current.fontSize && nextColor == current.color) return false
        commit(TextEdit(current, current.copy(text = nextText, fontSize = nextSize, color = nextColor)))
        return true
    }

    fun moveText(id: Long, dx: Double, dy: Double): Boolean {
        if (!dx.isFinite() || !dy.isFinite() || (dx == 0.0 && dy == 0.0)) return false
        val current = editableText(id) ?: return false
        val nx = current.x + dx
        val ny = current.y + dy
        if (!nx.isFinite() || !ny.isFinite()) return false
        commit(TextEdit(current, current.copy(x = nx, y = ny)))
        return true
    }

    fun removeText(id: Long): Boolean {
        val current = editableText(id) ?: return false
        commit(TextEdit(current, null))
        return true
    }

    fun sceneBounds(): InkBounds? {
        var bounds = inkBounds()
        for (image in imageRows.values) if (layer(image.layerId)?.visible == true) {
            bounds = bounds?.union(image.bounds.extent()) ?: image.bounds.extent()
        }
        for (item in textRows.values) if (layer(item.layerId)?.visible == true) {
            bounds = bounds?.union(item.inkBounds) ?: item.inkBounds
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
            removedImages = imageRows.values.filter { it.layerId == id },
            removedTexts = textRows.values.filter { it.layerId == id })
    }

    /** Remove all strokes, images, and text labels on an unlocked layer in one atomic Undo step. */
    fun clearLayer(id: Long): Boolean {
        val rank = ranks[id] ?: return false
        if (layers[rank].locked) return false
        val removed = strokes.mapIndexedNotNull { index, stroke ->
            if (stroke.layerId == id) Removed(index, stroke, spatial.key(stroke)) else null
        }
        val removedImages = imageRows.values.filter { it.layerId == id }
        val removedTexts = textRows.values.filter { it.layerId == id }
        if (removed.isEmpty() && removedImages.isEmpty() && removedTexts.isEmpty()) return false
        commit(LayerEdit(layers, layers, activeLayerId, removed, removedImages, removedTexts))
        return true
    }

    /** Duplicate a layer and all of its strokes, images, and text labels right above it in one atomic Undo step. */
    fun duplicateLayer(id: Long, maxStrokes: Int = MAX_STROKES): DocumentLayer? {
        val rank = ranks[id] ?: return null
        if (layers.size >= DocumentLayer.LIMIT) return null
        val src = layers[rank]
        val srcStrokes = strokes.filter { it.layerId == id }
        val srcImages = imageRows.values.filter { it.layerId == id }
        val srcTexts = textRows.values.filter { it.layerId == id }
        if (strokes.size + srcStrokes.size > maxStrokes) return null
        if (imageRows.size + srcImages.size > ImageAsset.MAX_IMAGES) return null
        if (textRows.size + srcTexts.size > DocumentText.MAX_TEXTS) return null

        val distinctGroups = srcStrokes.mapNotNullTo(HashSet()) { it.groupId.takeIf { g -> g != 0L } }
        val idBudget = 1L + srcStrokes.size + distinctGroups.size + srcImages.size + srcTexts.size
        check(nextId <= Long.MAX_VALUE - idBudget) { "Object IDs exhausted" }
        val revStep = maxOf(1L, idBudget, srcStrokes.size.toLong())
        check(revision <= Long.MAX_VALUE - revStep) { "Document revisions exhausted" }

        var alloc = nextId
        val newLayerId = alloc++
        val baseCopyName = "${src.name} Copy"
        val copyName = DocumentLayer.validName(baseCopyName.take(DocumentLayer.NAME_LIMIT).trimEnd()) ?: "Layer ${layers.size + 1}"
        val newLayer = DocumentLayer(newLayerId, copyName, visible = src.visible, locked = false, opacity = src.opacity)
        val nextLayers = layers.toMutableList().apply { add(rank + 1, newLayer) }

        val groupMap = HashMap<Long, Long>(distinctGroups.size)
        val clonedStrokes = ArrayList<PlacedStroke>(srcStrokes.size)
        for ((i, s) in srcStrokes.withIndex()) {
            val sid = alloc++
            val gid = if (s.groupId != 0L) groupMap.getOrPut(s.groupId) { alloc++ } else 0L
            val copy = Stroke(sid, s.samples, s.size, s.breaks, s.style, s.color, newLayerId, s.widthScale, gid)
            clonedStrokes.add(PlacedStroke(revision + i, copy))
        }
        val clonedImages = srcImages.map { img ->
            DocumentImage(alloc++, newLayerId, img.asset, img.bounds)
        }
        val clonedTexts = srcTexts.map { txt ->
            DocumentText(alloc++, newLayerId, txt.x, txt.y, txt.text, txt.fontSize, txt.color)
        }
        commit(
            DuplicateLayerEdit(layers, nextLayers, newLayerId, clonedStrokes, clonedImages, clonedTexts),
            allocated = alloc,
            revisionStep = revStep,
        )
        return newLayer
    }

    /** Merge an unlocked layer down into the unlocked layer directly beneath it in one atomic Undo step. */
    fun mergeLayerDown(id: Long): Boolean {
        val rank = ranks[id] ?: return false
        if (rank <= 0) return false
        val src = layers[rank]
        val below = layers[rank - 1]
        if (src.locked || below.locked) return false

        val nextLayers = layers.filterNot { it.id == id }
        val movedRows = ArrayList<ReorderRow>()
        var orderOffset = 0L
        for (index in strokes.indices) {
            val s = strokes[index]
            if (s.layerId == id) {
                val oldKey = spatial.key(s)
                val updated = Stroke(s.id, s.samples, s.size, s.breaks, s.style, s.color, below.id, s.widthScale, s.groupId)
                movedRows.add(ReorderRow(index, PlacedStroke(oldKey, s), PlacedStroke(revision + orderOffset++, updated)))
            }
        }
        val movedImages = imageRows.values.filter { it.layerId == id }.map { it to it.copy(layerId = below.id) }
        val movedTexts = textRows.values.filter { it.layerId == id }.map { it to it.copy(layerId = below.id) }
        val revStep = maxOf(1L, orderOffset)
        commit(
            MergeDownEdit(layers, nextLayers, below.id, movedRows, movedImages, movedTexts),
            revisionStep = revStep,
        )
        return true
    }

    /** Reorder selected strokes on the active editable layer to the front or back of painter order in one Undo step. */
    fun reorderStrokes(ids: Set<Long>, toFront: Boolean): Boolean {
        if (!canEditActive || ids.isEmpty()) return false
        val activeIndices = ArrayList<Int>()
        for (i in strokes.indices) {
            if (strokes[i].layerId == activeLayerId) activeIndices.add(i)
        }
        if (activeIndices.size < 2) return false
        val targetIndices = activeIndices.filter { strokes[it].id in ids }
        if (targetIndices.isEmpty() || targetIndices.size == activeIndices.size) return false

        val rowsToMove = ArrayList<ReorderRow>()
        var offset = 0L
        if (toFront) {
            // Skip no-op when targets are already at the very top of active layer
            val alreadyTop = targetIndices.first() == activeIndices[activeIndices.size - targetIndices.size]
            if (alreadyTop) return false
            for (idx in targetIndices) {
                val s = strokes[idx]
                val oldKey = spatial.key(s)
                rowsToMove.add(ReorderRow(idx, PlacedStroke(oldKey, s), PlacedStroke(revision + offset++, s)))
            }
        } else {
            // Skip no-op when targets are already at the very bottom of active layer
            val alreadyBottom = targetIndices.last() == activeIndices[targetIndices.size - 1]
            if (alreadyBottom) return false
            val otherIndices = activeIndices.filter { strokes[it].id !in ids }
            val reorderedIndices = targetIndices + otherIndices
            for (idx in reorderedIndices) {
                val s = strokes[idx]
                val oldKey = spatial.key(s)
                rowsToMove.add(ReorderRow(idx, PlacedStroke(oldKey, s), PlacedStroke(revision + offset++, s)))
            }
        }
        if (rowsToMove.isEmpty()) return false
        commit(ReorderEdit(rowsToMove), revisionStep = maxOf(1L, offset))
        return true
    }

    private fun editLayers(next: List<DocumentLayer>, selected: Long? = null, removed: List<Removed> = emptyList(),
        removedImages: List<DocumentImage> = emptyList(), removedTexts: List<DocumentText> = emptyList()) {
        if (next != layers) commit(LayerEdit(layers, next, selected, removed, removedImages, removedTexts))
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
        breaks: Set<Int> = emptySet(), widthScale: Float = 1f, groupId: Long = 0L): Stroke {
        require(canEditActive) { "The active layer is hidden or locked" }
        require(samples.isNotEmpty()) { "An empty gesture is not a stroke" }
        check(nextId < Long.MAX_VALUE) { "Stroke IDs exhausted" }
        val stroke = Stroke(nextId, samples, size, breaks, style, color, activeLayerId, widthScale, groupId)
        // Seed keys are below the seed revision. A newly appended mark uses its *base* revision.
        commit(Add(stroke, revision), nextId + 1)
        return stroke
    }

    /** Commit multiple simultaneous strokes (e.g. Symmetry primary + mirror) as a single Undo step. */
    fun addStrokeBatch(
        strokesSamples: List<List<StrokeSample>>,
        size: PenSize = PenSize.MEDIUM,
        style: InkStyle = InkStyle.PEN,
        color: InkColor = InkColor.BLACK,
        widthScale: Float = 1f,
    ): List<Stroke> {
        require(canEditActive) { "The active layer is hidden or locked" }
        val nonEmpty = strokesSamples.filter { it.isNotEmpty() }
        require(nonEmpty.isNotEmpty()) { "An empty gesture is not a stroke" }
        if (nonEmpty.size == 1) return listOf(addStroke(nonEmpty[0], size, style, color, widthScale = widthScale))
        val budget = nonEmpty.size.toLong()
        check(nextId <= Long.MAX_VALUE - budget) { "Stroke IDs exhausted" }
        check(revision <= Long.MAX_VALUE - budget) { "Document revisions exhausted" }
        var alloc = nextId
        val placed = ArrayList<PlacedStroke>(nonEmpty.size)
        for ((i, samples) in nonEmpty.withIndex()) {
            val s = Stroke(alloc++, samples, size, emptySet(), style, color, activeLayerId, widthScale, 0L)
            placed.add(PlacedStroke(revision + i, s))
        }
        commit(AddBatch(placed), allocated = alloc, revisionStep = budget)
        return placed.map { it.stroke }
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

    /** Translate active-layer strokes by per-stroke (dx, dy) deltas in one atomic Undo step. */
    fun translateStrokesById(shifts: Map<Long, Pair<Double, Double>>): Boolean {
        if (!canEditActive || shifts.isEmpty()) return false
        val replacements = LinkedHashMap<Stroke, Stroke?>(shifts.size)
        for (stroke in strokes) {
            val delta = shifts[stroke.id] ?: continue
            if (stroke.layerId != activeLayerId) continue
            val (dx, dy) = delta
            if (dx == 0.0 && dy == 0.0) continue
            val moved = LassoSelection.transform(stroke, dx, dy) ?: return false
            replacements[stroke] = moved
        }
        if (replacements.isEmpty()) return false
        return clip(replacements)
    }

    /**
     * Transform selected strokes and simultaneously re-stretch any attached smart connectors
     * (e.g., lines/arrows anchored to moved diagram shapes) in one atomic Undo step.
     */
    fun transformStrokesWithUpdates(
        ids: Set<Long>,
        dx: Double,
        dy: Double,
        pivotX: Double = 0.0,
        pivotY: Double = 0.0,
        scale: Double = 1.0,
        angleRad: Double = 0.0,
        sampleUpdates: Map<Long, List<StrokeSample>> = emptyMap(),
    ): Boolean {
        if (!canEditActive || (ids.isEmpty() && sampleUpdates.isEmpty())) return false
        if (dx == 0.0 && dy == 0.0 && scale == 1.0 && angleRad == 0.0 && sampleUpdates.isEmpty()) return false
        val replacements = LinkedHashMap<Stroke, Stroke?>()
        for (stroke in strokes) {
            if (stroke.layerId != activeLayerId) continue
            if (stroke.id in ids) {
                val moved = LassoSelection.transform(stroke, dx, dy, pivotX, pivotY, scale, angleRad) ?: return false
                replacements[stroke] = moved
            } else {
                val updated = sampleUpdates[stroke.id] ?: continue
                if (updated.isNotEmpty()) {
                    replacements[stroke] = Stroke(
                        id = stroke.id,
                        input = updated,
                        size = stroke.size,
                        contourBreaks = emptySet(),
                        style = stroke.style,
                        color = stroke.color,
                        layerId = stroke.layerId,
                        widthScale = stroke.widthScale,
                        groupId = stroke.groupId,
                    )
                }
            }
        }
        if (replacements.isEmpty()) return false
        return clip(replacements)
    }

    /** Mirror selected active-layer strokes horizontally or vertically about their combined bounding box center. */
    fun flipStrokes(ids: Set<Long>, horizontal: Boolean): Boolean {
        if (!canEditActive || ids.isEmpty()) return false
        val targets = strokes.filter { it.id in ids && it.layerId == activeLayerId }
        if (targets.isEmpty()) return false
        val bounds = LassoSelection.boundsOf(targets) ?: return false
        val pivotX = bounds.left + (bounds.right - bounds.left) * 0.5
        val pivotY = bounds.top + (bounds.bottom - bounds.top) * 0.5
        val replacements = LinkedHashMap<Stroke, Stroke?>(targets.size)
        for (stroke in targets) {
            val flipped = LassoSelection.flip(stroke, pivotX, pivotY, horizontal) ?: return false
            replacements[stroke] = flipped
        }
        return clip(replacements)
    }

    /** Assign a fresh positive group ID to at least two editable active-layer strokes as one Undo step. */
    fun groupStrokes(ids: Set<Long>): Long? {
        if (!canEditActive || ids.size < 2) return null
        val targets = strokes.filter { it.id in ids && it.layerId == activeLayerId }
        if (targets.size < 2) return null
        check(nextId < Long.MAX_VALUE) { "Stroke IDs exhausted" }
        val newGroupId = nextId
        val replacements = LinkedHashMap<Stroke, Stroke?>(targets.size)
        for (stroke in targets) {
            replacements[stroke] = Stroke(
                stroke.id, stroke.samples, stroke.size, stroke.breaks,
                stroke.style, stroke.color, stroke.layerId, stroke.widthScale, newGroupId,
            )
        }
        return if (clip(replacements, nextId + 1)) newGroupId else null
    }

    /** Clear group membership on editable active-layer strokes in [ids] that belong to a group. */
    fun ungroupStrokes(ids: Set<Long>): Boolean {
        if (!canEditActive || ids.isEmpty()) return false
        val replacements = LinkedHashMap<Stroke, Stroke?>()
        for (stroke in strokes) {
            if (stroke.id in ids && stroke.layerId == activeLayerId && stroke.groupId != 0L) {
                replacements[stroke] = Stroke(
                    stroke.id, stroke.samples, stroke.size, stroke.breaks,
                    stroke.style, stroke.color, stroke.layerId, stroke.widthScale, 0L,
                )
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
                replacements[stroke] = Stroke(stroke.id, stroke.samples, nextSize, stroke.breaks, stroke.style, nextColor, nextLayer, stroke.widthScale, stroke.groupId)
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

    /** Duplicate selected strokes offset by (dx, dy) as one Undo step, remapping source groups to fresh IDs. */
    fun duplicateStrokes(ids: Set<Long>, dx: Double, dy: Double): List<Stroke> {
        if (!canEditActive || ids.isEmpty() || !dx.isFinite() || !dy.isFinite()) return emptyList()
        val sources = strokes.filter { it.id in ids && it.layerId == activeLayerId }
        if (sources.isEmpty() || strokes.size + sources.size > MAX_STROKES) return emptyList()
        val distinctGroups = sources.mapNotNullTo(HashSet()) { it.groupId.takeIf { g -> g != 0L } }
        val idBudget = sources.size.toLong() + distinctGroups.size.toLong()
        check(nextId <= Long.MAX_VALUE - idBudget) { "Stroke IDs exhausted" }
        check(revision <= Long.MAX_VALUE - idBudget) { "Document revisions exhausted" }
        val groupMap = HashMap<Long, Long>(distinctGroups.size)
        var alloc = nextId
        val placed = ArrayList<PlacedStroke>(sources.size)
        for ((i, source) in sources.withIndex()) {
            val shifted = LassoSelection.transform(source, dx, dy) ?: return emptyList()
            val id = alloc++
            val gid = if (source.groupId != 0L) groupMap.getOrPut(source.groupId) { alloc++ } else 0L
            val copy = Stroke(id, shifted.samples, shifted.size, shifted.breaks, shifted.style, shifted.color, activeLayerId, shifted.widthScale, gid)
            placed.add(PlacedStroke(revision + i, copy))
        }
        commit(AddBatch(placed), allocated = alloc, revisionStep = idBudget)
        return placed.map { it.stroke }
    }

    /** Insert translated copies of portable blueprints onto the active editable layer as one Undo step. */
    fun pasteStrokes(
        blueprints: List<StrokeBlueprint>,
        dx: Double,
        dy: Double,
        maxStrokes: Int = MAX_STROKES,
    ): List<Long> {
        if (!canEditActive || blueprints.isEmpty() || !dx.isFinite() || !dy.isFinite()) return emptyList()
        if (strokes.size + blueprints.size > maxStrokes) return emptyList()
        val distinctGroups = blueprints.mapNotNullTo(HashSet()) { it.groupId.takeIf { g -> g != 0L } }
        val idBudget = blueprints.size.toLong() + distinctGroups.size.toLong()
        check(nextId <= Long.MAX_VALUE - idBudget) { "Stroke IDs exhausted" }
        check(revision <= Long.MAX_VALUE - idBudget) { "Document revisions exhausted" }
        val groupMap = HashMap<Long, Long>(distinctGroups.size)
        var alloc = nextId
        val placed = ArrayList<PlacedStroke>(blueprints.size)
        for ((i, bp) in blueprints.withIndex()) {
            val n = bp.samples.size
            val xs = DoubleArray(n)
            val ys = DoubleArray(n)
            val times = LongArray(n)
            val pressures = FloatArray(n)
            for (j in 0 until n) {
                val s = bp.samples[j]
                val nx = s.x + dx
                val ny = s.y + dy
                if (!nx.isFinite() || !ny.isFinite()) return emptyList()
                xs[j] = nx
                ys[j] = ny
                times[j] = s.timeMs
                pressures[j] = s.pressure
            }
            val id = alloc++
            val gid = if (bp.groupId != 0L) groupMap.getOrPut(bp.groupId) { alloc++ } else 0L
            val stroke = Stroke.fromArrays(id, xs, ys, times, pressures, bp.size, bp.breaks, bp.style, bp.color, activeLayerId, bp.widthScale, gid)
            placed.add(PlacedStroke(revision + i, stroke))
        }
        commit(AddBatch(placed), allocated = alloc, revisionStep = idBudget)
        return placed.map { it.stroke.id }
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

    internal fun clip(replacements: Map<Stroke, Stroke?>, allocated: Long = nextId): Boolean {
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
        commit(Cut(changes), allocated)
        return true
    }

    private inline fun change(
        edit: Edit,
        inserts: Boolean,
        allocated: Long = nextId,
        revisionStep: Long = 1L,
        advanceHistory: () -> Unit,
    ) {
        check(revisionStep >= 1L && revision <= Long.MAX_VALUE - revisionStep) { "Document revisions exhausted" }
        val recorder = recording
        val touched = edit.touched(inserts)
        val replaced = edit.replaced(inserts)
        val layerChange = edit.layerState(inserts)
        val imageChange = edit.imageState(inserts)
        val textChange = edit.textState(inserts)
        val nextRevision = revision + revisionStep
        val delta = recorder?.let {
            StrokeDelta(revision, nextRevision, allocated, edit.writesRows(inserts), touched, replaced, layerChange, imageChange, textChange)
        }
        if (delta != null && !recorder.admit(delta)) throw Refused()
        edit.apply(this, inserts)
        if (imageChange != null) {
            imageChange.delete.forEach(imageRows::remove)
            imageChange.upsert.forEach { imageRows[it.id] = it }
        }
        if (textChange != null) {
            textChange.delete.forEach(textRows::remove)
            textChange.upsert.forEach { textRows[it.id] = it }
        }
        lastEditBounds = if (layerChange != null || imageChange != null || textChange != null) null else {
            var damage = (touched.firstOrNull() ?: replaced.first()).stroke.inkBounds
            for (i in 1 until touched.size) damage = damage.union(touched[i].stroke.inkBounds)
            for (i in (if (touched.isEmpty()) 1 else 0) until replaced.size) damage = damage.union(replaced[i].stroke.inkBounds)
            damage
        }
        advanceHistory()
        nextId = allocated
        revision = nextRevision
        if (delta != null) recorder.applied(delta)
    }

    private fun commit(edit: Edit, allocated: Long = nextId, revisionStep: Long = 1L) =
        change(edit, edit.forwardInserts, allocated, revisionStep) {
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
        fun textState(inserts: Boolean): TextDelta? = null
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

    private class TextEdit(private val before: DocumentText?, private val after: DocumentText?) : Edit {
        override val forwardInserts = true
        override fun apply(document: StrokeDocument, inserts: Boolean) = Unit
        override fun touched(inserts: Boolean): List<PlacedStroke> = emptyList()
        override fun estimatedBytes(): Long = 64L + (before?.let(::textBytes) ?: 0L) + (after?.let(::textBytes) ?: 0L)
        override fun textState(inserts: Boolean): TextDelta {
            val item = if (inserts) after else before
            return if (item != null) TextDelta(listOf(item), emptyList())
            else TextDelta(emptyList(), listOf(checkNotNull(before ?: after).id))
        }
    }

    private class LayerEdit(before: List<DocumentLayer>, after: List<DocumentLayer>, private val selected: Long?,
        removed: List<Removed>, private val removedImages: List<DocumentImage>,
        private val removedTexts: List<DocumentText> = emptyList()) : Edit {
        private val old = Collections.unmodifiableList(ArrayList(before))
        private val next = Collections.unmodifiableList(ArrayList(after))
        private val erase = Erase(removed)
        override val forwardInserts = false
        override fun estimatedBytes(): Long = 64L + erase.estimatedBytes() +
            removedImages.sumOf { it.asset.byteCount.toLong() } + removedTexts.sumOf(::textBytes)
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
        override fun textState(inserts: Boolean) = when {
            removedTexts.isEmpty() -> null
            inserts -> TextDelta(removedTexts, emptyList())
            else -> TextDelta(emptyList(), removedTexts.map { it.id })
        }
    }

    private data class ReorderRow(val originalIndex: Int, val before: PlacedStroke, val after: PlacedStroke)

    private class DuplicateLayerEdit(
        before: List<DocumentLayer>,
        after: List<DocumentLayer>,
        private val newLayerId: Long,
        private val addedStrokes: List<PlacedStroke>,
        private val addedImages: List<DocumentImage>,
        private val addedTexts: List<DocumentText>,
    ) : Edit {
        private val old = Collections.unmodifiableList(ArrayList(before))
        private val next = Collections.unmodifiableList(ArrayList(after))
        override val forwardInserts = true
        override fun estimatedBytes(): Long = 64L + addedStrokes.sumOf { strokeBytes(it.stroke) } +
            addedImages.sumOf { it.asset.byteCount.toLong() } + addedTexts.sumOf(::textBytes)
        override fun layerState(inserts: Boolean) = if (inserts) next else old
        override fun apply(document: StrokeDocument, inserts: Boolean) {
            if (inserts) {
                document.installLayers(next, newLayerId)
                for (row in addedStrokes) document.insert(document.strokes.size, row.stroke, row.order)
            } else {
                for (i in addedStrokes.lastIndex downTo 0) document.remove(document.strokes.size - 1)
                document.installLayers(old, null)
            }
        }
        override fun touched(inserts: Boolean) = addedStrokes
        override fun imageState(inserts: Boolean) = when {
            addedImages.isEmpty() -> null
            inserts -> ImageDelta(addedImages, emptyList())
            else -> ImageDelta(emptyList(), addedImages.map { it.id })
        }
        override fun textState(inserts: Boolean) = when {
            addedTexts.isEmpty() -> null
            inserts -> TextDelta(addedTexts, emptyList())
            else -> TextDelta(emptyList(), addedTexts.map { it.id })
        }
    }

    private class MergeDownEdit(
        before: List<DocumentLayer>,
        after: List<DocumentLayer>,
        private val targetLayerId: Long,
        private val movedStrokes: List<ReorderRow>,
        private val movedImages: List<Pair<DocumentImage, DocumentImage>>,
        private val movedTexts: List<Pair<DocumentText, DocumentText>>,
    ) : Edit {
        private val old = Collections.unmodifiableList(ArrayList(before))
        private val next = Collections.unmodifiableList(ArrayList(after))
        private val sortedDesc = movedStrokes.sortedByDescending { it.originalIndex }
        private val sortedAsc = movedStrokes.sortedBy { it.originalIndex }
        override val forwardInserts = true
        override fun writesRows(inserts: Boolean) = true
        override fun estimatedBytes(): Long = 64L + movedStrokes.sumOf { strokeBytes(it.before.stroke) }
        override fun layerState(inserts: Boolean) = if (inserts) next else old
        override fun apply(document: StrokeDocument, inserts: Boolean) {
            if (inserts) {
                for (row in sortedDesc) document.remove(row.originalIndex)
                document.installLayers(next, targetLayerId)
                for (row in movedStrokes) document.insert(document.strokes.size, row.after.stroke, row.after.order)
            } else {
                for (i in movedStrokes.lastIndex downTo 0) document.remove(document.strokes.size - 1)
                document.installLayers(old, null)
                for (row in sortedAsc) document.insert(row.originalIndex, row.before.stroke, row.before.order)
            }
        }
        override fun touched(inserts: Boolean) = if (inserts) movedStrokes.map { it.after } else movedStrokes.map { it.before }
        override fun replaced(inserts: Boolean) = touched(!inserts)
        override fun imageState(inserts: Boolean) = when {
            movedImages.isEmpty() -> null
            inserts -> ImageDelta(movedImages.map { it.second }, emptyList())
            else -> ImageDelta(movedImages.map { it.first }, emptyList())
        }
        override fun textState(inserts: Boolean) = when {
            movedTexts.isEmpty() -> null
            inserts -> TextDelta(movedTexts.map { it.second }, emptyList())
            else -> TextDelta(movedTexts.map { it.first }, emptyList())
        }
    }

    private class ReorderEdit(private val rows: List<ReorderRow>) : Edit {
        private val sortedDesc = rows.sortedByDescending { it.originalIndex }
        private val sortedAsc = rows.sortedBy { it.originalIndex }
        override val forwardInserts = true
        override fun writesRows(inserts: Boolean) = true
        override fun estimatedBytes(): Long = 64L + rows.sumOf { strokeBytes(it.before.stroke) }
        override fun apply(document: StrokeDocument, inserts: Boolean) {
            if (inserts) {
                for (row in sortedDesc) document.remove(row.originalIndex)
                for (row in rows) document.insert(document.strokes.size, row.after.stroke, row.after.order)
            } else {
                for (i in rows.lastIndex downTo 0) document.remove(document.strokes.size - 1)
                for (row in sortedAsc) document.insert(row.originalIndex, row.before.stroke, row.before.order)
            }
        }
        override fun touched(inserts: Boolean) = if (inserts) rows.map { it.after } else rows.map { it.before }
        override fun replaced(inserts: Boolean) = touched(!inserts)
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

    private class AddBatch(val rows: List<PlacedStroke>) : Edit {
        override val forwardInserts get() = true
        private val bytes = 64L + rows.sumOf { strokeBytes(it.stroke) }
        override fun estimatedBytes(): Long = bytes
        override fun apply(document: StrokeDocument, inserts: Boolean) {
            if (inserts) {
                for (row in rows) document.insert(document.strokeCount, row.stroke, row.order)
            } else {
                for (i in rows.lastIndex downTo 0) {
                    val last = document.strokeCount - 1
                    check(document[last] === rows[i].stroke)
                    document.remove(last)
                }
            }
        }

        override fun touched(inserts: Boolean) = rows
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
private fun textBytes(item: DocumentText): Long = 64L + 2L * item.text.length
