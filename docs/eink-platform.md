# E Ink Platform Engineering Rules (`:app`)

Sketchfield is designed E Ink-first. Every UI control, gesture, and rendering path must obey these
rules from line 1 (and many are enforced automatically in `scripts/test_app_invariants.py`,
`BrushParityGuardTest`, and `scripts/verify-boox-app`):

## 1. Frame Spacing (~30 Hz EPD Ceiling)
- **Never pump unbuffered 120–240 Hz input directly into `invalidate()` or `EpdController.invalidate()`.**
  - Always ingest every raw sample into state/camera/stroke points immediately for geometric accuracy.
  - Pace visual redraws for all continuous canvas gestures (pan, zoom, spin, Marker/White drawing,
    Shapes, Lasso, Selection drag, Floating Ruler, Symmetry axis, Pen Calibration) to **≥ 32 ms**
    (`EINK_FRAME_PACE_MS`) so frames never queue up behind the EPD controller and create trailing
    "momentum" overshoot after lift.
  - Pace continuous `SeekBar` drags to **≥ 48 ms**, always committing the exact final value in
    `onStopTrackingTouch`.

## 2. Official BOOX SDK Refresh Lifecycle & Post-Swap Settle
- **App-scope mode (`UpdateOption.FAST_QUALITY`)**: Apply `EpdController.setAppScopeRefreshMode(UpdateOption.FAST_QUALITY)`
  on `onResume` and `EpdController.clearAppScopeUpdate(false)` on `onPause`/`release` so UI chrome,
  menus, and sliders stay responsive without ever leaking EPD state to other apps. Disable jarring
  black flashes on new surfaces via `EpdController.useGCForNewSurface(false)`.
- **Static chrome (`topBar`, `leftRail`, `selectionBar`, `overlayHost`)**: Configure
  `EpdController.setViewDefaultUpdateMode(view, UpdateMode.ANIMATION_QUALITY)` and refresh active
  rail flips via `view.postOnAnimation { EpdController.invalidate(view, UpdateMode.ANIMATION_QUALITY) }`
  (avoids the redundant `SwapBuffers` VSYNC wait triggered by `EpdController.postInvalidate`).
- **Active drags (Pan/Zoom/Spin, Ruler, Symmetry, Selection, Marker/White)**: Use BOOX's official
  high-level wrapper `EpdDeviceManager.enterAnimationUpdate(true)` on down and
  `EpdDeviceManager.exitAnimationUpdate(clear)` on up (`ACTION_POINTER_UP` / `ACTION_UP`), with
  regional `EpdController.refreshScreenRegion(..., UpdateMode.ANIMATION_X)` during strokes and
  post-swap `EpdController.handwritingRepaint(host, rect)` after `SwapBuffers` to clear ghosting.
- **Overlay dismiss**: Wipe only the dismissed card's screen rectangle via regional
  `EpdController.handwritingRepaint(host, rect)` — zero full-screen flash, zero card-border ghosting.

## 3. Direct-GPU Vector Rendering (No Fragile CPU Tile Caches)
- Keep `SketchCanvasView` a hardware-accelerated GPU `View` (never CPU software `SurfaceView`).
- Compile committed stroke geometry once into origin-relative world-space `Path`s (preserving full
  `Double` precision across the infinite canvas) and draw directly under the GPU camera matrix on
  pan/zoom/spin. Never introduce LRU CPU bitmap tile caches that can evict or drop strokes mid-pan.
- Use a single GPU VRAM `RenderNode` (`setUseCompositingLayer(true)`) strictly as the O(1) backdrop
  during live WYSIWYG strokes.

## 4. Zero LCD Animations & Zero Artificial Tap Delays
- Override `shouldDelayChildPressedState() = false` and `isScrollbarFadingEnabled = false` on every
  `ScrollView` hosting buttons (`leftRail`, `OverlayHost`) to remove Android's 100 ms tap delay.
- Zero Material ripples (`colorControlHighlight = transparent`), zero window transitions
  (`windowAnimationStyle = @null`), zero `PopupWindow`s (all sheets go through root `OverlayHost`).
- Every selectable pill/button selector XML must provide explicit `state_activated="true"` contrast.

## 5. Non-Blocking Raw Ink & Persistence Boundaries
- Never invoke BOOX `TouchHelper` IPC synchronously inside UI clicks (`onToolStateChanged` coalesces
  at 80 ms and flushes immediately on stylus `ACTION_DOWN`).
- Whenever `TouchHelper` closes (two fingers down, overlay open, switch to Marker/White/Eraser),
  always flush uncommitted raw strokes (`closeHelper(flush = hasPendingRawInk)`).
- Debounce SQLite WAL autosaves (≥ 1.2 s idle) and reuse the open scene database handle.

## 6. High-Contrast Monochrome Chrome & Kaleido 3 Color Discipline
- **Zero pale-gray surface shading:** Use pure `#FFFFFF` white for cards, inputs, thumbnails, and
  toolbars (avoid `#FAFAFA` / `#F7F7F7` / `#EAEAEA` fills that dither into blotchy noise on Kaleido 3).
- **Bold structural lines:** Use pure `#000000` ink, `#3A3A3A` secondary labels, ≥ `1.5 dp` `#4A4A4A`
  dividers/card borders, `2.5 dp` `#000000` active borders, and hard solid-black `3 dp` modal drop
  shadows (never translucent alpha shadows).
- **Kaleido 3 raw-ink octant stability:** BOOX's hardware raw-ink overlay quantizes chromatic RGB
  channels sharply around `128`. Every color in `PaletteColor` must stay in the same RGB octant
  between its committed RGB and its Pencil white-tinted live preview (enforced by
  `BrushParityGuardTest.kaleido3PaletteNeverCrossesHardwareRawInkOctantOnPencilTint`), and the
  left-rail quick accents must span Kaleido 3's 6 distinct native RGB/CMY primaries/secondaries.
