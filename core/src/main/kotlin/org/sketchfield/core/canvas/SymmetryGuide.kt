package org.sketchfield.core.canvas

import org.sketchfield.core.ink.StrokeSample
import kotlin.math.hypot

/**
 * Pure-Kotlin live Symmetry / Mirror drafting guide in world coordinates.
 * Mirrors strokes across a draggable vertical (x = axisWorld) or horizontal (y = axisWorld) axis.
 */
class SymmetryGuide(
    var mode: Mode = Mode.OFF,
    var axisWorld: Double = 0.0,
) {
    enum class Mode(val wire: Int) {
        OFF(0),
        VERTICAL(1),
        HORIZONTAL(2);

        companion object {
            fun decode(wire: Int): Mode = entries.firstOrNull { it.wire == wire } ?: OFF
        }
    }

    val active: Boolean get() = mode != Mode.OFF

    fun centerAt(worldX: Double, worldY: Double) {
        if (!worldX.isFinite() || !worldY.isFinite()) return
        axisWorld = when (mode) {
            Mode.VERTICAL -> worldX
            Mode.HORIZONTAL -> worldY
            Mode.OFF -> axisWorld
        }
    }

    fun mirrorSample(sample: StrokeSample): StrokeSample = when (mode) {
        Mode.OFF -> sample
        Mode.VERTICAL -> StrokeSample(2.0 * axisWorld - sample.x, sample.y, sample.timeMs, sample.pressure)
        Mode.HORIZONTAL -> StrokeSample(sample.x, 2.0 * axisWorld - sample.y, sample.timeMs, sample.pressure)
    }

    fun mirrorSamples(samples: List<StrokeSample>): List<StrokeSample> {
        if (!active || samples.isEmpty()) return emptyList()
        return samples.map(::mirrorSample)
    }

    fun hitTestPoint(px: Double, py: Double, targetX: Double, targetY: Double, radiusPx: Double): Boolean {
        if (!active) return false
        return hypot(px - targetX, py - targetY) <= radiusPx
    }
}
