package org.sketchfield.v2.tools

import kotlin.math.hypot

/** Pure-Kotlin pointer tool kind (Android-free mirror of MotionEvent.TOOL_TYPE_*). */
enum class PointerTool {
    FINGER,
    STYLUS,
    ERASER,
    OTHER,
}

/** Lightweight pointer sample for pure-Kotlin gesture & overlay hit-test routing. */
data class PointerSample(
    val id: Int,
    val x: Double,
    val y: Double,
    val tool: PointerTool,
    val touchMajorPx: Double = 0.0,
)

/** Screen-space hit targets for the symmetry overlay controls (Android-free). */
sealed interface SymmetryControlTargets {
    data class OnAxis(
        val hx: Double,
        val hy: Double,
        val closeX: Double,
        val closeY: Double,
    ) : SymmetryControlTargets

    data class OffScreenPill(
        val recenterLeft: Double,
        val recenterTop: Double,
        val recenterRight: Double,
        val recenterBottom: Double,
        val closeLeft: Double,
        val closeTop: Double,
        val closeRight: Double,
        val closeBottom: Double,
    ) : SymmetryControlTargets
}

/** Result of hit-testing a pointer against the symmetry overlay controls. */
sealed interface SymmetryHit {
    data object None : SymmetryHit
    data class GrabHandle(val isStylus: Boolean) : SymmetryHit
    data object Close : SymmetryHit
    data object Recenter : SymmetryHit
}

/** Result of hit-testing a pointer against the floating straightedge ruler. */
sealed interface RulerHit {
    data object None : RulerHit
    data object Close : RulerHit
    data object GrabBody : RulerHit
}

/**
 * Pure-Kotlin palm filter and overlay control hit-test router shared across all canvas guides.
 * Centralizes palm rejection, stylus/finger grab priority, and closest-target disambiguation so
 * overlay gestures behave consistently and can be unit-tested in `:core`.
 */
object GuideTouchRouter {
    const val PALM_THRESHOLD_DP = 48.0
    const val SYMMETRY_HANDLE_FINGER_RADIUS_DP = 34.0
    const val SYMMETRY_HANDLE_STYLUS_RADIUS_DP = 28.0
    const val SYMMETRY_CLOSE_RADIUS_DP = 22.0
    const val SYMMETRY_PILL_PAD_DP = 8.0
    const val RULER_CLOSE_RADIUS_DP = 28.0

    fun isPalm(sample: PointerSample, density: Float): Boolean =
        sample.tool == PointerTool.FINGER && sample.touchMajorPx >= PALM_THRESHOLD_DP * density

    fun hasPalm(samples: List<PointerSample>, density: Float): Boolean =
        samples.any { isPalm(it, density) }

    fun hitTestSymmetry(
        sample: PointerSample,
        targets: SymmetryControlTargets,
        locked: Boolean,
        density: Float,
    ): SymmetryHit {
        if (isPalm(sample, density)) return SymmetryHit.None
        val sx = sample.x
        val sy = sample.y
        return when (targets) {
            is SymmetryControlTargets.OnAxis -> {
                val isStylus = sample.tool == PointerTool.STYLUS
                val canGrabHandle = !locked && (sample.tool == PointerTool.FINGER || isStylus)
                val handleRadius = (if (isStylus) SYMMETRY_HANDLE_STYLUS_RADIUS_DP else SYMMETRY_HANDLE_FINGER_RADIUS_DP) * density
                val closeRadius = SYMMETRY_CLOSE_RADIUS_DP * density
                val distHandle = hypot(sx - targets.hx, sy - targets.hy)
                val distClose = hypot(sx - targets.closeX, sy - targets.closeY)
                val hitHandle = canGrabHandle && distHandle <= handleRadius
                val hitClose = distClose <= closeRadius
                when {
                    hitHandle && (!hitClose || distHandle <= distClose) -> SymmetryHit.GrabHandle(isStylus)
                    hitClose -> SymmetryHit.Close
                    else -> SymmetryHit.None
                }
            }
            is SymmetryControlTargets.OffScreenPill -> {
                val pad = SYMMETRY_PILL_PAD_DP * density
                val hitClose = sx >= targets.closeLeft - pad && sx <= targets.closeRight + pad &&
                    sy >= targets.closeTop - pad && sy <= targets.closeBottom + pad
                if (hitClose) return SymmetryHit.Close
                val hitRecenter = sx >= targets.recenterLeft - pad && sx <= targets.recenterRight + pad &&
                    sy >= targets.recenterTop - pad && sy <= targets.recenterBottom + pad
                if (hitRecenter) SymmetryHit.Recenter else SymmetryHit.None
            }
        }
    }

    /**
     * Decide whether an active symmetry handle drag should yield to two-finger pan/zoom when
     * another pointer lands. Stylus drags never yield; finger drags ignore palms and only yield
     * to a real second finger.
     */
    fun shouldYieldSymmetryDrag(
        activeIsStylus: Boolean,
        newPointer: PointerSample,
        pointerCount: Int,
        density: Float,
    ): Boolean {
        if (activeIsStylus) return false
        if (pointerCount < 2) return false
        return newPointer.tool == PointerTool.FINGER && !isPalm(newPointer, density)
    }

    fun hitTestRuler(
        sample: PointerSample,
        ruler: RulerGuide,
        density: Float,
    ): RulerHit {
        if (isPalm(sample, density)) return RulerHit.None
        if (ruler.hitTestClose(sample.x, sample.y, RULER_CLOSE_RADIUS_DP * density)) {
            return RulerHit.Close
        }
        if (sample.tool == PointerTool.FINGER && ruler.hitTestBody(sample.x, sample.y)) {
            return RulerHit.GrabBody
        }
        return RulerHit.None
    }
}
