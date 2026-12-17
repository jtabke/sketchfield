package org.sketchfield.core.ink

import kotlin.math.hypot

/**
 * Pure-Kotlin velocity-damped stylus lookahead predictor for generic (non-OEM) Android live ink.
 * Produces ephemeral preview samples ahead of the moving nib (~12–16 ms) that are NEVER committed
 * to [org.sketchfield.core.document.StrokeDocument]. Automatically damps to zero on sharp turns
 * or slow/hovering movement so corners never overshoot.
 */
object StrokePredictor {
    const val DEFAULT_HORIZON_MS = 14L

    /**
     * Predict 1 ephemeral continuation sample from the tail of [live], or null when prediction
     * should be suppressed (too few samples, stale timestamps, very slow motion, or sharp turn).
     */
    fun predictNext(
        live: List<StrokeSample>,
        maxLookaheadWorld: Double,
        horizonMs: Long = DEFAULT_HORIZON_MS,
    ): StrokeSample? {
        if (live.size < 3 || maxLookaheadWorld <= 0.0 || horizonMs <= 0L) return null
        val p0 = live[live.size - 3]
        val p1 = live[live.size - 2]
        val p2 = live[live.size - 1]
        val dt1 = (p1.timeMs - p0.timeMs).toDouble()
        val dt2 = (p2.timeMs - p1.timeMs).toDouble()
        if (dt1 <= 0.0 || dt2 <= 0.0 || dt2 > 45.0 || dt1 > 60.0) return null

        val vx1 = (p1.x - p0.x) / dt1
        val vy1 = (p1.y - p0.y) / dt1
        val vx2 = (p2.x - p1.x) / dt2
        val vy2 = (p2.y - p1.y) / dt2
        val s1 = hypot(vx1, vy1)
        val s2 = hypot(vx2, vy2)
        if (!s1.isFinite() || !s2.isFinite() || s1 < 1e-4 || s2 < 1e-4) return null

        // Curvature damping: cosine of turn angle in [-1, 1]. Suppress prediction on bends > ~50°.
        val cosTurn = ((vx1 * vx2 + vy1 * vy2) / (s1 * s2)).coerceIn(-1.0, 1.0)
        if (cosTurn < 0.65) return null
        val confidence = ((cosTurn - 0.65) / 0.35).coerceIn(0.0, 1.0)

        // Blend velocity smoothly with light damping (0.85x) so prediction never runs ahead of deceleration.
        val vx = (0.75 * vx2 + 0.25 * vx1) * 0.85 * confidence
        val vy = (0.75 * vy2 + 0.25 * vy1) * 0.85 * confidence
        var dx = vx * horizonMs.toDouble()
        var dy = vy * horizonMs.toDouble()
        val jump = hypot(dx, dy)
        if (!jump.isFinite() || jump < 1e-4) return null
        if (jump > maxLookaheadWorld) {
            val scale = maxLookaheadWorld / jump
            dx *= scale
            dy *= scale
        }
        val nx = p2.x + dx
        val ny = p2.y + dy
        if (!nx.isFinite() || !ny.isFinite()) return null
        return StrokeSample(nx, ny, p2.timeMs + horizonMs, p2.pressure)
    }
}
