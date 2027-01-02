<div align="center">
  <img src="docs/design/sketchfield-mark.svg" alt="Sketchfield logo" width="88" height="88" />
  <h1>Sketchfield</h1>
  <p><strong>Infinite-canvas vector sketching, built from the ground up for E Ink.</strong></p>
  <p>
    <a href="https://github.com/jtabke/sketchfield/actions/workflows/check.yml"><img src="https://github.com/jtabke/sketchfield/actions/workflows/check.yml/badge.svg" alt="Portable checks" /></a>
    <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache--2.0-171717?style=flat-square" alt="Apache-2.0 License" /></a>
    <img src="https://img.shields.io/badge/Kotlin-2.1-171717?style=flat-square" alt="Kotlin 2.1" />
    <img src="https://img.shields.io/badge/Platform-Android%2010%2B%20%C2%B7%20E%20Ink-171717?style=flat-square" alt="Android 10+ · E Ink" />
    <img src="https://img.shields.io/badge/Storage-Local--First%20SQLite-171717?style=flat-square" alt="Local-First SQLite" />
  </p>
</div>

<p align="center">
  <img src="docs/design/social-preview.png" alt="Sketchfield banner" width="760" />
</p>

Sketchfield (launcher label **Sketch**) is a local-first, two-dimensional infinite-canvas product-sketching studio engineered specifically for E Ink tablets, validated on the **BOOX Note Air 3 C (Android 12, Kaleido 3)**. Its pure-Kotlin scene engine (`core/`) has zero Android or vendor SDK dependencies, paired with a direct-GPU hardware-accelerated renderer (`platform/android/`), an opt-in BOOX direct-pen bridge (`platform/boox/`), and a high-contrast monochrome E Ink studio UI (`app/`).

> **Status: Active v2 alpha & hardware validation.** Treat installed builds as alpha software and keep exports of important sketches.

## Why Sketchfield?

| Pillar | What you get |
| --- | --- |
| **Built for E Ink, not ported to it** | Pure `#FFFFFF` / `#000000` chrome with zero gray dithering, ~30 Hz EPD frame pacing (`≥ 32 ms`), clean post-pan anti-ghost settles, and opt-in BOOX raw-ink handoff. |
| **Fast on real, dense sketches** | Direct-GPU compiled world-space paths, O(1) incremental stroke append, single-texture fill backdrops (`BackdropCachePlanner`), and 4-way symmetry live preview staying under `~5 ms` per frame. |
| **Precision vector drafting** | 6 product-sketching brushes (Pencil, Fineliner, Contour, Chisel, Brush, Marker), Solid/Dashed/Dotted lines, analytical **Partial-Line** & **Whole-Stroke** vector erasing, async **Flood Fill**, live hold-to-snap shapes, draggable **Floating Ruler**, and **4-Way Symmetry**. |
| **Private & local-first** | One SQLite WAL database per sketch, nested folders, crisp **PNG** and vector **SVG** export, zero accounts, zero telemetry, Apache-2.0 licensed. |

## Studio screenshots

*Captured directly on a BOOX Note Air 3 C using the disposable in-memory `./scripts/capture-screenshots` showcase fixture:*

| Infinite Canvas & Drafting Grid | Anchored Brush & Kaleido 3 Palette | Partial-Line Eraser & 1:1 Preview |
| :---: | :---: | :---: |
| <img src="docs/screenshots/studio-canvas.png" alt="Sketchfield studio canvas with dot grid and product sketch" width="280" /> | <img src="docs/screenshots/brush-popover.png" alt="Anchored Brush Size and Kaleido 3 Color popover" width="280" /> | <img src="docs/screenshots/eraser-popover.png" alt="Anchored Partial-Line and Whole-Stroke Eraser popover with 1:1 live size preview" width="280" /> |

## Highlights

