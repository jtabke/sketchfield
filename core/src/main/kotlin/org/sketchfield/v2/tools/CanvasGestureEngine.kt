package org.sketchfield.v2.tools

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt
import org.sketchfield.v2.canvas.Camera

/** Android-free mirror of MotionEvent action types for pure-Kotlin gesture routing. */
enum class PointerAction {
    DOWN,
    POINTER_DOWN,
    MOVE,
    POINTER_UP,
    UP,
    CANCEL,
}

/** Mutually exclusive guide/navigation gesture state owned by [CanvasGestureEngine]. */
sealed interface GuideNavGesture {
    data object Idle : GuideNavGesture

    class RulerDrag1(
        val p0Id: Int,
        var p0X: Double,
        var p0Y: Double,
    ) : GuideNavGesture

    class RulerTransform2(
        val p0Id: Int,
        val p1Id: Int,
        var p0X: Double,
        var p0Y: Double,
        var p1X: Double,
        var p1Y: Double,
    ) : GuideNavGesture

    class SymmetryDrag(
        val pointerId: Int,
        val isStylus: Boolean,
        val grabStartWx: Double,
        val grabStartWy: Double,
        val origAxisX: Double,
        val origAxisY: Double,
    ) : GuideNavGesture

    class FingerTapPending(
        val startMs: Long,
        val startX: Double,
        val startY: Double,
        var maxPointers: Int = 1,
        var moved: Boolean = false,
        var p0Id: Int = -1,
        var p1Id: Int = -1,
        var lastCx: Double = 0.0,
        var lastCy: Double = 0.0,
        var lastDist: Double = 1.0,
        var lastAngle: Double = 0.0,
    ) : GuideNavGesture

    class Navigating(
        val p0Id: Int,
        val p1Id: Int,
        var lastCx: Double,
        var lastCy: Double,
        var lastDist: Double,
        var lastAngle: Double,
        var accumAngle: Double = 0.0,
        var navRawAngleRad: Double,
        var rotationUnlocked: Boolean,
        var navRenderedCam: Camera? = null,
    ) : GuideNavGesture
}

/** Explicit side effects returned by [CanvasGestureEngine] for the host view to execute. */
data class GestureEffect(
    val consumed: Boolean = false,
    val wysiwygContactChanged: Boolean? = null,
    val navChanged: Boolean? = null,
    val interactiveRedraw: Boolean = false,
    val commitSettleRedraw: Boolean = false,
    val rulerClosed: Boolean = false,
    val symmetryClosed: Boolean = false,
    val symmetryRecentered: Boolean = false,
    val twoFingerUndo: Boolean = false,
    val threeFingerRedo: Boolean = false,
    val cameraChanged: Boolean = false,
) {
    companion object {
        val UNHANDLED = GestureEffect(consumed = false)
        val CONSUMED = GestureEffect(consumed = true)
    }
}

/**
 * Pure-Kotlin state machine for floating ruler drags, symmetry handle drags, two-finger
 * pan/pinch/spin navigation (with live cardinal snapping and lift-jitter stabilization), and
 * two/three-finger tap undo/redo.
 */
class CanvasGestureEngine {
    var gesture: GuideNavGesture = GuideNavGesture.Idle
        private set

    val isIdle: Boolean get() = gesture is GuideNavGesture.Idle
    val isNavigating: Boolean get() = gesture is GuideNavGesture.Navigating
    val isFingerTapPending: Boolean get() = gesture is GuideNavGesture.FingerTapPending
    val isRulerActive: Boolean get() = gesture is GuideNavGesture.RulerDrag1 || gesture is GuideNavGesture.RulerTransform2
    val isSymmetryDragging: Boolean get() = gesture is GuideNavGesture.SymmetryDrag

    fun clearFingerTapPending() {
        if (gesture is GuideNavGesture.FingerTapPending) gesture = GuideNavGesture.Idle
    }

    fun markNavFrameRendered(camera: Camera) {
        (gesture as? GuideNavGesture.Navigating)?.navRenderedCam = camera.copy()
    }

