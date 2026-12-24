package org.sketchfield.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.view.InputDevice
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import org.sketchfield.platform.android.FastInkBridge
import org.sketchfield.platform.android.StrokeRenderer
import org.sketchfield.platform.android.TiledSceneCache
import org.sketchfield.v2.canvas.Camera
import org.sketchfield.v2.canvas.PaperPattern
import org.sketchfield.v2.canvas.PaperTone
import org.sketchfield.v2.document.SceneDocument
import org.sketchfield.v2.document.WorldBounds
import org.sketchfield.v2.ink.InputPoint
import org.sketchfield.v2.ink.PackedSamples
import org.sketchfield.v2.ink.PaletteColor
import org.sketchfield.v2.ink.ProductBrush
import org.sketchfield.v2.tools.CanvasTool
import org.sketchfield.v2.tools.EraserTool
import org.sketchfield.v2.tools.FreehandTool
import org.sketchfield.v2.tools.ToolState

/**
 * Clean v2 SurfaceView canvas combining:
 * - Zero-flash BOOX TouchHelper raw ink (~15 ms) for opaque brushes on white paper
 * - O(1) 512x512 TiledSceneCache + regional ANIMATION_QUALITY BSR updates for WYSIWYG Marker,
 *   White highlights, Wacom tilt Pencil shading, and Eraser
 * - Two-finger pan/pinch-zoom (with BOOX ANIMATION_X) + 2-finger tap Undo / 3-finger tap Redo
 */
