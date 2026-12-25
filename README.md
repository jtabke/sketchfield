<div align="center">
  <img src="docs/design/sketchfield-mark.svg" alt="Sketchfield logo" width="72" height="72" />
  <h1>Sketchfield</h1>
  <p><em>Space to think. Freedom to draw.</em></p>
  <p>
    <a href="https://github.com/jtabke/sketchfield/actions/workflows/check.yml"><img src="https://github.com/jtabke/sketchfield/actions/workflows/check.yml/badge.svg" alt="Portable checks" /></a>
    <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache--2.0-171717?style=flat-square" alt="Apache-2.0 License" /></a>
    <img src="https://img.shields.io/badge/Kotlin-2.1-171717?style=flat-square" alt="Kotlin 2.1" />
    <img src="https://img.shields.io/badge/Platform-Android%2010%2B%20%C2%B7%20E%20Ink-171717?style=flat-square" alt="Android 10+ · E Ink" />
    <img src="https://img.shields.io/badge/Storage-Local--First%20SQLite-171717?style=flat-square" alt="Local-First SQLite" />
  </p>
</div>

Sketchfield is a local-first, two-dimensional infinite-canvas product-sketching studio engineered from the ground up for E Ink tablets, starting with the **BOOX Note Air 3 C (Android 12, Kaleido 3)**. Its pure-Kotlin scene engine (`core/`) has zero Android or vendor SDK dependencies, paired with a direct-GPU hardware-accelerated Android renderer (`platform/android/`), an opt-in BOOX direct-pen bridge (`platform/boox/`), and a high-contrast E Ink monochrome studio UI (`app/`).

> **Status: Active v2 alpha & hardware validation.** Treat installed builds as alpha software and keep exports of important sketches.

## Highlights

- **Direct-GPU infinite vector canvas & E Ink frame pacing:** Smooth two-finger pan, pinch-zoom (10%–1200%), and free rotation with live 90° snap (optional rotation lock). Strokes compile once to origin-relative world-space paths rendered directly under the GPU camera matrix (`RenderNode` backdrop for O(1) live strokes) with ~30 Hz EPD pacing (`≥ 32 ms`) and clean post-swap anti-ghost settles.
- **5 product-sketching brushes & Kaleido 3 palette:** **Pencil** (with Wacom EMR tilt shading + graphite tooth), **Fineliner**, **Contour pen**, **Copic Marker** (real-time overlapping `MULTIPLY` buildup), and **Brush** (including opaque white highlights). Constant screen-space brush sizing across all zoom levels (`0.35×–5.0×` exponential range with Fine / Med / Bold / XL presets), calibrated for BOOX raw ink parity and Kaleido 3 hardware octants (6 native left-rail accents: Red, Yellow, Green, Teal, Blue, Purple + 4 sketching neutrals).
- **Live hold-to-snap shapes & drafting guides:** Hold the stylus still at the end of a stroke (`~380 ms`) to snap live — *while the pen is still down* — into crisp straight lines (continuously aimable at any angle), rectangles/squares, triangles, or circles/ellipses. Also includes a **Shape tool**, draggable/rotatable **Floating Ruler**, **Symmetry Mirror** (Vertical, Horizontal, Quad), **Lasso selection** with an icon-driven floating action pill anchored right beside selected strokes, **Text annotations**, and **Paper tones & drafting grids** (Blank, Dot, Square, Lined, Isometric 30°).
- **High-contrast E Ink chrome, Focus mode & Directory:** Pure `#FFFFFF` surfaces with zero gray background dithering, `#000000` ink, crisp `1.5–2.5 dp` borders and hard-shadow modals, full-bleed Focus mode (zero canvas shift when hiding chrome), in-app **Stylus & Pressure** calibration pad, multi-layer stack (visibility, lock, opacity, duplicate, merge down, clear, reorder), **Quick Folder Tree** popover, tap-title instant keyboard rename, and a full-screen **Directory & Folder Browser** with live sketch thumbnails.
- **Local-first SQLite WAL & portable exports:** One lightweight WAL database per sketch (`SqliteNotebookStore`) with nested folders and debounced background autosaves, plus crisp **PNG** and vector **SVG** export.

## Gestures & shortcuts

