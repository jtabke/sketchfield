package org.sketchfield.app

import android.graphics.Bitmap
import android.graphics.Canvas
import java.nio.ByteBuffer
import kotlin.math.ceil
import kotlin.math.roundToInt
import org.sketchfield.platform.android.StrokeRenderer
import org.sketchfield.v2.canvas.Camera
import org.sketchfield.v2.document.SceneDocument
import org.sketchfield.v2.document.WorldBounds
import org.sketchfield.v2.tools.FloodFill
import org.sketchfield.v2.tools.PackedMask
import org.sketchfield.v2.tools.SymmetryGuide

/**
 * Android raster boundary helper driving pure-Kotlin [FloodFill] for [SketchCanvasView].
 * Rasterizes visible stroke outlines into a compact ALPHA_8 buffer and runs symmetric scanline fills.
 */
internal object CanvasFillRunner {
    private const val MAX_BUF_DIM = 840

    sealed interface Outcome {
        data class Filled(val regions: List<Pair<WorldBounds, PackedMask>>) : Outcome
        data object Unenclosed : Outcome
        data object NoOp : Outcome
    }

    fun execute(
        wx: Double,
        wy: Double,
        viewW: Int,
        viewH: Int,
        camera: Camera,
        document: SceneDocument,
        renderer: StrokeRenderer,
        symmetry: SymmetryGuide,
    ): Outcome {
        if (!document.canEditActive || viewW <= 0 || viewH <= 0) return Outcome.NoOp
        val total = document.snapshot().totalBounds() ?: return Outcome.Unenclosed

        val vis = camera.visibleWorldBounds(viewW, viewH)
        val pad = maxOf(vis.width, vis.height) * 0.25
        val visExpanded = vis.expand(pad)
        val totalPadded = total.expand(32.0)
        // Prefer covering the whole sketch if it fits within ~2.5x viewport so partially off-screen
        // enclosed shapes still fill cleanly; otherwise fill within an expanded local viewport.
        val fillWorld = if (totalPadded.width <= vis.width * 2.5 && totalPadded.height <= vis.height * 2.5) {
            visExpanded.union(totalPadded)
        } else {
            visExpanded
        }

        val fillScale = minOf(
            camera.scale,
            MAX_BUF_DIM / maxOf(fillWorld.width, fillWorld.height).coerceAtLeast(1.0),
        ).coerceAtLeast(0.05)
        val bufW = ceil(fillWorld.width * fillScale).toInt().coerceIn(32, MAX_BUF_DIM)
        val bufH = ceil(fillWorld.height * fillScale).toInt().coerceIn(32, MAX_BUF_DIM)
        val fillCam = Camera(left = fillWorld.left, top = fillWorld.top, scale = fillScale, angleRad = 0.0)

        val bmp = Bitmap.createBitmap(bufW, bufH, Bitmap.Config.ALPHA_8)
        val blocked = ByteArray(bufW * bufH)
        try {
            val c = Canvas(bmp)
            renderer.drawFillBoundaries(c, fillCam, document)
            bmp.copyPixelsToBuffer(ByteBuffer.wrap(blocked))
        } finally {
            bmp.recycle()
        }
        for (i in blocked.indices) {
            blocked[i] = if ((blocked[i].toInt() and 0xFF) >= 40) 1 else 0
        }

        val seeds = symmetry.mirrorPoints(wx, wy)
        val results = ArrayList<Pair<WorldBounds, PackedMask>>(seeds.size)
        val seenKeys = HashSet<Long>(seeds.size)
        var anyUnenclosed = false
        for ((sxW, syW) in seeds) {
            val sx = fillCam.screenX(sxW, syW).roundToInt()
            val sy = fillCam.screenY(sxW, syW).roundToInt()
            when (val res = FloodFill.fill(blocked, bufW, bufH, sx, sy, bleedPx = 2)) {
                is FloodFill.Result.Filled -> {
                    val key = (res.minX.toLong() shl 32) xor
                        (res.minY.toLong() shl 16) xor
                        (res.width.toLong() shl 8) xor
                        res.height.toLong()
                    if (seenKeys.add(key)) {
                        val b = WorldBounds(
                            fillCam.worldX(res.minX.toDouble(), res.minY.toDouble()),
                            fillCam.worldY(res.minX.toDouble(), res.minY.toDouble()),
                            fillCam.worldX((res.minX + res.width).toDouble(), (res.minY + res.height).toDouble()),
                            fillCam.worldY((res.minX + res.width).toDouble(), (res.minY + res.height).toDouble()),
                        )
                        results.add(b to res.mask)
                    }
                }
                FloodFill.Result.Unenclosed -> anyUnenclosed = true
                FloodFill.Result.BlockedSeed -> Unit
            }
        }

        return when {
            results.isNotEmpty() -> Outcome.Filled(results)
            anyUnenclosed -> Outcome.Unenclosed
            else -> Outcome.NoOp
        }
    }
}
