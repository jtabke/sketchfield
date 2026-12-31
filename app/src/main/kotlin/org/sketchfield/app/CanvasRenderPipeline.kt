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
import org.sketchfield.v2.canvas.BackdropCachePlanner
import org.sketchfield.v2.canvas.Camera
import org.sketchfield.v2.canvas.NavBackdropPolicy
import org.sketchfield.v2.canvas.PaperPattern
import org.sketchfield.v2.canvas.PaperTone
import org.sketchfield.v2.document.SceneDocument
import org.sketchfield.v2.document.WorldBounds

/**
 * Android execution layer for committed scene & navigation backdrops, dirty-region tracking,
 * unified vsync-aligned 60 Hz E Ink frame pacing ([EINK_FRAME_PACE_MS]), and deterministic
 * [FastInkBridge.FrameSignal] generation. All cache-invalidation decisions live in pure-Kotlin
 * [BackdropCachePlanner].
 */
internal class CanvasRenderPipeline(
    private val host: View,
    private val renderer: StrokeRenderer,
) {
    /** Explicit pending screen-space invalidation region for the next frame's EPD signal. */
    private sealed interface DirtyRegion {
        data object Clean : DirtyRegion
        data class Partial(val rect: Rect) : DirtyRegion
        data object Full : DirtyRegion
    }

    /** Explicit vsync-aligned EPD frame-pacing state. */
    private enum class PaceState { IDLE, PENDING }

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
    private var activePaceIntervalMs = EINK_FRAME_PACE_MS
    private var paceState: PaceState = PaceState.IDLE
    private val pacedRedrawRunnable: Runnable = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            if (now - lastPacedRedrawMs < activePaceIntervalMs - 4L) {
                host.postOnAnimation(this)
                return
            }
            paceState = PaceState.IDLE
            lastPacedRedrawMs = now
            host.invalidate()
        }
    }

    private val planner = BackdropCachePlanner()
    private val sceneNode = RenderNode("committedScene")
    private var sceneBitmap: Bitmap? = null
    private var sceneCanvas: Canvas? = null
    private var fillBackdropBitmap: Bitmap? = null
    private var fillBackdropCanvas: Canvas? = null
    private val navNode = RenderNode("navBackdrop")
    private var navBitmap: Bitmap? = null
    private var navBackdrop: NavBackdrop = NavBackdrop.Empty
    private val backdropPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var dirtyRegion: DirtyRegion = DirtyRegion.Full

    fun invalidateScene(clearNavBackdrop: Boolean = false) {
        planner.invalidateScene()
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

    fun trimMemory(dropScene: Boolean = false) {
        navNode.discardDisplayList()
        navBitmap?.recycle()
        navBitmap = null
        navBackdrop = NavBackdrop.Empty
        if (dropScene) {
            planner.reset()
            sceneNode.discardDisplayList()
            sceneBitmap?.recycle()
            sceneBitmap = null
            sceneCanvas = null
            fillBackdropBitmap?.recycle()
            fillBackdropBitmap = null
            fillBackdropCanvas = null
        }
    }

    fun release() {
        cancelScheduledRedraw()
        trimMemory(dropScene = true)
    }

    fun requestRedraw(bounds: WorldBounds?, camera: Camera, viewW: Int, viewH: Int) {
        if (!viewReady) return
        cancelScheduledRedraw()
        planner.recordDamage(bounds)
        mergeDirty(bounds, camera, viewW, viewH)
        host.invalidate()
    }

    fun scheduleInteractiveRedraw(
        bounds: WorldBounds?,
        camera: Camera,
        viewW: Int,
        viewH: Int,
        fastCursorOnly: Boolean = false,
    ) {
        if (!viewReady) return
        if (bounds != null) planner.recordDamage(bounds)
        mergeDirty(bounds, camera, viewW, viewH)
        val intervalMs = if (fastCursorOnly) 16L else EINK_FRAME_PACE_MS
        activePaceIntervalMs = intervalMs
        val now = SystemClock.uptimeMillis()
        val elapsed = now - lastPacedRedrawMs
        if (elapsed >= intervalMs) {
            cancelScheduledRedraw()
            lastPacedRedrawMs = now
            host.invalidate()
        } else if (paceState == PaceState.IDLE) {
            paceState = PaceState.PENDING
            host.postOnAnimation(pacedRedrawRunnable)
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
            val totalBounds = document.cachedTotalBounds()?.expand(24.0)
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
        if (!canvas.isHardwareAccelerated) {
            renderer.drawScene(canvas, camera, viewW, viewH, document, paperTone, paperPattern, hidden)
            return
        }
        val useBitmap = executeScenePlan(camera, viewW, viewH, document, paperTone, paperPattern, hidden)
        if (useBitmap) {
            sceneBitmap?.let { canvas.drawBitmap(it, 0f, 0f, null) }
        } else {
            canvas.drawRenderNode(sceneNode)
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
        val useBitmap = document.hasFills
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
            renderer.drawScene(Canvas(bmp), spec.captureCam, spec.texW, spec.texH, document, paperTone, paperPattern)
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

    private fun executeScenePlan(
        camera: Camera,
        viewW: Int,
        viewH: Int,
        document: SceneDocument,
        paperTone: PaperTone,
        paperPattern: PaperPattern,
        hidden: Set<Long>,
    ): Boolean {
        val hasFills = document.hasFills
        val backingReady = if (hasFills) {
            val b = sceneBitmap
            b != null && !b.isRecycled && b.width == viewW && b.height == viewH
        } else {
            sceneNode.hasDisplayList()
        }
        val plan = planner.plan(
            docHash = System.identityHashCode(document),
            document = document,
            camera = camera,
            viewW = viewW,
            viewH = viewH,
            paperTone = paperTone,
            paperPattern = paperPattern,
            hidden = hidden,
            backingReady = backingReady,
        )
        return when (plan) {
            is BackdropCachePlanner.BackdropPlan.Reuse -> plan.usesBitmap
            BackdropCachePlanner.BackdropPlan.RecordVectorNode -> {
                sceneBitmap?.recycle(); sceneBitmap = null; sceneCanvas = null
                fillBackdropBitmap?.recycle(); fillBackdropBitmap = null; fillBackdropCanvas = null
                sceneNode.setPosition(0, 0, viewW, viewH)
                sceneNode.setUseCompositingLayer(viewW <= 4096 && viewH <= 4096, null)
                val rec = sceneNode.beginRecording(viewW, viewH)
                try {
                    renderer.drawScene(rec, camera, viewW, viewH, document, paperTone, paperPattern, hidden)
                } finally {
                    sceneNode.endRecording()
                }
                false
            }
            is BackdropCachePlanner.BackdropPlan.AppendTopStrokes -> {
                sceneNode.discardDisplayList()
                val rec = obtainSceneCanvas(viewW, viewH)
                val objs = document.objects
                for (idx in plan.startIndex until plan.endIndexExclusive) {
                    renderer.drawCommittedObject(rec, objs[idx], camera, paperTone)
                }
                true
            }
            is BackdropCachePlanner.BackdropPlan.CompositeLowerAndTop -> {
                sceneNode.discardDisplayList()
                val (fillBmp, fillCanvas) = obtainFillBackdropCanvas(viewW, viewH)
                if (plan.updateLowerBackdrop) {
                    drawClippedOrFull(fillCanvas, plan.lowerClipWorld, camera, viewW, viewH) { c, clipWorld ->
                        renderer.drawScene(
                            c, camera, viewW, viewH, document, paperTone, paperPattern, hidden,
                            clipWorldBounds = clipWorld,
                            onlyBackdropBeforeTopStrokes = true,
                        )
                    }
                }
                val sceneC = obtainSceneCanvas(viewW, viewH)
                drawClippedOrFull(sceneC, plan.topClipWorld, camera, viewW, viewH) { c, clipWorld ->
                    c.drawBitmap(fillBmp, 0f, 0f, null)
                    renderer.drawScene(
                        c, camera, viewW, viewH, document, paperTone, paperPattern, hidden,
                        clipWorldBounds = clipWorld,
                        onlyTopLayerNonFills = true,
                    )
                }
                true
            }
            is BackdropCachePlanner.BackdropPlan.RedrawBitmap -> {
                sceneNode.discardDisplayList()
                val sceneC = obtainSceneCanvas(viewW, viewH)
                drawClippedOrFull(sceneC, plan.clipWorld, camera, viewW, viewH) { c, clipWorld ->
                    renderer.drawScene(
                        c, camera, viewW, viewH, document, paperTone, paperPattern, hidden,
                        clipWorldBounds = clipWorld,
                    )
                }
                true
            }
        }
    }

    private fun drawClippedOrFull(
        canvas: Canvas,
        damage: WorldBounds?,
        camera: Camera,
        viewW: Int,
        viewH: Int,
        draw: (Canvas, WorldBounds?) -> Unit,
    ) {
        if (damage == null) {
            draw(canvas, null)
            return
        }
        val clip = projectBounds(damage, camera, viewW, viewH, pad = 12f)
        if (clip.isEmpty) return
        canvas.save()
        canvas.clipRect(clip)
        try {
            draw(canvas, damage.expand(12.0 / camera.scale.coerceAtLeast(0.05)))
        } finally {
            canvas.restore()
        }
    }

    private fun obtainSceneCanvas(w: Int, h: Int): Canvas {
        val prev = sceneBitmap
        val bmp = obtainBitmap(prev, w, h)
        sceneBitmap = bmp
        val existing = sceneCanvas
        if (bmp === prev && existing != null) return existing
        return Canvas(bmp).also { sceneCanvas = it }
    }

    private fun obtainFillBackdropCanvas(w: Int, h: Int): Pair<Bitmap, Canvas> {
        val prev = fillBackdropBitmap
        val bmp = obtainBitmap(prev, w, h)
        fillBackdropBitmap = bmp
        val existing = fillBackdropCanvas
        val canvas = if (bmp === prev && existing != null) existing else Canvas(bmp).also { fillBackdropCanvas = it }
        return bmp to canvas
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
        const val EINK_FRAME_PACE_MS = 32L // ~30 Hz physical EPD ceiling (vsync-aligned via postOnAnimation)
    }
}
