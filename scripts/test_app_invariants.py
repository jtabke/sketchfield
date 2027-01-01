"""Automated architecture & performance invariant checks for the :app studio.

Discovered and run by `python3 -m unittest discover -s scripts -p 'test_*.py'` in CI so
known E Ink / BOOX latency regressions cannot silently slip back into the codebase.
"""

from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parent.parent


class AppArchitectureInvariantsTest(unittest.TestCase):
    def _read(self, rel: str) -> str:
        return (ROOT / rel).read_text(encoding="utf-8")

    def test_canvas_uses_gpu_view_and_rendernode_not_cpu_surfaceview(self) -> None:
        canvas = self._read("app/src/main/kotlin/org/sketchfield/app/SketchCanvasView.kt")
        pipeline = self._read("app/src/main/kotlin/org/sketchfield/app/CanvasRenderPipeline.kt")
        self.assertIn(") : View(context) {", canvas)
        self.assertNotIn("SurfaceView(context)", canvas)
        self.assertIn('RenderNode("committedScene")', pipeline)
        self.assertIn("setUseCompositingLayer(", pipeline)

    def test_switching_brush_or_color_never_clears_tile_cache(self) -> None:
        src = self._read("app/src/main/kotlin/org/sketchfield/app/SketchCanvasView.kt")
        m = re.search(r"var toolState: ToolState = ToolState\(\)(.*?)var paperPattern:", src, re.S)
        self.assertIsNotNone(m, "Could not locate toolState setter")
        setter = m.group(1)
        self.assertNotIn("field.brush != value.brush", setter)
        self.assertNotIn("field.color != value.color", setter)
        self.assertIn("if (toneChanged)", setter)

    def test_boox_tool_state_sync_is_deferred_and_never_blocks_ui_clicks(self) -> None:
        src = self._read("platform/boox/src/main/kotlin/org/sketchfield/platform/boox/BooxTouchHelperBridge.kt")
        m = re.search(r"override fun onToolStateChanged\((.*?)override fun onExternalSceneEdit", src, re.S)
        self.assertIsNotNone(m, "Could not locate onToolStateChanged")
        body = m.group(1)
        self.assertIn("scheduleSync(", body)
        self.assertNotIn("setStrokeStyle(", body)
        self.assertNotIn("closeRawDrawing(", body)

    def test_studio_uses_overlay_host_debounced_autosave_and_fast_rail_pulse(self) -> None:
        studio = self._read("app/src/main/kotlin/org/sketchfield/app/StudioActivity.kt")
        session = self._read("app/src/main/kotlin/org/sketchfield/app/NotebookSessionController.kt")
        self.assertNotIn("import android.widget.PopupWindow", studio)
        self.assertNotIn("PopupWindow(", studio)
        self.assertIn("autosaveRunnable", session)
        self.assertIn("sessionController", studio)
        self.assertIn("pulseUiView(leftRail)", studio)
        self.assertIn("configureFastUiChrome(leftRail)", studio)
        chrome = self._read("app/src/main/kotlin/org/sketchfield/app/StudioChromeBuilder.kt")
        self.assertIn("shouldDelayChildPressedState(): Boolean = false", chrome)

    def test_sqlite_store_reuses_open_scene_handle(self) -> None:
        src = self._read("platform/android/src/main/kotlin/org/sketchfield/platform/android/SqliteNotebookStore.kt")
        self.assertIn("acquireSceneDb(", src)
        self.assertIn("openSceneDb", src)

    def test_direct_gpu_vector_architecture_without_cpu_tile_cache(self) -> None:
        self.assertFalse((ROOT / "platform/android/src/main/kotlin/org/sketchfield/platform/android/TiledSceneCache.kt").exists())
        pipeline = self._read("app/src/main/kotlin/org/sketchfield/app/CanvasRenderPipeline.kt")
        compiler = self._read("platform/android/src/main/kotlin/org/sketchfield/platform/android/StrokeGeometryCompiler.kt")
        boox = self._read("platform/boox/src/main/kotlin/org/sketchfield/platform/boox/BooxTouchHelperBridge.kt")
        self.assertIn("renderer.drawScene(", pipeline)
        self.assertIn("sealed interface CachedStroke", compiler)
        self.assertIn("closeHelper(flush = hasPendingRawInk)", boox)
        self.assertIn("configureFastUiChrome(", boox)

    def test_eink_frame_pacing_overlay_and_theme_best_practices(self) -> None:
        canvas = self._read("app/src/main/kotlin/org/sketchfield/app/SketchCanvasView.kt")
        pipeline = self._read("app/src/main/kotlin/org/sketchfield/app/CanvasRenderPipeline.kt")
        engine = self._read("core/src/main/kotlin/org/sketchfield/v2/tools/CanvasGestureEngine.kt")
        overlay = self._read("app/src/main/kotlin/org/sketchfield/app/OverlayHost.kt")
        boox = self._read("platform/boox/src/main/kotlin/org/sketchfield/platform/boox/BooxTouchHelperBridge.kt")
        epd = self._read("platform/boox/src/main/kotlin/org/sketchfield/platform/boox/BooxEpdController.kt")
        styles = self._read("app/src/main/res/values/styles.xml")
        pill = self._read("app/src/main/res/drawable/editor_pill_background.xml")
        self.assertIn("EINK_FRAME_PACE_MS", pipeline)
        self.assertIn("scheduleInteractiveRedraw(", pipeline)
        self.assertIn("MotionEvent.ACTION_POINTER_UP", canvas)
        self.assertIn("navRenderedCam", engine)
        self.assertIn("navRawAngleRad", engine)
        self.assertIn("releaseResources()", canvas)
        detach = re.search(r"override fun onDetachedFromWindow\(\)(.*?)\n    \}", canvas, re.S)
        self.assertIsNotNone(detach)
        self.assertNotIn("fastInk.release()", detach.group(1))
        self.assertIn("shouldDelayChildPressedState(): Boolean = false", overlay)
        self.assertIn("settleRegion(", epd)
        self.assertIn("EpdDeviceManager.enterAnimationUpdate", epd)
        self.assertIn("EpdDeviceManager.exitAnimationUpdate", epd)
        self.assertIn("exitFastNav(clear = false)", boox)
        self.assertIn("rawPausedForUi", boox)
        self.assertIn("pauseHelper(", boox)
        self.assertIn("flushPendingRawInk()", boox)
        self.assertIn("scheduleSync(delayMs = 120L)", boox)
        self.assertIn("UpdateMode.ANIMATION_QUALITY", epd)
        self.assertIn("setAppScopeRefreshMode(UpdateOption.FAST_QUALITY)", epd)
        self.assertIn("clearAppScopeUpdate(false)", epd)
        self.assertIn("IDLE_SETTLE_DELAY_MS", epd)
        self.assertIn("cancelIdleSettle()", epd)
        self.assertNotIn("EpdDeviceManager.resetUpdateMode(", epd)
        self.assertIn("useGCForNewSurface(false)", boox)
        self.assertIn("handwritingRepaint(", epd)
        self.assertIn("host.postOnAnimation", epd)
        self.assertIn("colorControlHighlight", styles)
        self.assertIn('state_activated="true"', pill)

    def test_generic_release_apk_blocks_vendor_sdk_in_gradle(self) -> None:
        src = self._read("app/build.gradle.kts")
        self.assertIn('if (booxApp) androidComponents.beforeVariants', src)
        self.assertIn('sourceSets["release"].java.srcDir("src/generic/kotlin")', src)

    def test_wysiwyg_on_draw_never_recursively_invalidates_and_symmetry_accepts_stylus(self) -> None:
        boox = self._read("platform/boox/src/main/kotlin/org/sketchfield/platform/boox/BooxTouchHelperBridge.kt")
        epd = self._read("platform/boox/src/main/kotlin/org/sketchfield/platform/boox/BooxEpdController.kt")
        bridge = self._read("platform/android/src/main/kotlin/org/sketchfield/platform/android/FastInkBridge.kt")
        canvas = self._read("app/src/main/kotlin/org/sketchfield/app/SketchCanvasView.kt")
        pipeline = self._read("app/src/main/kotlin/org/sketchfield/app/CanvasRenderPipeline.kt")
        engine = self._read("core/src/main/kotlin/org/sketchfield/v2/tools/CanvasGestureEngine.kt")
        router = self._read("core/src/main/kotlin/org/sketchfield/v2/tools/GuideTouchRouter.kt")
        fill = self._read("app/src/main/kotlin/org/sketchfield/app/CanvasFillRunner.kt")
        fill_cache = self._read("platform/android/src/main/kotlin/org/sketchfield/platform/android/FillBitmapCache.kt")
        store = self._read("platform/android/src/main/kotlin/org/sketchfield/platform/android/SqliteNotebookStore.kt")
        session = self._read("app/src/main/kotlin/org/sketchfield/app/NotebookSessionController.kt")

        # Typed EPD frame signal + isolated controller, never calling View.invalidate in onDraw.
        self.assertIn("sealed interface FrameSignal", bridge)
        self.assertIn("internal class BooxEpdController", epd)
        self.assertNotIn("EpdController.invalidate(host, UpdateMode.ANIMATION_X)", boox)
        self.assertNotIn("EpdController.invalidate(host, UpdateMode.ANIMATION_X)", epd)
        m_ext = re.search(r"override fun onExternalSceneEdit\((.*?)override fun onNavigationChanged", boox, re.S)
        self.assertIsNotNone(m_ext)
        self.assertIn("pauseHelper(flush = false)", m_ext.group(1))
        self.assertIn("scheduleSync(delayMs = 120L)", m_ext.group(1))
        self.assertNotIn("closeHelper(", m_ext.group(1))

        # Pure-Kotlin gesture engine + guide router handles stylus + palm rejection + pointer down.
        self.assertIn("PointerTool.STYLUS", router)
        self.assertIn("shouldYieldSymmetryDrag", router)
        self.assertIn("GuideTouchRouter.hitTestSymmetry", engine)
        self.assertIn("PointerAction.POINTER_DOWN", engine)

        # Live symmetry drafts mirror on GPU Canvas matrices instead of cloning 4x PackedSamples per frame.
        m_draw = re.search(r"private fun drawOverlaysAndDrafts\((.*?)private fun performFillAt", canvas, re.S)
        self.assertIsNotNone(m_draw)
        self.assertIn("drawWithSymmetryMirrors(", m_draw.group(1))
        self.assertNotIn("symmetry.mirrorBatches(", m_draw.group(1))

        # Async snapshot-based fill runner + byte-budgeted fill bitmap cache.
        self.assertIn("fun executeAsync(", fill)
        self.assertIn("SceneDocument.Snapshot", fill)
        self.assertIn("MAX_FILL_CACHE_BYTES", fill_cache)

        # Scene/nav backdrops flatten FillObject scenes into a single Bitmap texture (preventing
        # HWUI GrResourceCache per-fill texture thrashing), delegate invalidation planning to
        # pure-Kotlin BackdropCachePlanner, use incremental SQLite saves, and generate thumbnails off UI thread.
        planner = self._read("core/src/main/kotlin/org/sketchfield/v2/canvas/BackdropCachePlanner.kt")
        self.assertIn("val hiddenIds: Set<Long>", planner)
        self.assertIn("BackdropCachePlanner", pipeline)
        self.assertIn("sceneBitmap", pipeline)
        self.assertIn("navBitmap", pipeline)
        self.assertIn("sceneNode.discardDisplayList()", pipeline)
        self.assertIn("navNode.discardDisplayList()", pipeline)
        self.assertNotIn("EpdController.refreshScreenRegion(", epd)
        # Partial-line vector erasing uses StrokeSplitter + atomic replaceObjects + live preview.
        tool = self._read("core/src/main/kotlin/org/sketchfield/v2/tools/CanvasTool.kt")
        self.assertIn("EraserStyle.PARTIAL", tool)
        self.assertIn("StrokeSplitter.eraseCircle(", tool)
        self.assertIn("document.replaceObjects(", tool)
        self.assertIn("partialPreviewStrokes", canvas)

        self.assertIn("trackedSavedObjects", store)
        self.assertIn("CONFLICT_REPLACE", store)
        self.assertIn("saveExecutor.execute", session)

    def test_studio_uses_typed_preferences_instead_of_raw_prefs(self) -> None:
        self.assertTrue(
            (ROOT / "app/src/main/kotlin/org/sketchfield/app/StudioPreferences.kt").exists(),
            "StudioPreferences.kt must exist for typed studio preference access",
        )
        for rel in (
            "app/src/main/kotlin/org/sketchfield/app/StudioActivity.kt",
            "app/src/main/kotlin/org/sketchfield/app/StudioToolSheets.kt",
            "app/src/main/kotlin/org/sketchfield/app/StudioWorkspaceSheets.kt",
        ):
            src = self._read(rel)
            self.assertNotIn("prefs.edit()", src, f"Raw prefs.edit() found in {rel}")
            self.assertIsNone(
                re.search(r"\bprefs\.get(Boolean|Int|Long|Float|String|StringSet|All)\s*\(", src),
                f"Raw SharedPreferences prefs.get*() call found in {rel}",
            )

    def test_canvas_delegates_fast_ink_to_coordinator_and_stays_compact(self) -> None:
        coordinator_path = ROOT / "app/src/main/kotlin/org/sketchfield/app/FastInkCoordinator.kt"
        self.assertTrue(
            coordinator_path.exists(),
            "FastInkCoordinator.kt must exist to isolate FastInkBridge lifecycle management",
        )
        canvas = self._read("app/src/main/kotlin/org/sketchfield/app/SketchCanvasView.kt")
        self.assertIn("FastInkCoordinator", canvas)
        loc = len(canvas.splitlines())
        self.assertLess(
            loc,
            820,
            f"SketchCanvasView.kt grew to {loc} LOC (limit: < 820 LOC); keep responsibilities delegated",
        )

    def test_pencil_shader_immutable_and_ribbon_winding_consistent(self) -> None:
        renderer = self._read("platform/android/src/main/kotlin/org/sketchfield/platform/android/StrokeRenderer.kt")
        draw_fn_idx = renderer.index("private fun drawCompiledStrokeGeometry(")
        companion_idx = renderer.index("private companion object")
        draw_body = renderer[draw_fn_idx:companion_idx]
        self.assertNotIn(
            "setLocalMatrix(",
            draw_body,
            "Never mutate BitmapShader.setLocalMatrix() inside drawCompiledStrokeGeometry (causes SkShader churn & RenderNode hazards)",
        )
        compiler = self._read("platform/android/src/main/kotlin/org/sketchfield/platform/android/StrokeGeometryCompiler.kt")
        self.assertNotIn(
            "Path.Direction.CW",
            compiler,
            "Ribbon start/end/joint caps must use Path.Direction.CCW to match appendRibbonToPath winding (prevents endpoint holes)",
        )
        eink_ui = self._read("app/src/main/kotlin/org/sketchfield/app/EinkUi.kt")
        sq_idx = eink_ui.index("internal class SquigglePreviewDrawable")
        sq_end = eink_ui.index("internal fun Context.einkSheetColumn", sq_idx)
        sq_body = eink_ui[sq_idx:sq_end]
        self.assertIn(
            "previewStrokeRenderer.drawStroke(",
            sq_body,
            "SquigglePreviewDrawable must render through StrokeRenderer.drawStroke so popover previews match real canvas strokes",
        )
        self.assertNotIn(
            "canvas.drawLine(",
            sq_body,
            "SquigglePreviewDrawable must not fake brush strokes with canvas.drawLine",
        )
        boox_bridge = self._read("platform/boox/src/main/kotlin/org/sketchfield/platform/boox/BooxTouchHelperBridge.kt")
        self.assertNotIn(
            ".smoothed(",
            boox_bridge,
            "BooxTouchHelperBridge must commit unsmoothed raw points so rerender aligns 1:1 with BOOX live raw ink",
        )
        self.assertIn(
            "MotionEvent.AXIS_TILT",
            boox_bridge,
            "BooxTouchHelperBridge must capture AXIS_TILT for tilt-sensitive Pencil rerender parity",
        )
        self.assertNotIn(
            "setFilterRepeatMovePoint(",
            boox_bridge,
            "Onyx SDK setFilterRepeatMovePoint() mistakenly calls setPenUpRefreshEnabled(); never call it",
        )
        self.assertNotIn(
            ".setRawDrawingEnabled(true)",
            boox_bridge,
            "setRawDrawingEnabled(true) calls resetPenDefaultRawDrawing() and wipes style/width; use setRawInputReaderEnable(true) + setRawDrawingRenderEnabled(true)",
        )
        self.assertNotIn(
            "maxOf(0.55f,",
            compiler,
            "StrokeGeometryCompiler minStep must scale with stroke width (no fixed 0.55 world-unit floor that chords zoomed-in curves)",
        )


if __name__ == "__main__":
    unittest.main()