    fun cancelRuler(): GestureEffect {
        if (!isRulerActive) return GestureEffect.UNHANDLED
        gesture = GuideNavGesture.Idle
        return GestureEffect(consumed = true, wysiwygContactChanged = false)
    }

    fun cancelSymmetry(): GestureEffect {
        if (!isSymmetryDragging) return GestureEffect.UNHANDLED
        gesture = GuideNavGesture.Idle
        return GestureEffect(consumed = true, wysiwygContactChanged = false)
    }

    fun endNavigationIfActive(camera: Camera, viewW: Int, viewH: Int, density: Float): GestureEffect {
        val nav = gesture as? GuideNavGesture.Navigating ?: return GestureEffect.UNHANDLED
        return finishNav(nav, camera, viewW, viewH, density)
    }

    fun reset(camera: Camera, viewW: Int, viewH: Int, density: Float): GestureEffect = when (val g = gesture) {
        GuideNavGesture.Idle -> GestureEffect.UNHANDLED
        is GuideNavGesture.Navigating -> finishNav(g, camera, viewW, viewH, density)
        is GuideNavGesture.RulerDrag1,
        is GuideNavGesture.RulerTransform2,
        is GuideNavGesture.SymmetryDrag,
        -> {
            gesture = GuideNavGesture.Idle
            GestureEffect(consumed = true, wysiwygContactChanged = false)
        }
        is GuideNavGesture.FingerTapPending -> {
            gesture = GuideNavGesture.Idle
            GestureEffect.CONSUMED
        }
    }

