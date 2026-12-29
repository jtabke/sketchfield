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

    /** Explicit backdrop cache state (keyed by hiddenIds for O(1) drag/eraser). */
    private sealed interface SceneCache {
        data object Stale : SceneCache
        data class Valid(
            val docHash: Int,
            val revision: Long,
            val hiddenIds: Set<Long>,
            val width: Int,
            val height: Int,
            val usesBitmap: Boolean,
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

    private val sceneNode = RenderNode("committedScene")
    private var sceneBitmap: Bitmap? = null
    private var sceneCache: SceneCache = SceneCache.Stale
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
        sceneCache = SceneCache.Stale
        navNode.discardDisplayList()
        navBitmap?.recycle()
        navBitmap = null
        navBackdrop = NavBackdrop.Empty
    }

    fun requestRedraw(bounds: WorldBounds?, camera: Camera, viewW: Int, viewH: Int) {
        if (!viewReady) return
        cancelScheduledRedraw()
        mergeDirty(bounds, camera, viewW, viewH)
        host.invalidate()
    }

    fun scheduleInteractiveRedraw(bounds: WorldBounds?, camera: Camera, viewW: Int, viewH: Int) {
        if (!viewReady) return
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
            valid.hiddenIds == hidden
        if (isUpToDate) return useBitmap

        if (useBitmap) {
            // Discard any stale RenderNode DisplayList so HWUI immediately releases references
            // to individual FillObject masks and only ever caches this single ~18 MB texture.
            sceneNode.discardDisplayList()
            val bmp = obtainBitmap(sceneBitmap, viewW, viewH).also { sceneBitmap = it }
            val rec = Canvas(bmp)
            renderer.drawScene(rec, camera, viewW, viewH, document, paperTone, paperPattern, hidden)
        } else {
            sceneBitmap?.recycle()
            sceneBitmap = null
            sceneNode.setPosition(0, 0, viewW, viewH)
            sceneNode.setUseCompositingLayer(viewW <= 4096 && viewH <= 4096, null)
            val rec = sceneNode.beginRecording(viewW, viewH)
            try {
                renderer.drawScene(rec, camera, viewW, viewH, document, paperTone, paperPattern, hidden)
            } finally {
                sceneNode.endRecording()
            }
        }
        sceneCache = SceneCache.Valid(
            docHash = docHash,
            revision = document.revision,
            hiddenIds = if (hidden.isEmpty()) emptySet() else hidden.toSet(),
            width = viewW,
            height = viewH,
            usesBitmap = useBitmap,
        )
        return useBitmap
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

    private fun projectBounds(b: WorldBounds, camera: Camera, viewW: Int, viewH: Int): Rect {
        val x0 = camera.screenX(b.left, b.top); val y0 = camera.screenY(b.left, b.top)
        val x1 = camera.screenX(b.right, b.top); val y1 = camera.screenY(b.right, b.top)
        val x2 = camera.screenX(b.left, b.bottom); val y2 = camera.screenY(b.left, b.bottom)
        val x3 = camera.screenX(b.right, b.bottom); val y3 = camera.screenY(b.right, b.bottom)
        val pad = 4f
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