class SketchCanvasView(
    context: Context,
    private val fastInk: FastInkBridge,
) : SurfaceView(context), SurfaceHolder.Callback {

    val camera = Camera()
    val renderer = StrokeRenderer()
    val tileCache = TiledSceneCache(renderer)
    private val freehandTool = FreehandTool()
    private val eraserTool = EraserTool()

    var document: SceneDocument = SceneDocument()
        set(value) {
            field = value
            tileCache.clear()
            fastInk.onExternalSceneEdit(null)
            requestRedraw(null)
            syncFastInk()
        }

    var toolState: ToolState = ToolState()
        set(value) {
            val toneChanged = field.paperTone != value.paperTone
            field = value
            if (toneChanged) {
                tileCache.clear()
                requestRedraw(null)
            }
            syncFastInk()
        }

    var paperPattern: PaperPattern = PaperPattern.NONE
        set(value) {
            if (field != value) {
                field = value
                tileCache.clear()
                fastInk.onExternalSceneEdit(null)
                requestRedraw(null)
            }
        }

    var onDocumentMutated: (() -> Unit)? = null
    var onCameraChanged: (() -> Unit)? = null
    var onTwoFingerUndo: (() -> Unit)? = null
    var onThreeFingerRedo: (() -> Unit)? = null

    private var surfaceReady = false
    private var activeTool: CanvasTool? = null
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var activeToolType = MotionEvent.TOOL_TYPE_UNKNOWN

    // Two-finger pan/pinch + multi-finger tap state
    private var navActive = false
    private var navP0Id = MotionEvent.INVALID_POINTER_ID
    private var navP1Id = MotionEvent.INVALID_POINTER_ID
    private var navLastCx = 0.0
    private var navLastCy = 0.0
    private var navLastDist = 1.0
    private var navLastAngle = 0.0

    private var tapCountMax = 0
    private var tapStartMs = 0L
    private var tapMoved = false
    private var tapStartX = 0f
    private var tapStartY = 0f
    private var lastStylusUpMs = 0L

    private var frameQueued = false
    private var dirtyFull = true
    private val dirtyRect = Rect()

    private val postFrame = Runnable {
        frameQueued = false
        renderSurface()
    }

    init {
        holder.setFormat(PixelFormat.RGBA_8888)
        holder.addCallback(this)
        fastInk.bind(this, object : FastInkBridge.Callbacks {
            override fun onRawStrokeCommitted(brush: ProductBrush, color: PaletteColor, widthScale: Float, samples: PackedSamples) {
                val added = document.addStroke(brush, color, widthScale, samples)
                if (added != null) {
                    tileCache.invalidate(added.bounds)
                    onDocumentMutated?.invoke()
                }
            }

            override fun onRequestRepaint(bounds: WorldBounds?) {
                requestRedraw(bounds)
            }
        })
    }

    fun onHostResumed(resumed: Boolean) = fastInk.onResumed(resumed)
    fun onOverlayVisible(visible: Boolean) = fastInk.onOverlayVisible(visible)
    fun fullRefresh() = fastInk.fullRefresh(this)

    fun notifyExternalEdit(damage: WorldBounds? = document.lastDamageBounds) {
        tileCache.invalidate(damage)
        fastInk.onExternalSceneEdit(damage)
        requestRedraw(damage)
        onDocumentMutated?.invoke()
    }

    fun fitToContent() {
        val total = document.snapshot().totalBounds()
        if (total != null && width > 0 && height > 0) {
            camera.fitBounds(total, width, height)
        } else {
            camera.left = 0.0; camera.top = 0.0; camera.scale = 1.0; camera.angleRad = 0.0
        }
        onCameraChanged?.invoke()
        fastInk.onExternalSceneEdit(null)
        requestRedraw(null)
    }

    fun resetZoom() {
        if (width <= 0 || height <= 0) return
        val cx = width * 0.5; val cy = height * 0.5
        val wx = camera.worldX(cx, cy); val wy = camera.worldY(cx, cy)
        camera.scale = 1.0; camera.angleRad = 0.0
        camera.left = wx - cx; camera.top = wy - cy
        onCameraChanged?.invoke()
        fastInk.onExternalSceneEdit(null)
        requestRedraw(null)
    }

    fun syncFastInk() {
        fastInk.onToolStateChanged(toolState, camera, document)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (Build.VERSION.SDK_INT >= 30) requestUnbufferedDispatch(InputDevice.SOURCE_CLASS_POINTER)
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        fastInk.onWindowFocus(hasWindowFocus)
    }

    override fun surfaceCreated(holder: SurfaceHolder) = Unit

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        surfaceReady = width > 0 && height > 0
        requestRedraw(null)
        syncFastInk()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        removeCallbacks(postFrame)
        frameQueued = false
        fastInk.release()
        tileCache.clear()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val idx = event.actionIndex

        // Let BOOX TouchHelper own eligible opaque stylus strokes at ~15 ms with zero lift flash.
        if (activeTool == null && !navActive && fastInk.dispatchTouch(event, toolState, camera, document)) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP) {
                lastStylusUpMs = event.eventTime
            }
            return true
        }

        // Two/three-finger navigation and tap Undo/Redo (fingers only).
        val allFingers = (0 until event.pointerCount).all { event.getToolType(it) == MotionEvent.TOOL_TYPE_FINGER }
        if (activeTool == null && allFingers) {
            handleFingerGesture(event)
            return true
        }

        // Stylus WYSIWYG path (Copic Marker, White Highlights, Tilted Pencil, Eraser, non-white paper, non-BOOX).
        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val tt = event.getToolType(idx)
                if (activePointerId == MotionEvent.INVALID_POINTER_ID &&
                    (tt == MotionEvent.TOOL_TYPE_STYLUS || tt == MotionEvent.TOOL_TYPE_ERASER)) {
                    if (navActive) endNav()
                    activePointerId = event.getPointerId(idx)
                    activeToolType = tt
                    val isEraser = toolState.eraserMode || tt == MotionEvent.TOOL_TYPE_ERASER ||
                        (event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0
                    val tool: CanvasTool = if (isEraser) eraserTool else freehandTool
                    activeTool = tool
                    val pt = sampleFrom(event, idx)
                    val dmg = tool.onDown(pt, toolState, camera, document)
                    if (dmg != null) requestRedraw(dmg)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val tool = activeTool ?: return true
                val pi = event.findPointerIndex(activePointerId)
                if (pi < 0) return true
                var dmg: WorldBounds? = null
                for (h in 0 until event.historySize) {
                    val pt = sampleFromHistory(event, pi, h)
                    val d = tool.onMove(pt, toolState, camera, document)
                    if (d != null) dmg = dmg?.union(d) ?: d
                }
                val cur = sampleFrom(event, pi)
                val d = tool.onMove(cur, toolState, camera, document)
                if (d != null) dmg = dmg?.union(d) ?: d
                if (dmg != null) requestRedraw(dmg)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val tool = activeTool ?: return true
                if (event.getPointerId(idx) == activePointerId) {
                    val pt = sampleFrom(event, idx)
                    val before = document.revision
                    val dmg = tool.onUp(pt, toolState, camera, document)
                    activeTool = null
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    lastStylusUpMs = event.eventTime
                    if (document.revision != before) {
                        tileCache.invalidate(dmg)
                        onDocumentMutated?.invoke()
                    }
                    requestRedraw(dmg)
                    syncFastInk()
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                val dmg = activeTool?.onCancel()
                activeTool = null
                activePointerId = MotionEvent.INVALID_POINTER_ID
                if (dmg != null) requestRedraw(dmg)
                if (navActive) endNav()
            }
        }
        return true
    }

    private fun handleFingerGesture(event: MotionEvent) {
        val action = event.actionMasked
        val d = resources.displayMetrics.density
        // Reject broad palm contacts.
        for (i in 0 until event.pointerCount) {
            if (event.getTouchMajor(i) >= 48f * d) {
                tapCountMax = 0
                if (navActive) endNav()
                return
            }
        }
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                tapCountMax = 1
                tapStartMs = event.eventTime
                tapMoved = false
                tapStartX = event.getX(0); tapStartY = event.getY(0)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                tapCountMax = maxOf(tapCountMax, event.pointerCount)
                if (event.pointerCount == 2 && !navActive) {
                    navP0Id = event.getPointerId(0); navP1Id = event.getPointerId(1)
                    val x0 = event.getX(0).toDouble(); val y0 = event.getY(0).toDouble()
                    val x1 = event.getX(1).toDouble(); val y1 = event.getY(1).toDouble()
                    navLastCx = (x0 + x1) * 0.5; navLastCy = (y0 + y1) * 0.5
                    navLastDist = hypot(x1 - x0, y1 - y0).coerceAtLeast(1.0)
                    navLastAngle = atan2(y1 - y0, x1 - x0)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount == 1 && !navActive) {
                    if (hypot((event.getX(0) - tapStartX).toDouble(), (event.getY(0) - tapStartY).toDouble()) > 16.0 * d) {
                        tapMoved = true
                    }
                } else if (event.pointerCount >= 2) {
                    val i0 = event.findPointerIndex(navP0Id)
                    val i1 = event.findPointerIndex(navP1Id)
                    if (i0 >= 0 && i1 >= 0) {
                        val x0 = event.getX(i0).toDouble(); val y0 = event.getY(i0).toDouble()
                        val x1 = event.getX(i1).toDouble(); val y1 = event.getY(i1).toDouble()
                        val cx = (x0 + x1) * 0.5; val cy = (y0 + y1) * 0.5
                        val dist = hypot(x1 - x0, y1 - y0).coerceAtLeast(1.0)
                        val moveDelta = hypot(cx - navLastCx, cy - navLastCy)
                        val distDelta = kotlin.math.abs(dist - navLastDist)
                        if (!navActive && (moveDelta > 10.0 * d || distDelta > 10.0 * d)) {
                            tapMoved = true
                            navActive = true
                            fastInk.onNavigationChanged(true, this)
                        }
                        if (navActive) {
                            camera.panScreen(cx - navLastCx, cy - navLastCy)
                            val factor = (dist / navLastDist).coerceIn(0.5, 2.0)
                            camera.zoomAround(cx, cy, factor)
                            navLastCx = cx; navLastCy = cy; navLastDist = dist
                            onCameraChanged?.invoke()
                            requestRedraw(null)
                        }
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                val dur = event.eventTime - tapStartMs
                val afterStylus = event.eventTime - lastStylusUpMs
                if (!navActive && !tapMoved && dur < 320L && afterStylus > 250L) {
                    when (tapCountMax) {
                        2 -> onTwoFingerUndo?.invoke()
                        3 -> onThreeFingerRedo?.invoke()
                    }
                }
                tapCountMax = 0
                if (navActive) endNav()
            }
            MotionEvent.ACTION_CANCEL -> {
                tapCountMax = 0
                if (navActive) endNav()
            }
        }
    }

    private fun endNav() {
        navActive = false
        navP0Id = MotionEvent.INVALID_POINTER_ID
        navP1Id = MotionEvent.INVALID_POINTER_ID
        fastInk.onNavigationChanged(false, this)
        requestRedraw(null)
    }

    private fun sampleFrom(e: MotionEvent, pointerIdx: Int): InputPoint {
        val sx = e.getX(pointerIdx).toDouble()
        val sy = e.getY(pointerIdx).toDouble()
        val rawP = e.getPressure(pointerIdx).coerceIn(0f, 1f)
        val tilt = e.getAxisValue(MotionEvent.AXIS_TILT, pointerIdx).coerceIn(0f, 1.57f)
        return InputPoint(camera.worldX(sx, sy), camera.worldY(sx, sy), e.eventTime, toolState.pressureFeel.calibrate(rawP), tilt)
    }

    private fun sampleFromHistory(e: MotionEvent, pointerIdx: Int, histIdx: Int): InputPoint {
        val sx = e.getHistoricalX(pointerIdx, histIdx).toDouble()
        val sy = e.getHistoricalY(pointerIdx, histIdx).toDouble()
        val rawP = e.getHistoricalPressure(pointerIdx, histIdx).coerceIn(0f, 1f)
        val tilt = e.getHistoricalAxisValue(MotionEvent.AXIS_TILT, pointerIdx, histIdx).coerceIn(0f, 1.57f)
        return InputPoint(camera.worldX(sx, sy), camera.worldY(sx, sy), e.getHistoricalEventTime(histIdx), toolState.pressureFeel.calibrate(rawP), tilt)
    }

    fun requestRedraw(bounds: WorldBounds?) {
        if (!surfaceReady) return
        if (bounds == null) {
            dirtyFull = true
        } else if (!dirtyFull) {
            val r = projectBounds(bounds)
            if (!r.isEmpty) dirtyRect.union(r)
        }
        if (!frameQueued) {
            frameQueued = true
            postOnAnimation(postFrame)
        }
    }

    private fun projectBounds(b: WorldBounds): Rect {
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
        if (!r.intersect(0, 0, width, height)) r.setEmpty()
        return r
    }

    private fun renderSurface() {
        if (!surfaceReady || width <= 0 || height <= 0) return
        if (!dirtyFull && dirtyRect.isEmpty) return
        val reqRect = if (dirtyFull) null else Rect(dirtyRect)
        dirtyFull = false
        dirtyRect.setEmpty()

        val lockRect = reqRect?.let { Rect(it) }
        val canvas = try { holder.lockCanvas(lockRect) } catch (_: Exception) { null } ?: return
        try {
            tileCache.drawCommitted(
                target = canvas,
                camera = camera,
                viewW = width,
                viewH = height,
                doc = document,
                tone = toolState.paperTone,
                pattern = paperPattern,
                hiddenIds = eraserTool.pendingRemovedIds,
            )
            if (freehandTool.active) {
                renderer.drawDraft(
                    canvas = canvas,
                    points = freehandTool.draftPoints,
                    brush = freehandTool.draftBrush,
                    color = freehandTool.draftColor,
                    widthScale = freehandTool.draftWidthScale,
                    camera = camera,
                    tone = toolState.paperTone,
                )
            }
        } finally {
            try { holder.unlockCanvasAndPost(canvas) } catch (_: Exception) { }
        }
        if (navActive) {
            fastInk.onNavigationFrame(this)
        } else {
            fastInk.onWysiwygFramePosted(this, reqRect, activeContact = activeTool != null)
        }
    }
}