    fun onRulerEvent(
        action: PointerAction,
        actionIndex: Int,
        pointers: List<PointerSample>,
        ruler: RulerGuide,
        angleSnap: Boolean,
        density: Float,
    ): GestureEffect {
        if (pointers.isEmpty() || actionIndex !in pointers.indices) return GestureEffect.UNHANDLED
        when (action) {
            PointerAction.DOWN -> {
                val sample = pointers[0]
                return when (GuideTouchRouter.hitTestRuler(sample, ruler, density)) {
                    RulerHit.Close -> {
                        ruler.visible = false
                        GestureEffect(consumed = true, rulerClosed = true, commitSettleRedraw = true)
                    }
                    RulerHit.GrabBody -> {
                        gesture = GuideNavGesture.RulerDrag1(sample.id, sample.x, sample.y)
                        GestureEffect(consumed = true, wysiwygContactChanged = true)
                    }
                    RulerHit.None -> GestureEffect.UNHANDLED
                }
            }
            PointerAction.POINTER_DOWN -> {
                val sample = pointers[actionIndex]
                val isPalm = GuideTouchRouter.isPalm(sample, density)
                when (val g = gesture) {
                    is GuideNavGesture.RulerDrag1 -> {
                        if (isPalm) return GestureEffect.CONSUMED
                        if (sample.tool == PointerTool.FINGER) {
                            val p0 = pointers.firstOrNull { it.id == g.p0Id }
                            if (p0 != null) {
                                gesture = GuideNavGesture.RulerTransform2(
                                    p0.id, sample.id, p0.x, p0.y, sample.x, sample.y,
                                )
                                return GestureEffect(consumed = true, wysiwygContactChanged = true)
                            }
                        }
                        return GestureEffect.CONSUMED
                    }
                    is GuideNavGesture.RulerTransform2 -> return GestureEffect.CONSUMED
                    else -> {
                        if (isPalm) return GestureEffect.UNHANDLED
                        val nonPalmFingers = pointers.filter {
                            it.tool == PointerTool.FINGER && !GuideTouchRouter.isPalm(it, density)
                        }
                        if (nonPalmFingers.size == 2) {
                            val s0 = nonPalmFingers[0]; val s1 = nonPalmFingers[1]
                            if (ruler.hitTestBody(s0.x, s0.y) || ruler.hitTestBody(s1.x, s1.y)) {
                                gesture = GuideNavGesture.RulerTransform2(s0.id, s1.id, s0.x, s0.y, s1.x, s1.y)
                                return GestureEffect(consumed = true, wysiwygContactChanged = true)
                            }
                        }
                        return when (GuideTouchRouter.hitTestRuler(sample, ruler, density)) {
                            RulerHit.Close -> {
                                ruler.visible = false
                                GestureEffect(consumed = true, rulerClosed = true, commitSettleRedraw = true)
                            }
                            RulerHit.GrabBody -> {
                                gesture = GuideNavGesture.RulerDrag1(sample.id, sample.x, sample.y)
                                GestureEffect(consumed = true, wysiwygContactChanged = true)
                            }
                            RulerHit.None -> GestureEffect.UNHANDLED
                        }
                    }
                }
            }
            PointerAction.MOVE -> {
                when (val g = gesture) {
                    is GuideNavGesture.RulerDrag1 -> {
                        val p0 = pointers.firstOrNull { it.id == g.p0Id }
                        if (p0 != null) {
                            ruler.translate(p0.x - g.p0X, p0.y - g.p0Y)
                            g.p0X = p0.x; g.p0Y = p0.y
                            return GestureEffect(consumed = true, interactiveRedraw = true)
                        }
                        return GestureEffect.CONSUMED
                    }
                    is GuideNavGesture.RulerTransform2 -> {
                        val p0 = pointers.firstOrNull { it.id == g.p0Id }
                        val p1 = pointers.firstOrNull { it.id == g.p1Id }
                        if (p0 != null && p1 != null) {
                            ruler.transformTwoFinger(g.p0X, g.p0Y, g.p1X, g.p1Y, p0.x, p0.y, p1.x, p1.y, snap15 = angleSnap)
                            g.p0X = p0.x; g.p0Y = p0.y; g.p1X = p1.x; g.p1Y = p1.y
                            return GestureEffect(consumed = true, interactiveRedraw = true)
                        }
                        return GestureEffect.CONSUMED
                    }
                    else -> return GestureEffect.UNHANDLED
                }
            }
            PointerAction.UP, PointerAction.POINTER_UP, PointerAction.CANCEL -> {
                val liftedId = pointers[actionIndex].id
                when (val g = gesture) {
                    is GuideNavGesture.RulerDrag1 -> {
                        if (action == PointerAction.UP || action == PointerAction.CANCEL || liftedId == g.p0Id) {
                            gesture = GuideNavGesture.Idle
                            return GestureEffect(consumed = true, wysiwygContactChanged = false, commitSettleRedraw = true)
                        }
                        return GestureEffect.CONSUMED
                    }
                    is GuideNavGesture.RulerTransform2 -> {
                        if (action == PointerAction.UP || action == PointerAction.CANCEL ||
                            liftedId == g.p0Id || liftedId == g.p1Id
                        ) {
                            gesture = GuideNavGesture.Idle
                            return GestureEffect(consumed = true, wysiwygContactChanged = false, commitSettleRedraw = true)
                        }
                        return GestureEffect.CONSUMED
                    }
                    else -> return GestureEffect.UNHANDLED
                }
            }
        }
    }