- **Direct-GPU infinite canvas & E Ink frame pacing:** Smooth two-finger pan, pinch-zoom (10%–1200%), and free rotation with live 90° snap (optional rotation lock). Strokes compile once to origin-relative world-space paths rendered under the GPU camera matrix, backed by single-texture `sceneBitmap` / `navBitmap` compositing for fill-heavy scenes (`CanvasRenderPipeline` + `BackdropCachePlanner`), O(1) live stroke append, ~30 Hz EPD pacing, and clean post-swap anti-ghost settles.
- **5 product-sketching brushes & Kaleido 3 palette:** **Pencil** (with Wacom EMR tilt shading + graphite tooth), **Fineliner**, **Contour pen**, **Copic Marker** (real-time overlapping `MULTIPLY` buildup), and **Brush** (including opaque white highlights). Constant screen-space brush sizing across all zoom levels (`0.35×–5.0×` exponential range with Fine / Med / Bold / XL presets), calibrated for BOOX raw ink parity and Kaleido 3 hardware octants (6 native left-rail accents: Red, Yellow, Green, Teal, Blue, Purple + 4 sketching neutrals).
- **Analytical Partial-Line Eraser & Async Flood Fill:** Switch between **Partial** (splits vector strokes cleanly along the eraser path while preserving color fills underneath) and **Whole Stroke** erasing from an anchored popover with a **1:1 live size & cut-gap preview**. Includes background-computed **Flood Fill** (with 4-way symmetry support) and byte-budgeted `FillBitmapCache`.
- **Live hold-to-snap shapes & drafting guides:** Hold the stylus still at the end of a stroke (`~380 ms`) to snap live — *while the pen is still down* — into crisp straight lines (continuously aimable at any angle), rectangles/squares, triangles, or circles/ellipses. Also includes a **Shape tool**, draggable/rotatable **Floating Ruler**, **Symmetry Mirror** (Vertical, Horizontal, 4-Way Quad), **Lasso selection** with an icon-driven floating action pill anchored right beside selected strokes, **Text annotations**, and **Paper tones & drafting grids** (Blank, Dot, Square, Lined, Isometric 30°).
- **High-contrast E Ink chrome, Focus mode & Directory:** Pure `#FFFFFF` surfaces with `#000000` ink, crisp `1.5–2.5 dp` borders, tool-anchored hard-shadow popovers, full-bleed Focus mode (zero canvas shift when hiding chrome), in-app **Stylus & Pressure** calibration pad, multi-layer stack (visibility, lock, opacity, duplicate, merge down, clear, reorder), **Quick Folder Tree** popover, tap-title instant keyboard rename, and a full-screen **Directory & Folder Browser** with live sketch thumbnails.
- **Local-first SQLite WAL & portable exports:** One lightweight WAL database per sketch (`SqliteNotebookStore`) with nested folders and debounced background autosaves, plus crisp **PNG** and vector **SVG** export.

## Gestures & shortcuts

| Interaction | Action |
| --- | --- |
| **Stylus** | Draw, erase, or fill with the active tool (fingers never deposit ink) |
| **Two-finger drag / pinch / twist** | Pan, zoom (10%–1200%), and rotate canvas (live 90° cardinal snap) |
| **Two-finger / three-finger tap** | Undo / Redo *(works in Focus mode)* |
| **Hold stylus still (~380 ms)** | Live-snap to straight line, rectangle, triangle, circle, or ellipse (aim line endpoint before lifting) |
| **Re-tap active brush or color swatch** | Open anchored Brush Size & Color popover |
| **Re-tap active Eraser** | Open anchored Eraser popover (Partial / Whole Stroke + 1:1 size preview) |
| **Tap `←` / `📁` / Sketch title** | Return to full Directory / open Quick Folder Tree / immediately rename sketch |
| **Tap `100%` zoom pill** | Toggle between `100% · 0°` (centered inside canvas chrome) and Fit-to-sketch |
| **Lasso select** | Circle strokes to show floating action bar (Duplicate, Rotate 90°, Bigger/Smaller, Color, Front, Delete) |
| **Floating Ruler / Symmetry Mirror** | Toggle from `⋮`; drag/twist ruler with fingers, tap `×` badge to dismiss |

