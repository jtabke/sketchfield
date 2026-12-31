package org.sketchfield.app

import android.graphics.Bitmap
import android.graphics.Canvas
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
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
 * Uses a two-stage coarse-then-tight-fine pass on a dedicated single-thread background worker
 * with its own private [StrokeRenderer] (zero UI-thread stalls, zero `onDraw` contention, and
 * immutable [SceneDocument.Snapshot] inputs):
 * 1. Coarse pass (~720 px) checks enclosure across the expanded viewport and discovers tight bounds.
 * 2. Fine pass re-rasterizes only the discovered region at 1.5x supersampled resolution (up to
 *    1536 px, or 1024 px per quadrant in symmetry) with 1 px bleed so fill edges tuck beneath ink.
 */
internal class CanvasFillRunner {
    sealed interface Outcome {
        data class Filled(val regions: List<Pair<WorldBounds, PackedMask>>) : Outcome
        data object Unenclosed : Outcome
        data object NoOp : Outcome
    }

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SketchfieldFill").apply { isDaemon = true }
    }
    private val workerRenderer = StrokeRenderer()
    private val generation = AtomicLong(0L)

    fun executeAsync(
        wx: Double,
        wy: Double,
        viewW: Int,
        viewH: Int,
        camera: Camera,
        snapshot: SceneDocument.Snapshot,
        docIdentity: Int,
        symmetry: SymmetryGuide,
        onResult: (Outcome) -> Unit,
    ) {
        val reqGen = generation.incrementAndGet()
        val camSnap = camera.copy()
        val symSnap = symmetry.copy()
        runCatching {
            worker.execute {
                if (generation.get() != reqGen) return@execute
                val outcome = try {
                    execute(wx, wy, viewW, viewH, camSnap, snapshot, docIdentity, workerRenderer, symSnap)
                } finally {
                    runCatching { workerRenderer.clearGeometryCache() }
                }
                if (generation.get() != reqGen) return@execute
                onResult(outcome)
            }
        }
    }

    fun cancelPending() {
        generation.incrementAndGet()
    }

    fun shutdown() {
        generation.incrementAndGet()
        worker.shutdownNow()
        runCatching { workerRenderer.clearGeometryCache() }
    }

    companion object {
        private const val COARSE_ALPHA_THRESHOLD = 40
        private const val FINE_ALPHA_THRESHOLD = 80
        private const val SYMMETRY_FINE_MAX_DIM = 1024

        fun execute(
            wx: Double,
            wy: Double,
            viewW: Int,
            viewH: Int,
            camera: Camera,
            snapshot: SceneDocument.Snapshot,
            docIdentity: Int,
            renderer: StrokeRenderer,
            symmetry: SymmetryGuide,
        ): Outcome {
            if (viewW <= 0 || viewH <= 0) return Outcome.NoOp
            val total = snapshot.totalBounds() ?: return Outcome.Unenclosed

            val vis = camera.visibleWorldBounds(viewW, viewH)
            val coarseWin = FloodFill.planCoarseWindow(vis, total, camera.scale)
            val coarseCam = cameraFor(coarseWin)
            val coarseBlocked = rasterizeBlocked(coarseWin, coarseCam, snapshot, docIdentity, renderer, COARSE_ALPHA_THRESHOLD)

            val seeds = symmetry.mirrorPoints(wx, wy)
            val fineMaxDim = if (seeds.size > 1) SYMMETRY_FINE_MAX_DIM else FloodFill.FINE_MAX_DIM
            val results = ArrayList<Pair<WorldBounds, PackedMask>>(seeds.size)
            val seenKeys = HashSet<Long>(seeds.size)
            var anyUnenclosed = false

            for ((sxW, syW) in seeds) {
                val csx = floor(coarseCam.screenX(sxW, syW).toDouble()).toInt()
                val csy = floor(coarseCam.screenY(sxW, syW).toDouble()).toInt()
                if (isBlockedOrOut(coarseBlocked, coarseWin.width, coarseWin.height, csx, csy)) {
                    // Recover tiny/narrow enclosed shapes that collapsed under coarse stroke minimums.
                    val localWin = FloodFill.planLocalSeedWindow(sxW, syW, vis, camera.scale)
                    val localResult = runFinePass(localWin, sxW, syW, snapshot, docIdentity, renderer, searchNeighborhood = false)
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
                    continue
                }
                val coarse = FloodFill.fillBounds(coarseWin.width, coarseWin.height, csx, csy, coarseBlocked)
                if (coarse == null) {
                    anyUnenclosed = true
                    continue
                }
                val key = boundsKey(coarse)
                if (!seenKeys.add(key)) continue
                val coarseBounds = boundsWorldBounds(coarseCam, coarse.minX, coarse.minY, coarse.width, coarse.height)
                val fineWin = FloodFill.planFineWindow(coarseBounds, coarseWin.scale, camera.scale, maxDim = fineMaxDim)
                val fineResult = runFinePass(fineWin, sxW, syW, snapshot, docIdentity, renderer, searchNeighborhood = true)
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
            snapshot: SceneDocument.Snapshot,
            docIdentity: Int,
            renderer: StrokeRenderer,
            searchNeighborhood: Boolean,
        ): Pair<WorldBounds, PackedMask>? {
            val cam = cameraFor(window)
            val blocked = rasterizeBlocked(window, cam, snapshot, docIdentity, renderer, FINE_ALPHA_THRESHOLD)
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
            snapshot: SceneDocument.Snapshot,
            docIdentity: Int,
            renderer: StrokeRenderer,
            alphaThreshold: Int,
        ): ByteArray {
            val bmp = Bitmap.createBitmap(window.width, window.height, Bitmap.Config.ALPHA_8)
            val blocked = ByteArray(window.width * window.height)
            try {
                val c = Canvas(bmp)
                renderer.drawFillBoundaries(c, cam, snapshot, docIdentity)
                bmp.copyPixelsToBuffer(ByteBuffer.wrap(blocked))
            } finally {
                bmp.recycle()
            }
            for (i in blocked.indices) {
                blocked[i] = if ((blocked[i].toInt() and 0xFF) >= alphaThreshold) 1 else 0
            }
            return blocked
        }

        private fun boundsWorldBounds(cam: Camera, minX: Int, minY: Int, width: Int, height: Int): WorldBounds = WorldBounds(
            cam.worldX(minX.toDouble(), minY.toDouble()),
            cam.worldY(minX.toDouble(), minY.toDouble()),
            cam.worldX((minX + width).toDouble(), (minY + height).toDouble()),
            cam.worldY((minX + width).toDouble(), (minY + height).toDouble()),
        )

        private fun resultWorldBounds(cam: Camera, res: FloodFill.Result.Filled): WorldBounds =
            boundsWorldBounds(cam, res.minX, res.minY, res.width, res.height)

        private fun boundsKey(res: FloodFill.FloodBounds): Long =
            (res.minX.toLong() shl 32) xor
                (res.minY.toLong() shl 16) xor
                (res.width.toLong() shl 8) xor
                res.height.toLong()
    }
}
