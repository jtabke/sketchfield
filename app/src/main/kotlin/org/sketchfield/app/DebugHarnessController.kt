package org.sketchfield.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.view.View
import org.sketchfield.v2.canvas.PaperPattern
import org.sketchfield.v2.canvas.PaperTone
import org.sketchfield.v2.document.SceneDocument
import org.sketchfield.v2.ink.InputPoint
import org.sketchfield.v2.ink.PackedSamples
import org.sketchfield.v2.ink.PaletteColor
import org.sketchfield.v2.ink.ProductBrush
import org.sketchfield.v2.tools.EraserStyle
import org.sketchfield.v2.tools.SymmetryGuide

/**
 * Debug-only benchmark and showcase fixture harness for [StudioActivity].
 * Owns fixture initialization and the `ACTION_BENCH_CMD` broadcast receiver used by
 * `scripts/bench-boox-heavy` and `scripts/capture-screenshots`.
 */
internal class DebugHarnessController(private val activity: StudioActivity) {

    private var benchReceiver: BroadcastReceiver? = null

    fun openDemoShowcaseFixture() {
        activity.currentNotebook = null
        activity.titleButton.text = "Camera Concept"
        activity.folderSubLabel.visibility = View.GONE
        activity.canvasView.paperPattern = PaperPattern.DOTS
        activity.canvasView.document = DemoShowcaseFixture.buildDocument()
        activity.canvasView.toolState = activity.canvasView.toolState.copy(
            brush = ProductBrush.CONTOUR,
            color = PaletteColor.BLACK,
            eraserMode = false,
            eraserStyle = EraserStyle.PARTIAL,
        )
        activity.canvasView.setSymmetryMode(SymmetryGuide.Mode.OFF)
        activity.canvasView.fitToContent()
        activity.canvasView.post { activity.canvasView.fitToContent() }
        activity.syncHeaderButtons()
        activity.syncRailVisuals()
        registerBenchCommandReceiver()
    }

    fun openBenchHeavyFixture() {
        activity.currentNotebook = null
        activity.titleButton.text = "[Bench Heavy]"
        activity.folderSubLabel.visibility = View.GONE
        activity.canvasView.document = BenchHeavyFixture.buildDocument()
        activity.canvasView.toolState = activity.canvasView.toolState.copy(
            brush = ProductBrush.PENCIL,
            color = PaletteColor.BLACK,
            eraserMode = false,
        )
        activity.canvasView.setSymmetryMode(SymmetryGuide.Mode.QUADRANT)
        activity.canvasView.fitToContent()
        activity.canvasView.post {
            activity.canvasView.fitToContent()
            activity.canvasView.recenterSymmetry()
        }
        activity.syncHeaderButtons()
        registerBenchCommandReceiver()
    }

    fun openBlankParityFixture() {
        activity.currentNotebook = null
        activity.titleButton.text = "[Bench Blank]"
        activity.folderSubLabel.visibility = View.GONE
        activity.canvasView.paperPattern = PaperPattern.NONE
        activity.canvasView.document = SceneDocument()
        activity.canvasView.toolState = activity.canvasView.toolState.copy(
            brush = ProductBrush.PENCIL,
            color = PaletteColor.BLACK,
            widthScale = 1.0f,
            paperTone = PaperTone.WHITE,
            eraserMode = false,
        )
        activity.canvasView.setSymmetryMode(SymmetryGuide.Mode.OFF)
        activity.canvasView.resetZoomAndRotation()
        activity.canvasView.post { activity.canvasView.resetZoomAndRotation() }
        activity.syncHeaderButtons()
        activity.syncRailVisuals()
        registerBenchCommandReceiver()
    }