## Architecture

One pure-Kotlin engine, zero vendor dependencies in generic builds, and cleanly separated platform adapters:

```mermaid
flowchart LR
    Input["Stylus & Touch Input<br/>Android MotionEvent / Opt-in BOOX TouchHelper"] --> Canvas["SketchCanvasView (app/)<br/>CanvasRenderPipeline, Gestures, Live Snap, Guides"]
    UI["High-Contrast E Ink Chrome<br/>StudioActivity, StudioChromeBuilder, OverlayHost, Sheets"] --> Canvas
    Canvas --> Renderer["StrokeRenderer & FillBitmapCache (platform/android/)<br/>Compiled World Paths, Single-Texture Backdrops, Async Fills"]
    Canvas --> Core["Pure-Kotlin core/ (JVM)<br/>SceneDocument, StrokeSplitter, BackdropCachePlanner, BrushSpec, V2SvgExport"]
    UI --> Store["SqliteNotebookStore (platform/android/)<br/>Per-Sketch SQLite WAL + Folders + Thumbnails"]
```

See [docs/eink-platform.md](docs/eink-platform.md) for E Ink frame pacing, BOOX refresh lifecycle, Kaleido 3 color discipline, and contrast rules, and [docs/architecture.md](docs/architecture.md) for system boundaries.

## Install & auto-update

