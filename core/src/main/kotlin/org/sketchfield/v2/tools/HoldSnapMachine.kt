package org.sketchfield.v2.tools

import kotlin.math.hypot
import org.sketchfield.v2.ink.InputPoint
import org.sketchfield.v2.ink.PackedSamples

/** Explicit state for live hold-to-snap shape recognition shared by BOOX raw ink and GPU freehand. */
sealed interface HoldSnapState {
    data object Idle : HoldSnapState
    data class Tracking(val anchorX: Float, val anchorY: Float) : HoldSnapState
    data class SnappedShape(val samples: PackedSamples) : HoldSnapState
    data class SnappedLine(val start: InputPoint, val samples: PackedSamples) : HoldSnapState
}

/** Side effect requested by [HoldSnapMachine.onMove]. */
sealed interface HoldSnapMoveAction {
    data object None : HoldSnapMoveAction
    data object RescheduleTimer : HoldSnapMoveAction
    data class UpdateRubberbandLine(val samples: PackedSamples) : HoldSnapMoveAction
}

/**
 * Pure-Kotlin state machine driving live hold-still shape snapping and post-snap line rubber-banding.
 * Eliminates duplicated boolean/nullable/NaN state across BOOX raw ink and GPU WYSIWYG drawing.
 */
class HoldSnapMachine(
    private val moveThresholdPx: Double = DEFAULT_MOVE_THRESHOLD_PX,
) {
    var state: HoldSnapState = HoldSnapState.Idle
        private set

    val isSnapped: Boolean
        get() = state is HoldSnapState.SnappedShape || state is HoldSnapState.SnappedLine

    val snappedSamples: PackedSamples?
        get() = when (val s = state) {
            is HoldSnapState.SnappedShape -> s.samples
            is HoldSnapState.SnappedLine -> s.samples
            else -> null
        }

    fun start(sx: Float, sy: Float, enabled: Boolean): Boolean {
        if (!enabled) {
            state = HoldSnapState.Idle
            return false
        }
        state = HoldSnapState.Tracking(sx, sy)
        return true
    }

    fun startUnanchored(enabled: Boolean): Boolean {
        if (!enabled) {
            state = HoldSnapState.Idle
            return false
        }
        state = HoldSnapState.Tracking(Float.NaN, Float.NaN)
        return true
    }

    fun onMove(
        sx: Float,
        sy: Float,
        enabled: Boolean,
        worldPoint: () -> InputPoint?,
    ): HoldSnapMoveAction = when (val s = state) {
        is HoldSnapState.SnappedLine -> {
            val pt = worldPoint() ?: return HoldSnapMoveAction.None
            val updated = PackedSamples.from(
                listOf(s.start, pt.copy(pressure = s.start.pressure, tiltRad = 0f)),
            )
            state = s.copy(samples = updated)
            HoldSnapMoveAction.UpdateRubberbandLine(updated)
        }
        is HoldSnapState.SnappedShape -> HoldSnapMoveAction.None
        is HoldSnapState.Idle -> {
            if (!enabled) {
                HoldSnapMoveAction.None
            } else {
                state = HoldSnapState.Tracking(sx, sy)
                HoldSnapMoveAction.RescheduleTimer
            }
        }
        is HoldSnapState.Tracking -> {
            if (!enabled) {
                state = HoldSnapState.Idle
                HoldSnapMoveAction.None
            } else if (!s.anchorX.isFinite() ||
                !s.anchorY.isFinite() ||
                hypot((sx - s.anchorX).toDouble(), (sy - s.anchorY).toDouble()) > moveThresholdPx
            ) {
                state = HoldSnapState.Tracking(sx, sy)
                HoldSnapMoveAction.RescheduleTimer
            } else {
                HoldSnapMoveAction.None
            }
        }
    }

    fun onHoldTimeout(samples: PackedSamples, cameraScale: Double): PackedSamples? {
        if (state !is HoldSnapState.Tracking) return null
        val snapped = ShapeRecognizer.recognizeLiveSnap(samples, cameraScale) ?: return null
        state = if (snapped.size == 2) {
            HoldSnapState.SnappedLine(start = snapped.point(0), samples = snapped)
        } else {
            HoldSnapState.SnappedShape(samples = snapped)
        }
        return snapped
    }

    fun consumeOnLift(): PackedSamples? {
        val result = snappedSamples
        state = HoldSnapState.Idle
        return result
    }

    fun reset() {
        state = HoldSnapState.Idle
    }

    companion object {
        const val HOLD_TIMEOUT_MS = 380L
        const val DEFAULT_MOVE_THRESHOLD_PX = 16.0
    }
}
