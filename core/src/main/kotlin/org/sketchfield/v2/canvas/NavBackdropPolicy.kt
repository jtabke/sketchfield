package org.sketchfield.v2.canvas

import kotlin.math.ceil
import org.sketchfield.v2.document.WorldBounds

/**
 * Pure-Kotlin coverage and resolution policy for the GPU navigation backdrop (`navNode`).
 * Guarantees that any newly computed capture immediately satisfies [covers] across the full
 * zoom range (0.1x..12.0x) and arbitrary rotations, eliminating per-frame re-capture loops.
 */
object NavBackdropPolicy {
    const val MAX_TEX_DIM = 1800
    const val WHOLE_SKETCH_MAX_STRETCH = 2.4
    const val MAX_ZOOM_IN_FACTOR = 3.2
    const val LOCAL_OVERSCAN = 1.8

    data class Spec(
        val captureCam: Camera,
        val coveredWorld: WorldBounds,
        val baseCameraScale: Double,
        val texW: Int,
        val texH: Int,
    )

    fun intersect(a: WorldBounds, b: WorldBounds): WorldBounds? {
        val l = maxOf(a.left, b.left)
        val t = maxOf(a.top, b.top)
        val r = minOf(a.right, b.right)
        val bot = minOf(a.bottom, b.bottom)
        return if (l <= r && t <= bot) WorldBounds(l, t, r, bot) else null
    }

    fun covers(spec: Spec, liveCameraScale: Double, needWorld: WorldBounds): Boolean {
        if (liveCameraScale > spec.baseCameraScale * MAX_ZOOM_IN_FACTOR) return false
        return needWorld.left >= spec.coveredWorld.left - 1e-3 &&
            needWorld.right <= spec.coveredWorld.right + 1e-3 &&
            needWorld.top >= spec.coveredWorld.top - 1e-3 &&
            needWorld.bottom <= spec.coveredWorld.bottom + 1e-3
    }

    fun computeCapture(
        liveCameraScale: Double,
        totalBounds: WorldBounds,
        visibleWorld: WorldBounds,
    ): Spec? {
        val needWorld = intersect(visibleWorld, totalBounds) ?: return null
        val wholeScale = (MAX_TEX_DIM / maxOf(totalBounds.width, totalBounds.height).coerceAtLeast(1.0))
            .coerceIn(0.02, 1.0)

        val useWholeSketch = liveCameraScale / wholeScale <= WHOLE_SKETCH_MAX_STRETCH
        val coverWorld = if (useWholeSketch) {
            totalBounds
        } else {
            val cx = (visibleWorld.left + visibleWorld.right) * 0.5
            val cy = (visibleWorld.top + visibleWorld.bottom) * 0.5
            val hw = visibleWorld.width * 0.5 * LOCAL_OVERSCAN
            val hh = visibleWorld.height * 0.5 * LOCAL_OVERSCAN
            val local = WorldBounds(cx - hw, cy - hh, cx + hw, cy + hh)
            intersect(local, totalBounds) ?: needWorld
        }

        val captureScale = if (useWholeSketch) {
            wholeScale
        } else {
            minOf(
                liveCameraScale,
                MAX_TEX_DIM / maxOf(coverWorld.width, coverWorld.height).coerceAtLeast(1.0),
            ).coerceAtLeast(0.02)
        }
        val texW = ceil(coverWorld.width * captureScale).toInt().coerceIn(64, MAX_TEX_DIM)
        val texH = ceil(coverWorld.height * captureScale).toInt().coerceIn(64, MAX_TEX_DIM)
        val captureCam = Camera(
            left = coverWorld.left,
            top = coverWorld.top,
            scale = captureScale,
            angleRad = 0.0,
        )
        return Spec(
            captureCam = captureCam,
            coveredWorld = coverWorld,
            baseCameraScale = maxOf(liveCameraScale, captureScale),
            texW = texW,
            texH = texH,
        )
    }
}