Download the latest APK directly from [GitHub Releases](https://github.com/jtabke/sketchfield/releases) (published with `.sha256` checksums):

- **BOOX E Ink tablets (recommended for BOOX):** Download `sketchfield-v*-boox-*.apk` for ~12 ms direct-pen raw ink, BOOX EPD refresh control, and native Charcoal parity.
- **Other Android 10+ tablets:** Download `sketchfield-v*-generic-*.apk` (100% open-source portable build, zero vendor SDKs).

- **Direct download:** Grab the latest `sketchfield-v*-generic-release.apk` from [GitHub Releases](https://github.com/jtabke/sketchfield/releases/latest) and install over any previous release without clearing app data.
- **Auto-update with [Obtainium](https://github.com/ImranR98/Obtainium):** Tap **Add App**, paste `https://github.com/jtabke/sketchfield`, enable *Include prereleases* (during alpha), and Obtainium tracks new signed GitHub Releases automatically.
- **APK signing certificate SHA-256:** `C7:80:86:70:11:6C:F3:E0:26:53:7B:16:ED:73:26:00:67:6A:F0:19:09:88:C8:5E:B6:C9:77:B4:41:03:A4:59`
- See [docs/distribution.md](docs/distribution.md) for Obtainium, IzzyOnDroid, and F-Droid reproducible build details.

## Build on Linux

Prerequisites: x86-64 Linux, Bash, Git, and a working local Docker Engine. No Android Studio, account, signing secret, or vendor SDK is required for the portable build.

### Build & install the generic Sketchfield APK

```sh
./scripts/lab-build :core:test :app:lintDebug :app:assembleDebug
```

Output APK: `app/build/outputs/apk/debug/app-debug.apk`.

Install onto a USB-connected Android tablet *(always use `install -r` — never uninstall or clear app data when updating an existing installation)*:

```sh
adb devices -l
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n org.sketchfield.prototype.editor/org.sketchfield.app.StudioActivity
```

### Opt-in BOOX Note Air 3 C build & verification

```sh
./scripts/verify-boox-app --build
./scripts/bench-boox-heavy
./scripts/capture-screenshots
```

- `verify-boox-app --build` builds `-PbooxApp=true :app:assembleDebug`, installs in place with `adb install -r`, runs rail-tap and stroke stress checks, asserts UI + RenderThread frame-time budgets via `dumpsys gfxinfo`, and verifies zero runtime errors.
- `bench-boox-heavy` launches a disposable in-memory 2-layer / 48-fill / 200-stroke scene (never touching user notebooks) and benchmarks 9 real-world scenarios including 4-way Pencil/Marker/Eraser, Partial-Line split + Undo, Fill + Undo, and rotated zoom/pan frame budgets.
- `capture-screenshots` launches the disposable in-memory `DemoShowcaseFixture` (zero SQLite writes — never touches or pollutes user notebooks) and regenerates `docs/screenshots/` and Fastlane store screenshots cleanly.

### Run the full portable CI check

Matches [`.github/workflows/check.yml`](.github/workflows/check.yml):

```sh
python3 -m unittest discover -s scripts -p 'test_*.py' && \
  ./scripts/lab-build :probe:testDebugUnitTest :probe:lintDebug :probe:assembleDebug \
    :core:test :app:lintDebug :app:assembleDebug :app:assembleRelease
```

### Build & measure the Phase 0 control probe

`./scripts/lab-build` with no arguments runs JVM tests, Android lint, and builds the standalone control APK (`probe/build/outputs/apk/debug/probe-debug.apk`):

```sh
./scripts/lab-build
adb install -r probe/build/outputs/apk/debug/probe-debug.apk
adb shell am start -n org.sketchfield.probe/.ProbeActivity
python3 scripts/latency.py capture captures/baseline.json --workload W0-40-dots --preset "$PRESET"
```

See the [latency guide](docs/latency.md) and [BOOX pen lab](docs/boox-pen-lab.md) for A/B experiments and scoring. **Event-to-app-draw is not pen-to-visible-ink.**

## Repository layout

| Path | Responsibility |
| --- | --- |
| [`app/`](app/) | Android Sketchfield Studio (`StudioActivity`, `StudioChromeBuilder`, `SketchCanvasView`, `CanvasRenderPipeline`, `DirectoryView`, `OverlayHost`, `EinkUi`, and anchored tool sheets) |
| [`core/`](core/) | Pure-Kotlin v2 engine (`SceneDocument`, `StrokeSplitter`, `BackdropCachePlanner`, `BrushSpec`, `DraftingGuides`, `ShapeInk`, `CanvasTool`, `TileViewport`, `V2SvgExport`) and JVM tests |
| [`platform/android/`](platform/android/) | Android GPU stroke renderer (`StrokeRenderer`), `FillBitmapCache`, SQLite WAL sketchbook store (`SqliteNotebookStore`), and `FastInkBridge` contract |
| [`platform/boox/`](platform/boox/) | Opt-in BOOX `TouchHelper` & EPD refresh bridge (`BooxTouchHelperBridge`, never packaged in generic releases) |
| [`probe/`](probe/) | Disposable Phase 0 Android control and BOOX lab A/B experiments |
| [`scripts/`](scripts/) | Container build wrapper (`lab-build`), on-device BOOX verifiers (`verify-boox-app`, `bench-boox-heavy`), architecture guardrails (`test_app_invariants.py`), and latency tools |
| [`docs/eink-platform.md`](docs/eink-platform.md) | E Ink frame pacing, BOOX refresh lifecycle, contrast rules, and Kaleido 3 color calibration |
| [`docs/architecture.md`](docs/architecture.md) | Input ownership, live-to-final handoff, coordinates, editing, and storage design |
| [`docs/distribution.md`](docs/distribution.md) | Release signing identity, Obtainium auto-updates, and IzzyOnDroid / F-Droid checklist |
| [`docs/research.md`](docs/research.md) | Technical landscape, product references, rendering alternatives, and BOOX pen-path reuse record |
| [`docs/roadmap.md`](docs/roadmap.md) | Decision gates, what to build next, and exit criteria |
| [`CHANGELOG.md`](CHANGELOG.md) | Notable unreleased changes and milestones |
| [`CONTRIBUTING.md`](CONTRIBUTING.md) | Pinned toolchain, native Linux / Android Studio setup, device rules, and review checklist |

## Licensing

Original Sketchfield code is licensed under the [Apache License, Version 2.0](LICENSE) (see also [NOTICE](NOTICE)). The [reuse review](docs/research.md#reuse-and-license-review) is not a grant to distribute third-party SDKs.
