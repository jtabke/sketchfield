package org.sketchfield.core.canvas

import kotlin.math.hypot

/**
 * Pure-Kotlin recognizer for palm-safe single multi-finger taps:
 * - 2-finger tap -> [Action.UNDO]
 * - 3-finger tap -> [Action.REDO]
 *
 * Rejects drags beyond [moveLimitPx], slow joins (> [maxJoinMs]), slow releases (> [maxDurationMs]),
 * contacts within [stylusCooldownMs] of a stylus lift, or more than 3 simultaneous pointers.
 */
class MultiFingerTap(
    private val moveLimitPx: Float,
    private val maxJoinMs: Long = 200L,
    private val maxDurationMs: Long = 320L,
    private val stylusCooldownMs: Long = 220L,
) {
    enum class Action { UNDO, REDO }

    private val origins = HashMap<Int, Pair<Float, Float>>(3)
    var active: Boolean = false
        private set
    var moved: Boolean = false
        private set
    private var startTimeMs: Long = 0L
    private var maxPointers: Int = 0

    fun cancel() {
        active = false
        moved = false
        maxPointers = 0
        origins.clear()
    }

    fun begin(
        pointerId: Int,
        x: Float,
        y: Float,
        timeMs: Long,
        lastStylusUpMs: Long,
        navigating: Boolean,
    ) {
        origins.clear()
        val afterStylus = lastStylusUpMs == 0L || (timeMs - lastStylusUpMs) >= stylusCooldownMs
        active = afterStylus && !navigating
        startTimeMs = timeMs
        maxPointers = 1
        moved = false
        origins[pointerId] = x to y
    }

    fun join(pointerId: Int, x: Float, y: Float, timeMs: Long, pointerCount: Int) {
        origins[pointerId] = x to y
        if (!active) return
        if (pointerCount > 3 || (timeMs - startTimeMs) > maxJoinMs) {
            cancel()
        } else {
            maxPointers = maxOf(maxPointers, pointerCount)
        }
    }

    /** Check whether pointer [pointerId] has drifted beyond [moveLimitPx] from its contact origin. */
    fun checkMove(pointerId: Int, x: Float, y: Float): Boolean {
        if (!active) return false
        val (ox, oy) = origins[pointerId] ?: return false
        if (hypot((x - ox).toDouble(), (y - oy).toDouble()) > moveLimitPx) {
            moved = true
            active = false
            return true
        }
        return false
    }

    /** Complete the contact on final finger lift; returns [Action.UNDO], [Action.REDO], or null. */
    fun end(timeMs: Long, navigating: Boolean): Action? {
        val elapsed = timeMs - startTimeMs
        val pointers = maxPointers
        val valid = active && !moved && !navigating && elapsed in 0L..maxDurationMs
        cancel()
        if (!valid) return null
        return when (pointers) {
            2 -> Action.UNDO
            3 -> Action.REDO
            else -> null
        }
    }
}