    fun onSymmetryEvent(
        action: PointerAction,
        actionIndex: Int,
        pointers: List<PointerSample>,
        symmetry: SymmetryGuide,
        targetsProvider: () -> SymmetryControlTargets,
        camera: Camera,
        density: Float,
    ): GestureEffect {
        if (pointers.isEmpty() || actionIndex !in pointers.indices) return GestureEffect.UNHANDLED
        when (action) {
            PointerAction.DOWN, PointerAction.POINTER_DOWN -> {
                val sample = pointers[actionIndex]
                val curDrag = gesture as? GuideNavGesture.SymmetryDrag
                if (curDrag != null) {
                    if (GuideTouchRouter.shouldYieldSymmetryDrag(curDrag.isStylus, sample, pointers.size, density)) {
                        gesture = GuideNavGesture.Idle
                        return GestureEffect(consumed = false, wysiwygContactChanged = false)
                    }
                    return GestureEffect.CONSUMED
                }
                return when (val hit = GuideTouchRouter.hitTestSymmetry(sample, targetsProvider(), symmetry.locked, density)) {
                    is SymmetryHit.GrabHandle -> {
                        gesture = GuideNavGesture.SymmetryDrag(
                            pointerId = sample.id,
                            isStylus = hit.isStylus,
                            grabStartWx = camera.worldX(sample.x, sample.y),
                            grabStartWy = camera.worldY(sample.x, sample.y),
                            origAxisX = symmetry.axisX,
                            origAxisY = symmetry.axisY,
                        )
                        GestureEffect(consumed = true, wysiwygContactChanged = true)
                    }
                    SymmetryHit.Close -> GestureEffect(consumed = true, symmetryClosed = true)
                    SymmetryHit.Recenter -> GestureEffect(consumed = true, symmetryRecentered = true)
                    SymmetryHit.None -> GestureEffect.UNHANDLED
                }
            }
            PointerAction.MOVE -> {
                val g = gesture as? GuideNavGesture.SymmetryDrag ?: return GestureEffect.UNHANDLED
                val p = pointers.firstOrNull { it.id == g.pointerId } ?: return GestureEffect.CONSUMED
                val wx = camera.worldX(p.x, p.y)
                val wy = camera.worldY(p.x, p.y)
                symmetry.axisX = g.origAxisX + (wx - g.grabStartWx)
                symmetry.axisY = g.origAxisY + (wy - g.grabStartWy)
                return GestureEffect(consumed = true, interactiveRedraw = true)
            }
            PointerAction.UP, PointerAction.POINTER_UP, PointerAction.CANCEL -> {
                val g = gesture as? GuideNavGesture.SymmetryDrag ?: return GestureEffect.UNHANDLED
                val liftedId = pointers[actionIndex].id
                if (action != PointerAction.POINTER_UP || liftedId == g.pointerId) {
                    gesture = GuideNavGesture.Idle
                    return GestureEffect(consumed = true, wysiwygContactChanged = false, commitSettleRedraw = true)
                }
                return GestureEffect.CONSUMED
            }
        }
    }

