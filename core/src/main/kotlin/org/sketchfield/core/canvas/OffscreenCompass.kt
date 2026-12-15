package org.sketchfield.core.canvas

import org.sketchfield.core.ink.InkBounds
import kotlin.math.PI
import kotlin.math.atan2

/**
 * Pure-Kotlin 8-sector compass helper for the infinite canvas.
 * Returns a directional arrow ("↑", "↗", ..., "↖") pointing toward [sceneBounds]
 * when all visible content lies outside the current viewport, or null when any
 * mark is already visible or the canvas is empty.
 */
object OffscreenCompass {
    fun directionArrow(
        camera: Viewport,
        viewWidth: Int,
        viewHeight: Int,
        sceneBounds: InkBounds?,
    ): String? {
        if (sceneBounds == null || viewWidth <= 0 || viewHeight <= 0) return null
        val visible = camera.worldBounds(0.0, 0.0, viewWidth.toDouble(), viewHeight.toDouble())
        if (sceneBounds.intersects(visible.left, visible.top, visible.right, visible.bottom)) return null
        val targetWorldX = (sceneBounds.left + sceneBounds.right) * 0.5
        val targetWorldY = (sceneBounds.top + sceneBounds.bottom) * 0.5
        val vx = camera.viewX(targetWorldX, targetWorldY)
        val vy = camera.viewY(targetWorldY, targetWorldX)
        return arrowForDelta(vx - viewWidth * 0.5f, vy - viewHeight * 0.5f)
    }

    fun arrowForDelta(dx: Float, dy: Float): String {
        if (!dx.isFinite() || !dy.isFinite() || (dx == 0f && dy == 0f)) return "\u2191"
        val deg = ((atan2(dy.toDouble(), dx.toDouble()) * 180.0 / PI) + 360.0) % 360.0
        val sector = (((deg + 22.5) % 360.0) / 45.0).toInt().coerceIn(0, 7)
        return when (sector) {
            0 -> "\u2192" // →
            1 -> "\u2198" // ↘
            2 -> "\u2193" // ↓
            3 -> "\u2199" // ↙
            4 -> "\u2190" // ←
            5 -> "\u2196" // ↖
            6 -> "\u2191" // ↑
            else -> "\u2197" // ↗
        }
    }
}
