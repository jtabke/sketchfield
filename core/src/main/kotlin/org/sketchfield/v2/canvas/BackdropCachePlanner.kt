package org.sketchfield.v2.canvas

import org.sketchfield.v2.document.FillObject
import org.sketchfield.v2.document.SceneDocument
import org.sketchfield.v2.document.StrokeObject
import org.sketchfield.v2.document.WorldBounds

/**
 * Pure-Kotlin cache-invalidation and redraw planner for committed scene backdrops.
 * Decides between:
 * - GPU vector `RenderNode` caching for pure-stroke sketches,
 * - Single-texture `Bitmap` caching when [FillObject]s are present (preventing HWUI texture thrashing),
 * - O(1) incremental stroke appends,
 * - Multi-layer lower-backdrop + top-layer-fills caching (keeping stroke undo/erase ~30 ms),
 * - Clipped dirty-rect redraws (never downgrading a [PendingWorldDamage.Full] invalidation).
 */
class BackdropCachePlanner {
    sealed interface PendingWorldDamage {
        data object Clean : PendingWorldDamage
        data class Partial(val bounds: WorldBounds) : PendingWorldDamage
        data object Full : PendingWorldDamage
    }

    sealed interface BackdropPlan {
        data class Reuse(val usesBitmap: Boolean) : BackdropPlan
        data object RecordVectorNode : BackdropPlan
        data class AppendTopStrokes(val startIndex: Int, val endIndexExclusive: Int) : BackdropPlan
        data class CompositeLowerAndTop(
            val updateLowerBackdrop: Boolean,
            val lowerClipWorld: WorldBounds?,
            val topClipWorld: WorldBounds?,
        ) : BackdropPlan
        data class RedrawBitmap(val clipWorld: WorldBounds?) : BackdropPlan
    }

    private data class ViewportKey(
        val docHash: Int,
        val width: Int,
        val height: Int,
        val camLeft: Double,
        val camTop: Double,
        val camScale: Double,
        val camAngleRad: Double,
        val paperTone: PaperTone,
        val paperPattern: PaperPattern,
    )

    private data class SceneKey(
        val viewport: ViewportKey,
        val revision: Long,
        val hiddenIds: Set<Long>,
        val usesBitmap: Boolean,
        val objectCount: Int,
        val lastObjectId: Long,
    )

    private data class LowerBackdropKey(
        val viewport: ViewportKey,
        val backdropFingerprint: Long,
        val hiddenIds: Set<Long>,
    )

    private var sceneKey: SceneKey? = null
    private var lastBitmapKey: SceneKey? = null
    private var lowerBackdropKey: LowerBackdropKey? = null
    private var pendingDamage: PendingWorldDamage = PendingWorldDamage.Clean

    fun invalidateScene() {
        sceneKey = null
    }

    fun reset() {
        sceneKey = null
        lastBitmapKey = null
        lowerBackdropKey = null
        pendingDamage = PendingWorldDamage.Clean
    }

    /** Record world-space damage for the next redraw; [PendingWorldDamage.Full] can never downgrade. */
    fun recordDamage(bounds: WorldBounds?) {
        pendingDamage = when {
            bounds == null -> PendingWorldDamage.Full
            pendingDamage is PendingWorldDamage.Full -> PendingWorldDamage.Full
            pendingDamage is PendingWorldDamage.Partial ->
                PendingWorldDamage.Partial((pendingDamage as PendingWorldDamage.Partial).bounds.union(bounds))
            else -> PendingWorldDamage.Partial(bounds)
        }
    }