    fun registerBenchCommandReceiver() {
        unregister()
        val rx = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val cmd = intent?.getStringExtra("cmd") ?: return
                val arg = intent.getStringExtra("arg")
                when (cmd) {
                    "zoom_100" -> activity.canvasView.resetZoomAndRotation()
                    "zoom_fit" -> activity.canvasView.fitToContent()
                    "recenter_symmetry" -> activity.canvasView.recenterSymmetry()
                    "undo" -> activity.performUndo()
                    "redo" -> activity.performRedo()
                    "mode" -> when (arg) {
                        "draw" -> activity.setEditorMode(EditorMode.DRAW)
                        "eraser" -> activity.setEditorMode(EditorMode.ERASER)
                        "lasso" -> activity.setEditorMode(EditorMode.LASSO)
                        "fill" -> activity.setEditorMode(EditorMode.FILL)
                    }
                    "eraser_style" -> {
                        val style = if (arg == "stroke") EraserStyle.STROKE else EraserStyle.PARTIAL
                        activity.canvasView.toolState = activity.canvasView.toolState.copy(eraserStyle = style)
                    }
                    "brush" -> {
                        val b = when (arg) {
                            "pencil" -> ProductBrush.PENCIL
                            "fineliner" -> ProductBrush.FINELINER
                            "contour" -> ProductBrush.CONTOUR
                            "chisel" -> ProductBrush.CHISEL
                            "marker" -> ProductBrush.MARKER
                            "brush" -> ProductBrush.BRUSH
                            else -> null
                        }
                        if (b != null) {
                            activity.setEditorMode(EditorMode.DRAW)
                            activity.canvasView.toolState = activity.canvasView.toolState.copy(brush = b, eraserMode = false)
                            activity.syncRailVisuals()
                        }
                    }
                    "clear" -> {
                        val doc = activity.canvasView.document
                        if (doc.clearLayer(doc.activeLayerId)) {
                            activity.canvasView.notifyExternalEdit()
                        }
                        activity.canvasView.fullRefresh()
                        activity.canvasView.invalidate()
                    }
                    "flush" -> {
                        activity.canvasView.fullRefresh()
                        activity.canvasView.invalidate()
                    }
                    "draw_test_strokes" -> drawParityTestStrokes()
                    "draw_size_ladder" -> drawSizeLadderStrokes()
                    "draw_palette_matrix" -> drawPaletteParityMatrix()
                    "paper_tone" -> {
                        val tone = when (arg) {
                            "dark" -> PaperTone.DARK_SLATE
                            "warm" -> PaperTone.WARM_CREAM
                            "cool" -> PaperTone.COOL_GRAY
                            else -> PaperTone.WHITE
                        }
                        activity.canvasView.toolState = activity.canvasView.toolState.copy(paperTone = tone)
                        activity.canvasView.notifyExternalEdit(null)
                        activity.canvasView.fullRefresh()
                        activity.canvasView.invalidate()
                    }
                    "move_canvas" -> applyCanvasMove(arg ?: "")
                    "symmetry" -> {
                        val mode = when (arg) {
                            "quad" -> SymmetryGuide.Mode.QUADRANT
                            "vertical" -> SymmetryGuide.Mode.VERTICAL
                            "horizontal" -> SymmetryGuide.Mode.HORIZONTAL
                            else -> SymmetryGuide.Mode.OFF
                        }
                        activity.canvasView.setSymmetryMode(mode)
                        activity.canvasView.recenterSymmetry()
                    }
                    "overlay" -> when (arg) {
                        "brush" -> activity.showBrushTuneOverlay(anchorView = activity.brushButtons[activity.canvasView.toolState.brush])
                        "eraser" -> {
                            activity.setEditorMode(EditorMode.ERASER)
                            activity.showEraserTuneOverlay(anchorView = activity.eraserBtn)
                        }
                        "layers" -> activity.showLayersOverlay()
                        "dismiss" -> activity.overlayHost.dismiss()
                    }
                }
            }
        }
        benchReceiver = rx
        val filter = IntentFilter(StudioActivity.ACTION_BENCH_CMD)
        if (Build.VERSION.SDK_INT >= 33) {
            activity.registerReceiver(rx, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            activity.registerReceiver(rx, filter)
        }
    }

    fun unregister() {
        benchReceiver?.let { runCatching { activity.unregisterReceiver(it) } }
        benchReceiver = null
    }

    private fun drawParityTestStrokes() {
        val cv = activity.canvasView
        val w = cv.width.coerceAtLeast(1000)
        val h = cv.height.coerceAtLeast(1200)
        val cam = cv.camera
        val st = cv.toolState
        val worldScale = ProductBrush.worldScaleForZoom(st.widthScale, cam.scale)
        val x0 = w * 0.28
        val x1 = w * 0.72
        val ys = doubleArrayOf(h * 0.32, h * 0.40, h * 0.48)
        val pressures = floatArrayOf(0.25f, 0.50f, 0.85f)

        fun commitLine(sx0: Double, sy0: Double, sx1: Double, sy1: Double, p: Float, steps: Int = 36) {
            val pts = ArrayList<InputPoint>(steps + 1)
            for (i in 0..steps) {
                val t = i.toDouble() / steps
                val sx = sx0 + (sx1 - sx0) * t
                val sy = sy0 + (sy1 - sy0) * t
                pts.add(InputPoint(cam.worldX(sx, sy), cam.worldY(sx, sy), i * 8L, p, 0f))
            }
            cv.document.addStroke(st.brush, st.color, worldScale, PackedSamples.from(pts))
        }

        for (i in ys.indices) {
            commitLine(x0, ys[i], x1, ys[i], pressures[i])
        }
        // Sharp-cornered zigzag + overlapping X to verify joint caps & layered build-up.
        val zy0 = h * 0.55
        val zy1 = h * 0.63
        val zig = ArrayList<InputPoint>(49)
        val zSteps = 48
        for (i in 0..zSteps) {
            val seg = i / 12
            val localT = (i % 12) / 12.0
            val sx = x0 + (x1 - x0) * (i.toDouble() / zSteps)
            val sy = if (seg % 2 == 0) zy0 + (zy1 - zy0) * localT else zy1 - (zy1 - zy0) * localT
            zig.add(InputPoint(cam.worldX(sx, sy), cam.worldY(sx, sy), i * 8L, 0.45f, 0f))
        }
        cv.document.addStroke(st.brush, st.color, worldScale, PackedSamples.from(zig))
        commitLine(x0 + (x1 - x0) * 0.2, zy0, x0 + (x1 - x0) * 0.8, zy1, 0.40f, steps = 28)
        commitLine(x0 + (x1 - x0) * 0.2, zy1, x0 + (x1 - x0) * 0.8, zy0, 0.40f, steps = 28)
        cv.notifyExternalEdit(null)
    }

    /** Draw 3 horizontal strokes at fixed pressure p=0.55 across size settings (0.4x, 1.0x, 2.2x). */
    private fun drawSizeLadderStrokes() {
        val cv = activity.canvasView
        val w = cv.width.coerceAtLeast(1000)
        val h = cv.height.coerceAtLeast(1200)
        val cam = cv.camera
        val st = cv.toolState
        val x0 = w * 0.28
        val x1 = w * 0.72
        val ys = doubleArrayOf(h * 0.32, h * 0.42, h * 0.52)
        val scales = floatArrayOf(0.4f, 1.0f, 2.2f)
        for (i in scales.indices) {
            val worldScale = ProductBrush.worldScaleForZoom(scales[i], cam.scale)
            val pts = ArrayList<InputPoint>(37)
            for (k in 0..36) {
                val t = k.toDouble() / 36.0
                val sx = x0 + (x1 - x0) * t
                val sy = ys[i]
                pts.add(InputPoint(cam.worldX(sx, sy), cam.worldY(sx, sy), k * 8L, 0.55f, 0f))
            }
            cv.document.addStroke(st.brush, st.color, worldScale, PackedSamples.from(pts))
        }
        cv.notifyExternalEdit(null)
    }

    private fun drawPaletteParityMatrix() {
        val cv = activity.canvasView
        val w = cv.width.coerceAtLeast(1000)
        val h = cv.height.coerceAtLeast(1200)
        val cam = cv.camera
        val worldScale = ProductBrush.worldScaleForZoom(1.4f, cam.scale)
        val colors = PaletteColor.entries
        val topY = h * 0.16
        val botY = h * 0.86
        val rowStep = (botY - topY) / (colors.size - 1).coerceAtLeast(1)

        // 3 columns: Opaque Contour (0.20..0.38), Pencil (0.44..0.62), Marker over Black crossbar (0.68..0.86)
        val c1x0 = w * 0.20; val c1x1 = w * 0.38
        val c2x0 = w * 0.44; val c2x1 = w * 0.62
        val c3x0 = w * 0.68; val c3x1 = w * 0.86
        val crossX = (c3x0 + c3x1) * 0.5

        fun commitLine(
            brush: ProductBrush,
            color: PaletteColor,
            sx0: Double,
            sy0: Double,
            sx1: Double,
            sy1: Double,
            p: Float,
            scale: Float = worldScale,
            steps: Int = 20,
        ) {
            val pts = ArrayList<InputPoint>(steps + 1)
            for (i in 0..steps) {
                val t = i.toDouble() / steps
                val sx = sx0 + (sx1 - sx0) * t
                val sy = sy0 + (sy1 - sy0) * t
                pts.add(InputPoint(cam.worldX(sx, sy), cam.worldY(sx, sy), i * 8L, p, 0f))
            }
            cv.document.addStroke(brush, color, scale, PackedSamples.from(pts))
        }

        // Vertical Black crossbar underneath Column 3 to test Marker BlendMode.MULTIPLY
        commitLine(ProductBrush.CONTOUR, PaletteColor.BLACK, crossX, topY - 24.0, crossX, botY + 24.0, p = 0.90f, steps = 40)

        for ((idx, color) in colors.withIndex()) {
            val sy = topY + idx * rowStep
            commitLine(ProductBrush.CONTOUR, color, c1x0, sy, c1x1, sy, p = 0.95f)
            commitLine(ProductBrush.PENCIL, color, c2x0, sy, c2x1, sy, p = 0.70f)
            commitLine(ProductBrush.MARKER, color, c3x0, sy, c3x1, sy, p = 0.65f, scale = ProductBrush.worldScaleForZoom(1.0f, cam.scale))
        }
        cv.notifyExternalEdit(null)
    }

    private fun applyCanvasMove(spec: String) {
        val cv = activity.canvasView
        val cam = cv.camera
        val cx = cv.width * 0.5
        val cy = cv.height * 0.5
        val wx = cam.worldX(cx, cy)
        val wy = cam.worldY(cx, cy)
        val parts = spec.split(":")
        when (parts.firstOrNull()) {
            "pan" -> {
                val xy = parts.getOrNull(1)?.split(",") ?: return
                val dx = xy.getOrNull(0)?.toDoubleOrNull() ?: 0.0
                val dy = xy.getOrNull(1)?.toDoubleOrNull() ?: 0.0
                cam.left -= dx / cam.scale
                cam.top -= dy / cam.scale
            }
            "zoom" -> {
                val targetScale = parts.getOrNull(1)?.toDoubleOrNull() ?: return
                cam.scale = targetScale.coerceIn(0.2, 6.0)
                cam.left = wx - (cx * kotlin.math.cos(-cam.angleRad) - cy * kotlin.math.sin(-cam.angleRad)) / cam.scale
                cam.top = wy - (cx * kotlin.math.sin(-cam.angleRad) + cy * kotlin.math.cos(-cam.angleRad)) / cam.scale
            }
            "rotate" -> {
                val deg = parts.getOrNull(1)?.toDoubleOrNull() ?: return
                cam.angleRad = Math.toRadians(deg)
                cam.left = wx - (cx * kotlin.math.cos(-cam.angleRad) - cy * kotlin.math.sin(-cam.angleRad)) / cam.scale
                cam.top = wy - (cx * kotlin.math.sin(-cam.angleRad) + cy * kotlin.math.cos(-cam.angleRad)) / cam.scale
            }
            "reset" -> {
                cam.left = 0.0; cam.top = 0.0; cam.scale = 1.0; cam.angleRad = 0.0
            }
        }
        cv.notifyExternalEdit(null)
        cv.fullRefresh()
        cv.invalidate()
    }
}
