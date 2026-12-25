package org.sketchfield.app

import android.graphics.Bitmap
import android.graphics.Canvas
import java.nio.ByteBuffer
import kotlin.math.floor
import org.sketchfield.platform.android.StrokeRenderer
import org.sketchfield.v2.canvas.Camera
import org.sketchfield.v2.document.SceneDocument
import org.sketchfield.v2.document.WorldBounds
import org.sketchfield.v2.tools.FloodFill
import org.sketchfield.v2.tools.PackedMask
import org.sketchfield.v2.tools.SymmetryGuide

/**
 * Android raster boundary helper driving pure-Kotlin [FloodFill] for [SketchCanvasView].
 *
 * Uses a two-stage coarse-then-tight-fine pass:
 * 1. Coarse pass (~720 px) checks enclosure across the expanded viewport and discovers tight bounds.
 * 2. Fine pass re-rasterizes only the discovered region at 1.5x supersampled resolution (up to
 *    1536 px) with 1 px bleed so fill edges stay crisp and tuck strictly beneath vector outlines.
 */
internal object CanvasFillRunner {
    private const val COARSE_ALPHA_THRESHOLD = 40
    private const val FINE_ALPHA_THRESHOLD = 80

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
        val coarseWin = FloodFill.planCoarseWindow(vis, total, camera.scale)
        val coarseCam = cameraFor(coarseWin)
        val coarseBlocked = rasterizeBlocked(coarseWin, coarseCam, document, renderer, COARSE_ALPHA_THRESHOLD)

        val seeds = symmetry.mirrorPoints(wx, wy)
        val results = ArrayList<Pair<WorldBounds, PackedMask>>(seeds.size)
        val seenKeys = HashSet<Long>(seeds.size)
        var anyUnenclosed = false

        for ((sxW, syW) in seeds) {
            val csx = floor(coarseCam.screenX(sxW, syW).toDouble()).toInt()
            val csy = floor(coarseCam.screenY(sxW, syW).toDouble()).toInt()
            when (val coarse = FloodFill.fill(coarseBlocked, coarseWin.width, coarseWin.height, csx, csy, bleedPx = 0)) {
                is FloodFill.Result.Filled -> {
                    val key = regionKey(coarse)
                    if (!seenKeys.add(key)) continue
                    val coarseBounds = resultWorldBounds(coarseCam, coarse)
                    val fineWin = FloodFill.planFineWindow(coarseBounds, coarseWin.scale, camera.scale)
                    val fineResult = runFinePass(fineWin, sxW, syW, document, renderer, searchNeighborhood = true)
                    if (fineResult != null) {
                        results.add(fineResult)
                    } else {
                        // Graceful fallback if fine resolution exposed a microscopic hairline gap.
                        val fallback = FloodFill.fill(coarseBlocked, coarseWin.width, coarseWin.height, csx, csy, bleedPx = 1)
                        if (fallback is FloodFill.Result.Filled) {
                            results.add(resultWorldBounds(coarseCam, fallback) to fallback.mask)
                        }
                    }
                }
                FloodFill.Result.Unenclosed -> anyUnenclosed = true
                FloodFill.Result.BlockedSeed -> {
                    // Recover tiny/narrow enclosed shapes that collapsed under coarse stroke minimums.
                    val localWin = FloodFill.planLocalSeedWindow(sxW, syW, vis, camera.scale)
                    val localResult = runFinePass(localWin, sxW, syW, document, renderer, searchNeighborhood = false)
                    if (localResult != null) {
                        val b = localResult.first
                        val localKey = (b.left.toInt().toLong() shl 48) xor
                            (b.top.toInt().toLong() shl 32) xor
                            (b.right.toInt().toLong() shl 16) xor
                            b.bottom.toInt().toLong()
                        if (seenKeys.add(localKey)) {
                            results.add(localResult)
                        }
                    }
                }
            }
        }

        return when {
            results.isNotEmpty() -> Outcome.Filled(results)
            anyUnenclosed -> Outcome.Unenclosed
            else -> Outcome.NoOp
        }
    }

    private fun runFinePass(
        window: FloodFill.RasterWindow,
        seedWorldX: Double,
        seedWorldY: Double,
        document: SceneDocument,
        renderer: StrokeRenderer,
        searchNeighborhood: Boolean,
    ): Pair<WorldBounds, PackedMask>? {
        val cam = cameraFor(window)
        val blocked = rasterizeBlocked(window, cam, document, renderer, FINE_ALPHA_THRESHOLD)
        val baseX = floor(cam.screenX(seedWorldX, seedWorldY).toDouble()).toInt()
        val baseY = floor(cam.screenY(seedWorldX, seedWorldY).toDouble()).toInt()

        var sx = baseX
        var sy = baseY
        if (searchNeighborhood && isBlockedOrOut(blocked, window.width, window.height, sx, sy)) {
            val offsets = intArrayOf(1, 0, -1, 0, 0, 1, 0, -1, 1, 1, -1, -1, 1, -1, -1, 1)
            var found = false
            for (i in offsets.indices step 2) {
                val nx = baseX + offsets[i]
                val ny = baseY + offsets[i + 1]
                if (!isBlockedOrOut(blocked, window.width, window.height, nx, ny)) {
                    sx = nx; sy = ny; found = true
                    break
                }
            }
            if (!found) return null
        }

        val res = FloodFill.fill(blocked, window.width, window.height, sx, sy, bleedPx = 1)
        return if (res is FloodFill.Result.Filled) {
            resultWorldBounds(cam, res) to res.mask
        } else {
            null
        }
    }

    private fun isBlockedOrOut(blocked: ByteArray, w: Int, h: Int, x: Int, y: Int): Boolean =
        x !in 0 until w || y !in 0 until h || blocked[y * w + x].toInt() != 0

    private fun cameraFor(window: FloodFill.RasterWindow): Camera =
        Camera(left = window.world.left, top = window.world.top, scale = window.scale, angleRad = 0.0)

    private fun rasterizeBlocked(
        window: FloodFill.RasterWindow,
        cam: Camera,
        document: SceneDocument,
        renderer: StrokeRenderer,
        alphaThreshold: Int,
    ): ByteArray {
        val bmp = Bitmap.createBitmap(window.width, window.height, Bitmap.Config.ALPHA_8)
        val blocked = ByteArray(window.width * window.height)
        try {
            val c = Canvas(bmp)
            renderer.drawFillBoundaries(c, cam, document)
            bmp.copyPixelsToBuffer(ByteBuffer.wrap(blocked))
        } finally {
            bmp.recycle()
        }
        for (i in blocked.indices) {
            blocked[i] = if ((blocked[i].toInt() and 0xFF) >= alphaThreshold) 1 else 0
        }
        return blocked
    }

    private fun resultWorldBounds(cam: Camera, res: FloodFill.Result.Filled): WorldBounds = WorldBounds(
        cam.worldX(res.minX.toDouble(), res.minY.toDouble()),
        cam.worldY(res.minX.toDouble(), res.minY.toDouble()),
        cam.worldX((res.minX + res.width).toDouble(), (res.minY + res.height).toDouble()),
        cam.worldY((res.minX + res.width).toDouble(), (res.minY + res.height).toDouble()),
    )

    private fun regionKey(res: FloodFill.Result.Filled): Long =
        (res.minX.toLong() shl 32) xor
            (res.minY.toLong() shl 16) xor
            (res.width.toLong() shl 8) xor
            res.height.toLong()
}