| Interaction | Action |
| --- | --- |
| **Stylus** | Draw with the active brush (fingers never deposit ink) |
| **Two-finger drag / pinch / twist** | Pan, zoom (10%–1200%), and rotate canvas (live 90° cardinal snap) |
| **Two-finger / three-finger tap** | Undo / Redo *(works in Focus mode)* |
| **Hold stylus still (~380 ms)** | Live-snap to straight line, rectangle, triangle, circle, or ellipse (aim line endpoint before lifting) |
| **Re-tap active brush or active color swatch** | Open Brush Size & Color sheet |
| **Tap `←` / `📁` / Sketch title** | Return to full Directory / open Quick Folder Tree / immediately rename sketch with keyboard |
| **Tap `100%` zoom pill** | Toggle between `100% · 0°` and Fit-to-sketch |
| **Lasso select** | Circle strokes to show floating action bar (Duplicate, Rotate 90°, Bigger/Smaller, Color, Front, Delete) |
| **Floating Ruler / Symmetry Mirror** | Toggle from `⋮`; drag/twist ruler with fingers, tap `×` badge to dismiss |

## Architecture

One pure-Kotlin engine, zero vendor dependencies in generic builds, and cleanly separated platform adapters:

```mermaid
flowchart LR
    Input["Stylus & Touch Input<br/>Android MotionEvent / Opt-in BOOX TouchHelper"] --> Canvas["SketchCanvasView (app/)<br/>GPU RenderNode, Gestures, Live Snap, Guides"]
    UI["High-Contrast E Ink Chrome<br/>StudioActivity, DirectoryView, OverlayHost, Sheets"] --> Canvas
    Canvas --> Renderer["StrokeRenderer (platform/android/)<br/>Compiled World Paths, Graphite & Copic Multiply"]
    Canvas --> Core["Pure-Kotlin core/ (JVM)<br/>SceneDocument, BrushSpec, DraftingGuides, ShapeInk, V2SvgExport"]
    UI --> Store["SqliteNotebookStore (platform/android/)<br/>Per-Sketch SQLite WAL + Folders + Thumbnails"]
```

See [docs/eink-platform.md](docs/eink-platform.md) for E Ink frame pacing, BOOX refresh lifecycle, Kaleido 3 color discipline, and contrast rules, and [docs/architecture.md](docs/architecture.md) for system boundaries.

## Install & auto-update

Signed, R8-minified generic Android APKs (zero vendor SDKs, Android 10+) are published on [GitHub Releases](https://github.com/jtabke/sketchfield/releases) with `.sha256` checksums.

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
```

Builds `-PbooxApp=true :app:assembleDebug`, installs in place with `adb install -r`, runs rail-tap and stroke stress checks, asserts UI+RenderThread frame-time budgets via `dumpsys gfxinfo`, and verifies zero runtime errors.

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
| [`app/`](app/) | Android Sketchfield Studio (`StudioActivity`, `SketchCanvasView`, `DirectoryView`, `OverlayHost`, `EinkUi`, and overlay sheets) |
| [`core/`](core/) | Pure-Kotlin v2 engine (`SceneDocument`, `BrushSpec`, `DraftingGuides`, `ShapeInk`, `CanvasTool`, `TileViewport`, `V2SvgExport`) and JVM tests |
| [`platform/android/`](platform/android/) | Android GPU stroke renderer (`StrokeRenderer`), SQLite WAL sketchbook store (`SqliteNotebookStore`), and `FastInkBridge` contract |
| [`platform/boox/`](platform/boox/) | Opt-in BOOX `TouchHelper` & EPD refresh bridge (`BooxTouchHelperBridge`, never packaged in generic releases) |
| [`probe/`](probe/) | Disposable Phase 0 Android control and BOOX lab A/B experiments |
| [`scripts/`](scripts/) | Container build wrapper (`lab-build`), on-device BOOX verifier (`verify-boox-app`), architecture guardrails (`test_app_invariants.py`), and latency tools |
| [`docs/eink-platform.md`](docs/eink-platform.md) | E Ink frame pacing, BOOX refresh lifecycle, contrast rules, and Kaleido 3 color calibration |
| [`docs/architecture.md`](docs/architecture.md) | Input ownership, live-to-final handoff, coordinates, editing, and storage design |
| [`docs/distribution.md`](docs/distribution.md) | Release signing identity, Obtainium auto-updates, and IzzyOnDroid / F-Droid checklist |
| [`docs/research.md`](docs/research.md) | Technical landscape, product references, rendering alternatives, and BOOX pen-path reuse record |
| [`docs/roadmap.md`](docs/roadmap.md) | Decision gates, what to build next, and exit criteria |
| [`CHANGELOG.md`](CHANGELOG.md) | Notable unreleased changes and milestones |
| [`CONTRIBUTING.md`](CONTRIBUTING.md) | Pinned toolchain, native Linux / Android Studio setup, device rules, and review checklist |

## Licensing

Original Sketchfield code is licensed under the [Apache License, Version 2.0](LICENSE) (see also [NOTICE](NOTICE)). The [reuse review](docs/research.md#reuse-and-license-review) is not a grant to distribute third-party SDKs.