    fun onFingerEvent(
        action: PointerAction,
        actionIndex: Int,
        eventTimeMs: Long,
        lastStylusUpMs: Long,
        pointers: List<PointerSample>,
        camera: Camera,
        rotationLocked: Boolean,
        viewW: Int,
        viewH: Int,
        density: Float,
    ): GestureEffect {
        if (pointers.isEmpty()) return GestureEffect.CONSUMED
        if (GuideTouchRouter.hasPalm(pointers, density)) {
            return when (val g = gesture) {
                is GuideNavGesture.Navigating -> finishNav(g, camera, viewW, viewH, density)
                is GuideNavGesture.FingerTapPending -> {
                    gesture = GuideNavGesture.Idle
                    GestureEffect.CONSUMED
                }
                else -> GestureEffect.CONSUMED
            }
        }
        when (action) {
            PointerAction.DOWN -> {
                val p0 = pointers[0]
                gesture = GuideNavGesture.FingerTapPending(
                    startMs = eventTimeMs,
                    startX = p0.x,
                    startY = p0.y,
                )
            }
            PointerAction.POINTER_DOWN -> {
                val pending = (gesture as? GuideNavGesture.FingerTapPending) ?: run {
                    if (gesture is GuideNavGesture.Idle) {
                        val p0 = pointers[0]
                        GuideNavGesture.FingerTapPending(eventTimeMs, p0.x, p0.y).also { gesture = it }
                    } else null
                } ?: return GestureEffect.CONSUMED
                pending.maxPointers = maxOf(pending.maxPointers, pointers.size)
                if (pointers.size == 2) {
                    val p0 = pointers[0]; val p1 = pointers[1]
                    pending.p0Id = p0.id; pending.p1Id = p1.id
                    pending.lastCx = (p0.x + p1.x) * 0.5
                    pending.lastCy = (p0.y + p1.y) * 0.5
                    pending.lastDist = hypot(p1.x - p0.x, p1.y - p0.y).coerceAtLeast(1.0)
                    pending.lastAngle = atan2(p1.y - p0.y, p1.x - p0.x)
                }
            }
            PointerAction.MOVE -> {
                when (val g = gesture) {
                    is GuideNavGesture.FingerTapPending -> {
                        if (pointers.size == 1) {
                            val p0 = pointers[0]
                            if (hypot(p0.x - g.startX, p0.y - g.startY) > 16.0 * density) {
                                g.moved = true
                            }
                        } else if (pointers.size >= 2) {
                            val p0 = pointers.firstOrNull { it.id == g.p0Id }
                            val p1 = pointers.firstOrNull { it.id == g.p1Id }
                            if (p0 != null && p1 != null) {
                                val cx = (p0.x + p1.x) * 0.5
                                val cy = (p0.y + p1.y) * 0.5
                                val dist = hypot(p1.x - p0.x, p1.y - p0.y).coerceAtLeast(1.0)
                                val ang = atan2(p1.y - p0.y, p1.x - p0.x)
                                val dAng = wrapAngleDelta(ang - g.lastAngle)
                                val moveDelta = hypot(cx - g.lastCx, cy - g.lastCy)
                                val distDelta = abs(dist - g.lastDist)
                                if (moveDelta > 9.0 * density || distDelta > 9.0 * density || abs(dAng) > 0.06) {
                                    val nav = GuideNavGesture.Navigating(
                                        p0Id = g.p0Id,
                                        p1Id = g.p1Id,
                                        lastCx = g.lastCx,
                                        lastCy = g.lastCy,
                                        lastDist = g.lastDist,
                                        lastAngle = g.lastAngle,
                                        navRawAngleRad = camera.angleRad,
                                        rotationUnlocked = abs(camera.angleRad) > 0.01,
                                    )
                                    gesture = nav
                                    applyNavMove(nav, cx, cy, dist, ang, dAng, camera, rotationLocked, density)
                                    return GestureEffect(consumed = true, navChanged = true, interactiveRedraw = true)
                                }
                            }
                        }
                    }
                    is GuideNavGesture.Navigating -> {
                        if (pointers.size >= 2) {
                            val p0 = pointers.firstOrNull { it.id == g.p0Id }
                            val p1 = pointers.firstOrNull { it.id == g.p1Id }
                            if (p0 != null && p1 != null) {
                                val cx = (p0.x + p1.x) * 0.5
                                val cy = (p0.y + p1.y) * 0.5
                                val dist = hypot(p1.x - p0.x, p1.y - p0.y).coerceAtLeast(1.0)
                                val ang = atan2(p1.y - p0.y, p1.x - p0.x)
                                val dAng = wrapAngleDelta(ang - g.lastAngle)
                                val moved = applyNavMove(g, cx, cy, dist, ang, dAng, camera, rotationLocked, density)
                                return GestureEffect(consumed = true, interactiveRedraw = moved)
                            }
                        }
                    }
                    else -> Unit
                }
            }
            PointerAction.POINTER_UP -> {
                val nav = gesture as? GuideNavGesture.Navigating ?: return GestureEffect.CONSUMED
                val liftedId = pointers.getOrNull(actionIndex)?.id ?: -1
                if (liftedId == nav.p0Id || liftedId == nav.p1Id || pointers.size <= 2) {
                    return finishNav(nav, camera, viewW, viewH, density)
                }
            }
            PointerAction.UP -> {
                return when (val g = gesture) {
                    is GuideNavGesture.FingerTapPending -> {
                        gesture = GuideNavGesture.Idle
                        val dur = eventTimeMs - g.startMs
                        val afterStylus = eventTimeMs - lastStylusUpMs
                        if (!g.moved && dur < 320L && afterStylus > 250L) {
                            when (g.maxPointers) {
                                2 -> GestureEffect(consumed = true, twoFingerUndo = true)
                                3 -> GestureEffect(consumed = true, threeFingerRedo = true)
                                else -> GestureEffect.CONSUMED
                            }
                        } else {
                            GestureEffect.CONSUMED
                        }
                    }
                    is GuideNavGesture.Navigating -> finishNav(g, camera, viewW, viewH, density)
                    else -> GestureEffect.CONSUMED
                }
            }
            PointerAction.CANCEL -> {
                return when (val g = gesture) {
                    is GuideNavGesture.Navigating -> finishNav(g, camera, viewW, viewH, density)
                    is GuideNavGesture.FingerTapPending -> {
                        gesture = GuideNavGesture.Idle
                        GestureEffect.CONSUMED
                    }
                    else -> GestureEffect.CONSUMED
                }
            }
        }
        return GestureEffect.CONSUMED
    }

