package org.sketchfield.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RenderNode
import android.os.SystemClock
import android.view.View
import kotlin.math.ceil
import kotlin.math.floor
import org.sketchfield.platform.android.FastInkBridge
import org.sketchfield.platform.android.StrokeRenderer
import org.sketchfield.v2.canvas.Camera
import org.sketchfield.v2.canvas.NavBackdropPolicy
import org.sketchfield.v2.canvas.PaperPattern
import org.sketchfield.v2.canvas.PaperTone
import org.sketchfield.v2.document.FillObject
import org.sketchfield.v2.document.SceneDocument
import org.sketchfield.v2.document.StrokeObject
import org.sketchfield.v2.document.WorldBounds

/**
 * Owns GPU VRAM `RenderNode` backdrop caching (`sceneNode` + `navNode`) for pure-vector sketches,
 * single-texture `Bitmap` backdrop caching (`sceneBitmap` + `navBitmap`) when `FillObject`s are
 * present (preventing HWUI `GrResourceCache` texture-upload thrashing across dozens of fill masks),
 * dirty-region tracking, unified 30 Hz E Ink frame pacing ([EINK_FRAME_PACE_MS]), and deterministic
 * [FastInkBridge.FrameSignal] generation for [SketchCanvasView].
 */
internal class CanvasRenderPipeline(
    private val host: View,
    private val renderer: StrokeRenderer,
) {
    /** Explicit pending invalidation region for the next frame. */
    private sealed interface DirtyRegion {
        data object Clean : DirtyRegion
        data class Partial(val rect: Rect) : DirtyRegion
        data object Full : DirtyRegion
    }

    /** Explicit 30 Hz EPD frame-pacing state. */
    private enum class PaceState { IDLE, PENDING }

    /** Explicit backdrop cache state (keyed by hiddenIds + camera for O(1) drag/append/clip redraw). */
    private sealed interface SceneCache {
        data object Stale : SceneCache
        data class Valid(
            val docHash: Int,
            val revision: Long,
            val hiddenIds: Set<Long>,
            val width: Int,
            val height: Int,
            val usesBitmap: Boolean,
            val camLeft: Double,
            val camTop: Double,
            val camScale: Double,
            val camAngleRad: Double,
            val paperTone: PaperTone,
            val paperPattern: PaperPattern,
            val objectCount: Int,
            val lastObjectId: Long,
        ) : SceneCache
    }

    /** Explicit backdrop covering the sketch (or zoomed local window) for O(1) ~3 ms nav frames. */
    private sealed interface NavBackdrop {
        data object Empty : NavBackdrop
        data class Ready(
            val spec: NavBackdropPolicy.Spec,
            val docHash: Int,
            val docRev: Long,
            val usesBitmap: Boolean,
        ) : NavBackdrop
    }

    var viewReady: Boolean = false
    private var pendingAntiGhostSettle: Boolean = false

    private var lastPacedRedrawMs = 0L
    private var paceState: PaceState = PaceState.IDLE
    private val pacedRedrawRunnable = Runnable {
        paceState = PaceState.IDLE
        lastPacedRedrawMs = SystemClock.uptimeMillis()
        host.invalidate()
    }

    /** Explicit pending world-space damage for clipped bitmap redraws (Full can never downgrade). */
    private sealed interface PendingWorldDamage {
        data object Clean : PendingWorldDamage
        data class Partial(val bounds: WorldBounds) : PendingWorldDamage
        data object Full : PendingWorldDamage
    }

    /** Cached paper + lower layers + top-layer fills backdrop (makes multi-layer stroke undo ~15 ms). */
    private data class LowerBackdropKey(
        val docHash: Int,
        val width: Int,
        val height: Int,
        val camLeft: Double,
        val camTop: Double,
        val camScale: Double,
        val camAngleRad: Double,
        val paperTone: PaperTone,
        val paperPattern: PaperPattern,
        val backdropFingerprint: Long,
        val hiddenIds: Set<Long>,
    )

    private val sceneNode = RenderNode("committedScene")
    private var sceneBitmap: Bitmap? = null
    private var fillBackdropBitmap: Bitmap? = null
    private var fillBackdropKey: LowerBackdropKey? = null
    private var sceneCache: SceneCache = SceneCache.Stale
    private var lastValidBitmapCache: SceneCache.Valid? = null
    private var pendingWorldDamage: PendingWorldDamage = PendingWorldDamage.Clean
    private val navNode = RenderNode("navBackdrop")
    private var navBitmap: Bitmap? = null
    private var navBackdrop: NavBackdrop = NavBackdrop.Empty
    private val backdropPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var dirtyRegion: DirtyRegion = DirtyRegion.Full

    fun invalidateScene(clearNavBackdrop: Boolean = false) {
        sceneCache = SceneCache.Stale
        if (clearNavBackdrop) navBackdrop = NavBackdrop.Empty
    }

    fun requestAntiGhostSettle() {
        pendingAntiGhostSettle = true
    }

    fun resetPacingClock() {
        lastPacedRedrawMs = 0L
    }

    fun cancelScheduledRedraw() {
        host.removeCallbacks(pacedRedrawRunnable)
        paceState = PaceState.IDLE
    }

    fun release() {
        cancelScheduledRedraw()
        sceneNode.discardDisplayList()
        sceneBitmap?.recycle()
        sceneBitmap = null
        fillBackdropBitmap?.recycle()
        fillBackdropBitmap = null
        fillBackdropKey = null
        sceneCache = SceneCache.Stale
        lastValidBitmapCache = null
        pendingWorldDamage = PendingWorldDamage.Clean
        navNode.discardDisplayList()
        navBitmap?.recycle()
        navBitmap = null
        navBackdrop = NavBackdrop.Empty
    }

    fun requestRedraw(bounds: WorldBounds?, camera: Camera, viewW: Int, viewH: Int) {
        if (!viewReady) return
        cancelScheduledRedraw()
        pendingWorldDamage = when {
            bounds == null -> PendingWorldDamage.Full
            pendingWorldDamage is PendingWorldDamage.Full -> PendingWorldDamage.Full
            pendingWorldDamage is PendingWorldDamage.Partial ->
                PendingWorldDamage.Partial((pendingWorldDamage as PendingWorldDamage.Partial).bounds.union(bounds))
            else -> PendingWorldDamage.Partial(bounds)
        }
        mergeDirty(bounds, camera, viewW, viewH)
        host.invalidate()
    }

    fun scheduleInteractiveRedraw(bounds: WorldBounds?, camera: Camera, viewW: Int, viewH: Int) {
        if (!viewReady) return
        if (bounds != null) {
            pendingWorldDamage = when (val cur = pendingWorldDamage) {
                PendingWorldDamage.Full -> PendingWorldDamage.Full
                is PendingWorldDamage.Partial -> PendingWorldDamage.Partial(cur.bounds.union(bounds))
                PendingWorldDamage.Clean -> PendingWorldDamage.Partial(bounds)
            }
        }
        mergeDirty(bounds, camera, viewW, viewH)
        // Unified 30 Hz (32 ms) E Ink frame pacing across ALL continuous canvas gestures so
        // frames never pile up behind BOOX's physical EPD refresh controller.
        val now = SystemClock.uptimeMillis()
        val elapsed = now - lastPacedRedrawMs
        if (elapsed >= EINK_FRAME_PACE_MS) {
            cancelScheduledRedraw()
            lastPacedRedrawMs = now
            host.invalidate()
        } else if (paceState == PaceState.IDLE) {
            paceState = PaceState.PENDING
            host.postDelayed(pacedRedrawRunnable, EINK_FRAME_PACE_MS - elapsed)
        }
    }

    fun consumeDirtyRect(): Rect? {
        val reqRect = when (val dirty = dirtyRegion) {
            DirtyRegion.Full, DirtyRegion.Clean -> null
            is DirtyRegion.Partial -> if (!dirty.rect.isEmpty) Rect(dirty.rect) else null
        }
        dirtyRegion = DirtyRegion.Clean
        return reqRect
    }

    fun buildFrameSignal(reqRect: Rect?, activeInteractive: Boolean): FastInkBridge.FrameSignal {
        val settle = pendingAntiGhostSettle
        pendingAntiGhostSettle = false
        return when {
            settle -> FastInkBridge.FrameSignal.SettleFullScreen
            reqRect != null && !reqRect.isEmpty -> {
                if (activeInteractive) FastInkBridge.FrameSignal.InteractiveRegion(reqRect)
                else FastInkBridge.FrameSignal.CommitRegion(reqRect)
            }
            activeInteractive -> FastInkBridge.FrameSignal.InteractiveFullScreen
            else -> FastInkBridge.FrameSignal.Idle
        }
    }

    fun drawNavigationScene(
        canvas: Canvas,
        camera: Camera,
        viewW: Int,
        viewH: Int,
        document: SceneDocument,
        paperTone: PaperTone,
        paperPattern: PaperPattern,
    ) {
        if (canvas.isHardwareAccelerated) {
            canvas.drawColor(paperTone.bgArgb)
            if (paperPattern != PaperPattern.NONE) {
                renderer.drawPaperPattern(canvas, camera, viewW, viewH, paperTone, paperPattern)
            }
            val totalBounds = document.snapshot().totalBounds()?.expand(24.0)
            if (totalBounds != null) {
                val vis = camera.visibleWorldBounds(viewW, viewH)
                val backdrop = ensureNavBackdropRecorded(totalBounds, vis, camera, document, paperTone, paperPattern)
                if (backdrop != null) {
                    val cap = backdrop.spec.captureCam
                    val ox = camera.screenX(cap.left, cap.top)
                    val oy = camera.screenY(cap.left, cap.top)
                    val relScale = (camera.scale / cap.scale).toFloat()
                    val relDeg = Math.toDegrees(camera.angleRad - cap.angleRad).toFloat()
                    canvas.save()
                    canvas.translate(ox, oy)
                    if (relDeg != 0f) canvas.rotate(relDeg)
                    canvas.scale(relScale, relScale)
                    if (backdrop.usesBitmap) {
                        navBitmap?.let { canvas.drawBitmap(it, 0f, 0f, backdropPaint) }
                    } else {
                        canvas.drawRenderNode(navNode)
                    }
                    canvas.restore()
                }
            }
        } else {
            renderer.drawScene(canvas, camera, viewW, viewH, document, paperTone, paperPattern)
        }
    }

    fun drawCommittedScene(
        canvas: Canvas,
        camera: Camera,
        viewW: Int,
        viewH: Int,
        document: SceneDocument,
        paperTone: PaperTone,
        paperPattern: PaperPattern,
        hidden: Set<Long>,
    ) {
        if (canvas.isHardwareAccelerated) {
            val useBitmap = ensureSceneRecorded(camera, viewW, viewH, document, paperTone, paperPattern, hidden)
            if (useBitmap) {
                sceneBitmap?.let { canvas.drawBitmap(it, 0f, 0f, null) }
            } else {
                canvas.drawRenderNode(sceneNode)
            }
        } else {
            renderer.drawScene(canvas, camera, viewW, viewH, document, paperTone, paperPattern, hidden)
        }
    }

    private fun ensureNavBackdropRecorded(
        totalBounds: WorldBounds,
        vis: WorldBounds,
        camera: Camera,
        document: SceneDocument,
        paperTone: PaperTone,
        paperPattern: PaperPattern,
    ): NavBackdrop.Ready? {
        val needWorld = NavBackdropPolicy.intersect(vis, totalBounds) ?: return null
        val docHash = System.identityHashCode(document)
        val useBitmap = document.objects.any { it is FillObject }
        val existing = navBackdrop as? NavBackdrop.Ready
        val backingReady = if (useBitmap) {
            val b = navBitmap
            b != null && !b.isRecycled && existing != null &&
                b.width == existing.spec.texW && b.height == existing.spec.texH
        } else {
            navNode.hasDisplayList()
        }
        if (existing != null &&
            backingReady &&
            existing.usesBitmap == useBitmap &&
            existing.docHash == docHash &&
            existing.docRev == document.revision &&
            NavBackdropPolicy.covers(existing.spec, camera.scale, needWorld)
        ) {
            return existing
        }

        val spec = NavBackdropPolicy.computeCapture(camera.scale, totalBounds, vis) ?: return null
        if (useBitmap) {
            navNode.discardDisplayList()
            val bmp = obtainBitmap(navBitmap, spec.texW, spec.texH).also { navBitmap = it }
            val rec = Canvas(bmp)
            renderer.drawScene(rec, spec.captureCam, spec.texW, spec.texH, document, paperTone, paperPattern)
        } else {
            navBitmap?.recycle()
            navBitmap = null
            navNode.setPosition(0, 0, spec.texW, spec.texH)
            navNode.setUseCompositingLayer(true, null)
            val rec = navNode.beginRecording(spec.texW, spec.texH)
            try {
                renderer.drawScene(rec, spec.captureCam, spec.texW, spec.texH, document, paperTone, paperPattern)
            } finally {
                navNode.endRecording()
            }
        }
        return NavBackdrop.Ready(spec = spec, docHash = docHash, docRev = document.revision, usesBitmap = useBitmap)
            .also { navBackdrop = it }
    }

    private fun ensureSceneRecorded(
        camera: Camera,
        viewW: Int,
        viewH: Int,
        document: SceneDocument,
        paperTone: PaperTone,
        paperPattern: PaperPattern,
        hidden: Set<Long>,
    ): Boolean {
        val docHash = System.identityHashCode(document)
        val useBitmap = document.objects.any { it is FillObject }
        val valid = sceneCache as? SceneCache.Valid
        val backingReady = if (useBitmap) {
            val b = sceneBitmap
            b != null && !b.isRecycled && b.width == viewW && b.height == viewH
        } else {
            sceneNode.hasDisplayList()
        }
        val isUpToDate = valid != null &&
            backingReady &&
            valid.usesBitmap == useBitmap &&
            valid.docHash == docHash &&
            valid.revision == document.revision &&
            valid.width == viewW &&
            valid.height == viewH &&
            valid.camLeft == camera.left &&
            valid.camTop == camera.top &&
            valid.camScale == camera.scale &&
            valid.camAngleRad == camera.angleRad &&
            valid.paperTone == paperTone &&
            valid.paperPattern == paperPattern &&
            valid.hiddenIds == hidden
        if (isUpToDate) return useBitmap

        val damage = (pendingWorldDamage as? PendingWorldDamage.Partial)?.bounds
        pendingWorldDamage = PendingWorldDamage.Clean

        if (useBitmap) {
            // Discard any stale RenderNode DisplayList so HWUI immediately releases references
            // to individual FillObject masks and only ever caches this single ~18 MB texture.
            sceneNode.discardDisplayList()
            val prev = lastValidBitmapCache
            val canReuseExistingBitmap = prev != null &&
                prev.usesBitmap &&
                backingReady &&
                prev.docHash == docHash &&
                prev.width == viewW &&
                prev.height == viewH &&
                prev.camLeft == camera.left &&
                prev.camTop == camera.top &&
                prev.camScale == camera.scale &&
                prev.camAngleRad == camera.angleRad &&
                prev.paperTone == paperTone &&
                prev.paperPattern == paperPattern &&
                prev.hiddenIds == hidden

            val objs = document.objects
            val isPureTopStrokeAppend = canReuseExistingBitmap &&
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

            val bmp = obtainBitmap(sceneBitmap, viewW, viewH).also { sceneBitmap = it }
            val rec = Canvas(bmp)
            when {
                isPureTopStrokeAppend -> {
                    // O(1) incremental stroke append (~1.5 ms instead of ~85 ms full scene redraw!).
                    for (idx in prev!!.objectCount until objs.size) {
                        renderer.drawCommittedObject(rec, objs[idx], camera, paperTone)
                    }
                }
                topLayerFillsBehindTopNonFills(document) -> {
                    // Cache paper + all lower layers + top-layer FillObjects separately so stroke
                    // undo/redo/erase on ANY multi-layer sketch NEVER re-rasterizes lower layers
                    // or fill masks (~15 ms instead of ~225-1100 ms!).
                    val fKey = LowerBackdropKey(
                        docHash = docHash,
                        width = viewW,
                        height = viewH,
                        camLeft = camera.left,
                        camTop = camera.top,
                        camScale = camera.scale,
                        camAngleRad = camera.angleRad,
                        paperTone = paperTone,
                        paperPattern = paperPattern,
                        backdropFingerprint = computeLowerBackdropFingerprint(document, hidden),
                        hiddenIds = if (hidden.isEmpty()) emptySet() else hidden.toSet(),
                    )
                    val fillBmp = obtainBitmap(fillBackdropBitmap, viewW, viewH).also { fillBackdropBitmap = it }
                    val prevFillKey = fillBackdropKey
                    if (prevFillKey != fKey) {
                        val sameBackdropViewport = prevFillKey != null &&
                            prevFillKey.docHash == fKey.docHash &&
                            prevFillKey.width == fKey.width &&
                            prevFillKey.height == fKey.height &&
                            prevFillKey.camLeft == fKey.camLeft &&
                            prevFillKey.camTop == fKey.camTop &&
                            prevFillKey.camScale == fKey.camScale &&
                            prevFillKey.camAngleRad == fKey.camAngleRad &&
                            prevFillKey.paperTone == fKey.paperTone &&
                            prevFillKey.paperPattern == fKey.paperPattern
                        val fillCanvas = Canvas(fillBmp)
                        if (sameBackdropViewport && damage != null) {
                            val clip = projectBounds(damage, camera, viewW, viewH, pad = 12f)
                            if (!clip.isEmpty) {
                                fillCanvas.save()
                                fillCanvas.clipRect(clip)
                                try {
                                    renderer.drawScene(
                                        fillCanvas, camera, viewW, viewH, document, paperTone, paperPattern, hidden,
                                        clipWorldBounds = damage.expand(12.0 / camera.scale.coerceAtLeast(0.05)),
                                        onlyBackdropBeforeTopStrokes = true,
                                    )
                                } finally {
                                    fillCanvas.restore()
                                }
                            }
                        } else {
                            renderer.drawScene(
                                fillCanvas, camera, viewW, viewH, document, paperTone, paperPattern, hidden,
                                onlyBackdropBeforeTopStrokes = true,
                            )
                        }
                        fillBackdropKey = fKey
                    }
                    if (canReuseExistingBitmap && damage != null) {
                        val clip = projectBounds(damage, camera, viewW, viewH, pad = 12f)
                        if (!clip.isEmpty) {
                            rec.save()
                            rec.clipRect(clip)
                            try {
                                rec.drawBitmap(fillBmp, 0f, 0f, null)
                                renderer.drawScene(
                                    rec, camera, viewW, viewH, document, paperTone, paperPattern, hidden,
                                    clipWorldBounds = damage.expand(12.0 / camera.scale.coerceAtLeast(0.05)),
                                    onlyTopLayerNonFills = true,
                                )
                            } finally {
                                rec.restore()
                            }
                        }
                    } else {
                        rec.drawBitmap(fillBmp, 0f, 0f, null)
                        renderer.drawScene(
                            rec, camera, viewW, viewH, document, paperTone, paperPattern, hidden,
                            onlyTopLayerNonFills = true,
                        )
                    }
                }
                canReuseExistingBitmap && damage != null -> {
                    // Clipped dirty-rect redraw for undo/redo/erase when fills are interleaved.
                    val clip = projectBounds(damage, camera, viewW, viewH, pad = 12f)
                    if (!clip.isEmpty) {
                        rec.save()
                        rec.clipRect(clip)
                        try {
                            renderer.drawScene(
                                rec, camera, viewW, viewH, document, paperTone, paperPattern, hidden,
                                clipWorldBounds = damage.expand(12.0 / camera.scale.coerceAtLeast(0.05)),
                            )
                        } finally {
                            rec.restore()
                        }
                    }
                }
                else -> {
                    renderer.drawScene(rec, camera, viewW, viewH, document, paperTone, paperPattern, hidden)
                }
            }
        } else {
            sceneBitmap?.recycle()
            sceneBitmap = null
            fillBackdropBitmap?.recycle()
            fillBackdropBitmap = null
            fillBackdropKey = null
            lastValidBitmapCache = null
            sceneNode.setPosition(0, 0, viewW, viewH)
            sceneNode.setUseCompositingLayer(viewW <= 4096 && viewH <= 4096, null)
            val rec = sceneNode.beginRecording(viewW, viewH)
            try {
                renderer.drawScene(rec, camera, viewW, viewH, document, paperTone, paperPattern, hidden)
            } finally {
                sceneNode.endRecording()
            }
        }
        val objs = document.objects
        val nextValid = SceneCache.Valid(
            docHash = docHash,
            revision = document.revision,
            hiddenIds = if (hidden.isEmpty()) emptySet() else hidden.toSet(),
            width = viewW,
            height = viewH,
            usesBitmap = useBitmap,
            camLeft = camera.left,
            camTop = camera.top,
            camScale = camera.scale,
            camAngleRad = camera.angleRad,
            paperTone = paperTone,
            paperPattern = paperPattern,
            objectCount = objs.size,
            lastObjectId = objs.lastOrNull()?.id ?: -1L,
        )
        sceneCache = nextValid
        if (useBitmap) lastValidBitmapCache = nextValid
        return useBitmap
    }

    /**
     * True when the top visible layer is opaque and every [FillObject] on that layer appears
     * before every non-fill object on that layer, so all lower layers + top-layer fills can be
     * cached as a single immutable backdrop bitmap during top-layer stroke edits/undo/erase.
     */
    private fun topLayerFillsBehindTopNonFills(doc: SceneDocument): Boolean {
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

    private fun computeLowerBackdropFingerprint(doc: SceneDocument, hidden: Set<Long>): Long {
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

    private fun obtainBitmap(existing: Bitmap?, w: Int, h: Int): Bitmap {
        if (existing != null && !existing.isRecycled && existing.width == w && existing.height == h) {
            return existing
        }
        existing?.recycle()
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    }

    private fun mergeDirty(bounds: WorldBounds?, camera: Camera, viewW: Int, viewH: Int) {
        if (bounds == null) {
            dirtyRegion = DirtyRegion.Full
            return
        }
        val r = projectBounds(bounds, camera, viewW, viewH)
        if (r.isEmpty) return
        dirtyRegion = when (val cur = dirtyRegion) {
            DirtyRegion.Full -> DirtyRegion.Full
            DirtyRegion.Clean -> DirtyRegion.Partial(r)
            is DirtyRegion.Partial -> {
                cur.rect.union(r)
                cur
            }
        }
    }

    private fun projectBounds(b: WorldBounds, camera: Camera, viewW: Int, viewH: Int, pad: Float = 4f): Rect {
        val x0 = camera.screenX(b.left, b.top); val y0 = camera.screenY(b.left, b.top)
        val x1 = camera.screenX(b.right, b.top); val y1 = camera.screenY(b.right, b.top)
        val x2 = camera.screenX(b.left, b.bottom); val y2 = camera.screenY(b.left, b.bottom)
        val x3 = camera.screenX(b.right, b.bottom); val y3 = camera.screenY(b.right, b.bottom)
        val r = Rect(
            floor(minOf(x0, x1, x2, x3) - pad).toInt(),
            floor(minOf(y0, y1, y2, y3) - pad).toInt(),
            ceil(maxOf(x0, x1, x2, x3) + pad).toInt(),
            ceil(maxOf(y0, y1, y2, y3) + pad).toInt(),
        )
        if (!r.intersect(0, 0, viewW, viewH)) r.setEmpty()
        return r
    }

    companion object {
        const val EINK_FRAME_PACE_MS = 32L // ~30 Hz physical EPD ceiling
    }
}
