package org.sketchfield.core.canvas

import kotlin.math.hypot
import kotlin.math.atan2

/** Successive two-finger samples. Pointer indices can change while pointer IDs stay the same. */
class TwoFingerNavigation(private val viewport: Viewport) {
    private var suppressed = true
    private var lowId = -1
    private var highId = -1
    private var x = 0.0
    private var y = 0.0
    private var span = 0.0
    private var angle = 0.0
    var rotationEnabled = false

    /** Only the first contact of a new touch sequence releases pen/palm or cancellation suppression. */
    fun startContact() { clearPair(); suppressed = false }
    fun cancel() { clearPair(); suppressed = true }

    /** Not exactly two fingers, or a finger lifted. Never bridge a gap with a stale centroid. */
    fun clearPair() { lowId = -1 }

    fun update(id0: Int, x0: Float, y0: Float, id1: Int, x1: Float, y1: Float): Boolean {
        if (suppressed) return false
        if (id0 < 0 || id1 < 0 || id0 == id1 || !x0.isFinite() || !y0.isFinite() || !x1.isFinite() || !y1.isFinite()) {
            clearPair()
            return false
        }
        val nextX = (x0.toDouble() + x1) / 2
        val nextY = (y0.toDouble() + y1) / 2
        val nextSpan = hypot(x1.toDouble() - x0, y1.toDouble() - y0)
        val low = minOf(id0, id1)
        val high = maxOf(id0, id1)
        // Coincident/unresolved fingers can translate, but cannot supply a meaningful scale ratio.
        val ratio = if (span > 1.0 && nextSpan > 1.0) nextSpan / span else 1.0
        val direction = if (id0 < id1) 1.0 else -1.0
        val nextAngle = atan2((y1.toDouble() - y0) * direction, (x1.toDouble() - x0) * direction)
        val twist = if (rotationEnabled && span > 1.0 && nextSpan > 1.0) nextAngle - angle else 0.0
        val moved = low == lowId && high == highId && viewport.navigate(x, y, nextX, nextY, ratio, twist)
        angle = nextAngle
        lowId = low
        highId = high
        x = nextX
        y = nextY
        span = nextSpan
        return moved
    }
}