    private fun wrapAngleDelta(delta: Double): Double {
        var dAng = delta
        while (dAng > PI) dAng -= 2.0 * PI
        while (dAng < -PI) dAng += 2.0 * PI
        return dAng
    }

    private fun applyNavMove(
        nav: GuideNavGesture.Navigating,
        cx: Double,
        cy: Double,
        dist: Double,
        ang: Double,
        dAng: Double,
        camera: Camera,
        rotationLocked: Boolean,
        density: Float,
    ): Boolean {
        val applied = dist >= 32.0 * density
        if (applied) {
            camera.panScreen(cx - nav.lastCx, cy - nav.lastCy)
            val factor = (dist / nav.lastDist).coerceIn(0.5, 2.0)
            val appliedRot = if (rotationLocked) 0.0 else {
                nav.accumAngle += dAng
                if (!nav.rotationUnlocked && abs(nav.accumAngle) > Math.toRadians(4.0)) {
                    nav.rotationUnlocked = true
                    nav.navRawAngleRad = camera.angleRad
                }
                if (nav.rotationUnlocked) {
                    nav.navRawAngleRad += dAng
                    val q = (nav.navRawAngleRad / (PI * 0.5)).roundToInt() * (PI * 0.5)
                    val snapped = if (abs(nav.navRawAngleRad - q) < Math.toRadians(3.0)) q else nav.navRawAngleRad
                    val target = if (abs(snapped) < 1e-4) 0.0 else snapped
                    target - camera.angleRad
                } else 0.0
            }
            camera.zoomAround(cx, cy, factor, appliedRot)
            if (abs(camera.angleRad) < 1e-4) camera.angleRad = 0.0
        }
        nav.lastCx = cx; nav.lastCy = cy; nav.lastDist = dist; nav.lastAngle = ang
        return applied
    }

    private fun finishNav(
        nav: GuideNavGesture.Navigating,
        camera: Camera,
        viewW: Int,
        viewH: Int,
        density: Float,
    ): GestureEffect {
        gesture = GuideNavGesture.Idle
        // If the unrendered tail delta in the final <32 ms of finger lift is tiny capacitive
        // pad-roll jitter, lock onto the exact last rendered frame so the canvas NEVER shifts
        // after you let go.
        val lastDrawn = nav.navRenderedCam
        if (lastDrawn != null && viewW > 0 && viewH > 0) {
            val cx = viewW * 0.5; val cy = viewH * 0.5
            val oldWx = lastDrawn.worldX(cx, cy); val oldWy = lastDrawn.worldY(cx, cy)
            val shiftPx = hypot(
                (camera.screenX(oldWx, oldWy) - cx).toDouble(),
                (camera.screenY(oldWx, oldWy) - cy).toDouble(),
            )
            val scaleRatio = abs(camera.scale / lastDrawn.scale - 1.0)
            val angleDelta = abs(camera.angleRad - lastDrawn.angleRad)
            if (shiftPx < 8.0 * density && scaleRatio < 0.02 && angleDelta < Math.toRadians(1.2)) {
                camera.left = lastDrawn.left
                camera.top = lastDrawn.top
                camera.scale = lastDrawn.scale
                camera.angleRad = lastDrawn.angleRad
            }
        }
        return GestureEffect(
            consumed = true,
            navChanged = false,
            cameraChanged = true,
            commitSettleRedraw = true,
        )
    }
}
