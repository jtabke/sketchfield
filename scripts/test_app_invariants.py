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
        src = self._read("app/src/main/kotlin/org/sketchfield/app/SketchCanvasView.kt")
        self.assertIn(") : View(context) {", src)
        self.assertNotIn("SurfaceView(context)", src)
        self.assertIn('RenderNode("committedScene")', src)
        self.assertIn("setUseCompositingLayer(", src)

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
        src = self._read("app/src/main/kotlin/org/sketchfield/app/StudioActivity.kt")
        self.assertNotIn("import android.widget.PopupWindow", src)
        self.assertNotIn("PopupWindow(", src)
        self.assertIn("autosaveRunnable", src)
        self.assertIn("pulseUiView(leftRail)", src)
        self.assertIn("configureFastUiChrome(leftRail)", src)
        self.assertIn("shouldDelayChildPressedState(): Boolean = false", src)

    def test_sqlite_store_reuses_open_scene_handle(self) -> None:
        src = self._read("platform/android/src/main/kotlin/org/sketchfield/platform/android/SqliteNotebookStore.kt")
        self.assertIn("acquireSceneDb(", src)
        self.assertIn("openSceneDb", src)

    def test_direct_gpu_vector_architecture_without_cpu_tile_cache(self) -> None:
        self.assertFalse((ROOT / "platform/android/src/main/kotlin/org/sketchfield/platform/android/TiledSceneCache.kt").exists())
        canvas = self._read("app/src/main/kotlin/org/sketchfield/app/SketchCanvasView.kt")
        renderer = self._read("platform/android/src/main/kotlin/org/sketchfield/platform/android/StrokeRenderer.kt")
        boox = self._read("platform/boox/src/main/kotlin/org/sketchfield/platform/boox/BooxTouchHelperBridge.kt")
        self.assertIn("renderer.drawScene(", canvas)
        self.assertIn("sealed interface CachedStroke", renderer)
        self.assertIn("closeHelper(flush = hasPendingRawInk)", boox)
        self.assertIn("configureFastUiChrome(", boox)

    def test_eink_frame_pacing_overlay_and_theme_best_practices(self) -> None:
        canvas = self._read("app/src/main/kotlin/org/sketchfield/app/SketchCanvasView.kt")
        overlay = self._read("app/src/main/kotlin/org/sketchfield/app/OverlayHost.kt")
        boox = self._read("platform/boox/src/main/kotlin/org/sketchfield/platform/boox/BooxTouchHelperBridge.kt")
        styles = self._read("app/src/main/res/values/styles.xml")
        pill = self._read("app/src/main/res/drawable/editor_pill_background.xml")
        self.assertIn("EINK_FRAME_PACE_MS", canvas)
        self.assertIn("scheduleInteractiveRedraw(", canvas)
        self.assertIn("MotionEvent.ACTION_POINTER_UP", canvas)
        self.assertIn("navRenderedCam", canvas)
        self.assertIn("navRawAngleRad", canvas)
        self.assertIn("releaseResources()", canvas)
        detach = re.search(r"override fun onDetachedFromWindow\(\)(.*?)\n    \}", canvas, re.S)
        self.assertIsNotNone(detach)
        self.assertNotIn("fastInk.release()", detach.group(1))
        self.assertIn("shouldDelayChildPressedState(): Boolean = false", overlay)
        self.assertIn("settleRegion(", boox)
        self.assertIn("EpdDeviceManager.enterAnimationUpdate", boox)
        self.assertIn("EpdDeviceManager.exitAnimationUpdate", boox)
        self.assertIn("exitFastNav(clear = false)", boox)
        self.assertIn("rawPausedForUi", boox)
        self.assertIn("flushPendingRawInk()", boox)
        self.assertIn("scheduleSync(delayMs = 240L)", boox)
        self.assertIn("UpdateMode.ANIMATION_QUALITY", boox)
        self.assertIn("setAppScopeRefreshMode(UpdateOption.FAST_QUALITY)", boox)
        self.assertIn("clearAppScopeUpdate(false)", boox)
        self.assertIn("useGCForNewSurface(false)", boox)
        self.assertIn("handwritingRepaint(", boox)
        self.assertIn("host.postOnAnimation", boox)
        self.assertIn("colorControlHighlight", styles)
        self.assertIn('state_activated="true"', pill)

    def test_generic_release_apk_blocks_vendor_sdk_in_gradle(self) -> None:
        src = self._read("app/build.gradle.kts")
        self.assertIn('if (booxApp) androidComponents.beforeVariants', src)
        self.assertIn('sourceSets["release"].java.srcDir("src/generic/kotlin")', src)


if __name__ == "__main__":
    unittest.main()