    /**
     * Compute the minimal redraw plan for the current frame and advance internal cache state
     * (assuming the caller executes the returned [BackdropPlan]).
     */
    fun plan(
        docHash: Int,
        document: SceneDocument,
        camera: Camera,
        viewW: Int,
        viewH: Int,
        paperTone: PaperTone,
        paperPattern: PaperPattern,
        hidden: Set<Long>,
        backingReady: Boolean,
    ): BackdropPlan {
        val useBitmap = document.objects.any { it is FillObject }
        val viewport = ViewportKey(
            docHash = docHash,
            width = viewW,
            height = viewH,
            camLeft = camera.left,
            camTop = camera.top,
            camScale = camera.scale,
            camAngleRad = camera.angleRad,
            paperTone = paperTone,
            paperPattern = paperPattern,
        )

        val valid = sceneKey
        val isUpToDate = valid != null &&
            backingReady &&
            valid.usesBitmap == useBitmap &&
            valid.viewport == viewport &&
            valid.revision == document.revision &&
            valid.hiddenIds == hidden
        if (isUpToDate) {
            return BackdropPlan.Reuse(usesBitmap = useBitmap)
        }

        val damage = (pendingDamage as? PendingWorldDamage.Partial)?.bounds
        pendingDamage = PendingWorldDamage.Clean

        val objs = document.objects
        val nextKey = SceneKey(
            viewport = viewport,
            revision = document.revision,
            hiddenIds = if (hidden.isEmpty()) emptySet() else hidden.toSet(),
            usesBitmap = useBitmap,
            objectCount = objs.size,
            lastObjectId = objs.lastOrNull()?.id ?: -1L,
        )

        if (!useBitmap) {
            sceneKey = nextKey
            lastBitmapKey = null
            lowerBackdropKey = null
            return BackdropPlan.RecordVectorNode
        }

        val prev = lastBitmapKey
        val canReuseBitmap = prev != null &&
            prev.usesBitmap &&
            backingReady &&
            prev.viewport == viewport &&
            prev.hiddenIds == hidden

        val isPureTopStrokeAppend = canReuseBitmap &&
            document.revision == prev!!.revision + 1L &&
            document.topLayerIsActiveOpaque &&
            hidden.isEmpty() &&
            prev.objectCount in 1 until objs.size &&
            objs.size - prev.objectCount <= 16 &&
            objs[prev.objectCount - 1].id == prev.lastObjectId &&
            (prev.objectCount until objs.size).all { idx ->
                val o = objs[idx]
                o is StrokeObject && o.layerId == document.activeLayerId
            }

        sceneKey = nextKey
        lastBitmapKey = nextKey

        if (isPureTopStrokeAppend) {
            return BackdropPlan.AppendTopStrokes(prev!!.objectCount, objs.size)
        }

        if (topLayerFillsBehindTopNonFills(document)) {
            val nextLower = LowerBackdropKey(
                viewport = viewport,
                backdropFingerprint = computeLowerBackdropFingerprint(document, hidden),
                hiddenIds = nextKey.hiddenIds,
            )
            val prevLower = lowerBackdropKey
            val updateLower = prevLower != nextLower
            val lowerClip = if (updateLower && prevLower != null && prevLower.viewport == viewport) damage else null
            lowerBackdropKey = nextLower
            val topClip = if (canReuseBitmap) damage else null
            return BackdropPlan.CompositeLowerAndTop(
                updateLowerBackdrop = updateLower,
                lowerClipWorld = lowerClip,
                topClipWorld = topClip,
            )
        }

        lowerBackdropKey = null
        return BackdropPlan.RedrawBitmap(clipWorld = if (canReuseBitmap) damage else null)
    }

    companion object {
        /**
         * True when the top visible layer is opaque and every [FillObject] on that layer appears
         * before every non-fill object on that layer, so all lower layers + top-layer fills can be
         * cached as a single immutable backdrop bitmap during top-layer stroke edits/undo/erase.
         */
        internal fun topLayerFillsBehindTopNonFills(doc: SceneDocument): Boolean {
            val topVisible = doc.layers.lastOrNull { it.visible } ?: return true
            if (topVisible.opacity < 0.999f) return false
            var seenTopNonFill = false
            for (o in doc.objects) {
                if (o.layerId != topVisible.id) continue
                if (o is FillObject) {
                    if (seenTopNonFill) return false
                } else {
                    seenTopNonFill = true
                }
            }
            return true
        }

        internal fun computeLowerBackdropFingerprint(doc: SceneDocument, hidden: Set<Long>): Long {
            val topVisibleId = doc.layers.lastOrNull { it.visible }?.id
            var h = 1125899906842597L
            for (layer in doc.layers) {
                h = h * 31L + layer.id
                h = h * 31L + (if (layer.visible) 1L else 0L)
                h = h * 31L + layer.opacity.toBits().toLong()
            }
            for (o in doc.objects) {
                if (o.id in hidden) continue
                val inBackdrop = o.layerId != topVisibleId || o is FillObject
                if (!inBackdrop) continue
                h = h * 31L + o.id
                h = h * 31L + o.layerId
                h = h * 31L + o.bounds.left.toBits()
                h = h * 31L + o.bounds.top.toBits()
                h = h * 31L + o.bounds.right.toBits()
                h = h * 31L + o.bounds.bottom.toBits()
                if (o is FillObject) {
                    h = h * 31L + o.color.argb.toLong()
                    h = h * 31L + o.angleRad.toBits()
                } else if (o is StrokeObject) {
                    h = h * 31L + o.color.argb.toLong()
                }
            }
            return h
        }
    }
}
