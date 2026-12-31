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
}
