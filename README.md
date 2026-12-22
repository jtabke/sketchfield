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

Sketchfield is a local-first, two-dimensional infinite-canvas sketchbook engineered for E Ink tablets, starting with the **BOOX Note Air 3 C (Android 12)**. Its document model, spatial index, brushes, geometry, and SVG export live in a pure-Kotlin JVM module (`core/`) with zero Android or vendor SDK dependencies, paired with a high-contrast E Ink Android editor and an opt-in BOOX direct-pen backend.

> **Status: Active prototype & Phase 0 hardware validation.** Physical pen-to-panel latency has not yet been formally measured; treat installed builds as prototype software and keep backups of important sketches.

## Screenshots

Captured directly on a **BOOX Note Air 3 C** (1860×2480 Kaleido 3 E Ink):

| Infinite Vector Canvas | Canvas Map, Paper Grids & Saved Views |
| :---: | :---: |
| <img src="docs/screenshots/editor-canvas.png" alt="Sketchfield infinite vector canvas on Dot Grid" width="420" /> | <img src="docs/screenshots/view-minimap.png" alt="Canvas map minimap, paper grid selector, and saved views" width="420" /> |
| **Brushes, Smoothing, Eyedropper & Kaleido 3 Palette** | **Straightedge Ruler & Drafting Grid** |
| <img src="docs/screenshots/ink-popover.png" alt="Ink width slider, curved stroke preview, smoothing, pressure curves, tone-grouped palette, and Eyedropper" width="420" /> | <img src="docs/screenshots/ruler-drafting.png" alt="Rotatable Straightedge Ruler with live angle readout over an architectural floorplan on Square Grid" width="420" /> |

<details>
<summary>More screenshots: Diagram Shape tool, Multi-layer stack & Sketchbook library</summary>
<p align="center">
  <img src="docs/screenshots/shape-tool.png" alt="Diagram Shape tool menu with Line, Arrow, Rectangle, Rounded box, Ellipse, Diamond, and Fill closed shapes" width="420" />
  <img src="docs/screenshots/layers-panel.png" alt="Layers panel with visibility, lock, and monochrome opacity slider" width="420" />
  <img src="docs/screenshots/sketchbook-library.png" alt="Sketchbook multi-column gallery with folders and paper template badges" width="420" />
</p>
</details>

## Highlights

- **Infinite vector canvas & 5.2× faster replay:** Smooth pan, pinch-zoom (0.125×–16×), two-finger rotation with optional lock and 15° angle snap, zero-GC filled-ribbon stroke replay (**7.4 ms p95** on Note Air 3 C), Overview fit-all, named saved views, an interactive **Canvas Minimap** (with Page Frame & Saved View landmarks), **Find text** jump-to-match, **Sketch info**, and an off-screen directional **"Back to drawing"** compass pill.
- **5 brushes, presets, calligraphy nib, Eyedropper & Kaleido 3 palette:** Fineliner, Pressure pen, Pencil (with Wacom EMR tilt shading), Ink brush, and translucent Highlighter with per-brush remembered settings, optional **Calligraphy chisel nib** feel, **3 customizable Quick Brush Presets** (tap to switch, long-press to save), coarse + fine width sliders with a framed curved squiggle preview, stroke smoothing, Soft/Linear/Firm pressure curves, zoom-relative sizing, a tone-grouped 12-color Kaleido 3 palette, a **Canvas Eyedropper** (samples strokes, text, or images), and 4 pinnable quick-color slots.
- **Precision drafting, stamps, calibrated units, symmetry & layers:** Whole-stroke and partial erasing with an adjustable **Eraser Size** slider (synced with the EMR hover ring), palm-safe finger **tap-to-add multi-select**, lasso selection with 4-corner vector resize, 1-tap **Align & Distribute**, **Bring to front / Send to back** Z-order, group/ungroup, flip H/V, copy/paste, **Reusable Vector Stamps** (built-in + save any selection), **Diagram shapes** (Line, Arrow, Rectangle, Rounded box, Ellipse, Diamond) with **Solid / Dashed / Dotted** line styles, optional **Shape Fill**, and **Smart Connectors** (magnetic edge/center snapping + sticky arrows), hold-to-shape recognition with 1-tap **Keep raw**, **Snap-to-Grid** (including exact isometric triangular lattices), **Calibrated Drafting Scale** (`px / mm / cm / in / ft / m`), a draggable/rotatable **Straightedge Ruler** with 1-tap dismiss, a live **Symmetry / Mirror Guide** (Vertical & Horizontal), exportable **Page Frames** (A4 / Letter / 16:9 / Square) for multi-page vector PDF export, a floating **Page Jump bar** (`‹ 1 / N ›`), a draggable **Pinned Reference Image** window, text labels, **PDF page import**, embedded images with **40% tracing dim**, and multi-layer stacks (**Duplicate, Merge down, Clear**, opacity, visibility, lock, reorder).
- **E Ink-native UI, settings, paper tones, low-latency stylus & keyboards:** Zero-animation high-contrast monochrome modals, unified **Settings** sheet, in-app **Gestures & shortcuts** cheatsheet, **Paper background tones** (White, Warm Cream, Cool Gray, Dark Slate), icon-anchored dropdown menus, popovers, ringed sliders, and inline notice pills; Focus mode; inline tap-to-rename title; Wacom/EMR hover cursor; hardware keyboard shortcuts (`Ctrl+Z/Y`, `1–5`, `E`, `L`, `S`, `T`, `R`, `F`, `0`, `Esc`); generic Android unbuffered dispatch + front-buffered surface + velocity-damped lookahead prediction (`StrokePredictor`); and opt-in BOOX direct-pen fast ink (`TouchHelper`) calibrated to match committed ink.
- **Local-first Sketchbook, desktop viewer, sharing, templates, sync & exports:** Private per-sketch SQLite storage ([frozen v1 format](docs/format-v1.md)), nested folders, **Android Share-to-Sketchfield** (`image/*` & PDF), **bulk multi-select** (batch Move/Delete), **Use as template** (full copy or locked-layers-only fresh sheet), search from any folder, multi-column thumbnail gallery with relative timestamps and pin/template badges, 5 paper templates (Blank, Dot, Square, Lined, Isometric), full `.zip` sketchbook archive export/import, **two-way SAF sync folder** with conflict copies and auto-sync on close (Syncthing-ready), offline single-file [**Desktop Companion Viewer**](viewer/README.md) (`.sf-backup` & `.zip`), editable `.sf-backup`, and **PNG, vector SVG, and PDF export** with Current View vs. Entire Canvas, optional Paper Grid, and Transparent Background options.

## Gestures & shortcuts

| Interaction | Action |
| --- | --- |
| **Stylus** | Draw with the active brush (fingers never deposit ink) |
| **Two-finger drag / pinch / twist** | Pan, zoom (0.125×–16×), and rotate canvas |
| **Two-finger tap** | Undo *(palm-safe, works in Focus mode)* |
| **Three-finger tap** | Redo *(palm-safe, works in Focus mode)* |
| **Quick single-finger tap on ink / text / image** | Select object (tap additional objects to multi-select for 1-tap Align/Group; tap empty canvas to clear) |
| **Re-tap active brush** | Open Width, Fine size, Smoothing, Pressure curve, and Color popover |
| **Re-tap or long-press Shape tool** | Choose Line, Arrow, Rectangle, Rounded box, Ellipse, or Diamond |
| **Re-tap Eraser** | Toggle between Whole-stroke and Partial eraser |
| **Long-press Eraser** | Open Eraser mode & size slider (`6–40 pt`) |
| **1-finger drag / 2-finger twist on Ruler** | Reposition or rotate Straightedge Ruler (15° magnetic snap); stylus locks to edge; tap `×` pill to dismiss |
| **Long-press a quick-color slot** | Pin the currently selected color to that slot |
| **Hold stylus still at end of stroke** *(when enabled)* | Snap to clean line, circle, ellipse, or rectangle (1-tap **Keep raw** to revert) |
| **Tap `100%` zoom badge** | Open interactive Canvas Minimap, paper grid, rotation/snap, and saved views |
| **Long-press `100%` zoom badge** | Fit all marks (**Overview**) |
| **Tap sketch title in Editor** | Rename the open sketch in place |
| **Hardware keyboard** | `Ctrl+Z` / `Ctrl+Shift+Z` (Undo/Redo), `1–5` (Brushes), `E` (Eraser), `L` (Lasso), `S` (Shapes), `T` (Text), `R` (Ruler), `F` (Focus), `0` (Fit all), `Esc` (Clear) |

## Architecture

One pure-Kotlin document core, zero vendor dependencies in generic builds, and pluggable input/display paths:

```mermaid
flowchart LR
    Input["Stylus & Touch Input<br/>Android MotionEvent / Opt-in BOOX TouchHelper"] --> Sheet["EditorSheet & EditorPage<br/>Viewport, Gestures, Hover, Preview"]
    UI["E Ink Chrome<br/>Toolbar, Rail, EInkMenu, Popovers, Layers"] --> Sheet
    Sheet --> Core["Pure-Kotlin core/ (JVM)<br/>StrokeDocument, Spatial Index, Brushes, ShapeInk, SvgExport"]
    Core --> Storage["Local Storage<br/>Per-Sketch SQLite + Atomic Metadata"]
    Core --> Export["Portable Exports<br/>.sf-backup · PNG · SVG · PDF"]
```

See [docs/architecture.md](docs/architecture.md) for full ownership boundaries, live-to-final ink handoff, and double-precision coordinate rules.

## Install & auto-update

Signed, R8-minified generic Android APKs (~1.5 MiB, zero vendor SDKs, Android 10+) are published on [GitHub Releases](https://github.com/jtabke/sketchfield/releases) with `.sha256` checksums.

- **Direct download:** Grab the latest `sketchfield-v*-generic-release.apk` from [GitHub Releases](https://github.com/jtabke/sketchfield/releases/latest) and install over any previous signed release without clearing app data.
- **Auto-update with [Obtainium](https://github.com/ImranR98/Obtainium):** Tap **Add App**, paste `https://github.com/jtabke/sketchfield`, enable *Include prereleases* (during alpha), and Obtainium will track new signed GitHub Releases automatically.
- **APK signing certificate SHA-256:** `C7:80:86:70:11:6C:F3:E0:26:53:7B:16:ED:73:26:00:67:6A:F0:19:09:88:C8:5E:B6:C9:77:B4:41:03:A4:59`
- See [docs/distribution.md](docs/distribution.md) for Obtainium, IzzyOnDroid, and F-Droid reproducible build details.

## Build on Linux

Prerequisites: x86-64 Linux, Bash, Git, and a working local Docker Engine. No Android Studio, account, signing secret, or vendor SDK is required for the portable build.

### Build & install the generic Sketchbook & Editor APK

```sh
./scripts/lab-build :core:test :prototypes:editor:lintDebug :prototypes:editor:assembleDebug
```

Output APK: `prototypes/editor/build/outputs/apk/debug/editor-debug.apk`.

Install onto a USB-connected Android tablet *(always use `install -r` — never uninstall or clear app data when updating an existing installation)*:

```sh
adb devices -l
export SERIAL='replace-with-the-identifier-from-adb-devices'
adb -s "$SERIAL" install -r prototypes/editor/build/outputs/apk/debug/editor-debug.apk
adb -s "$SERIAL" shell am start -n org.sketchfield.prototype.editor/.SketchbookActivity
```

For opt-in BOOX Note Air 3 C direct-pen builds (requires locally cached BOOX SDK artifacts), see [prototypes/editor/direct-pen.md](prototypes/editor/direct-pen.md).

### Run the full portable CI check

Matches [`.github/workflows/check.yml`](.github/workflows/check.yml):

```sh
python3 -m unittest discover -s scripts -p 'test_*.py' && \
  ./scripts/lab-build :probe:testDebugUnitTest :probe:lintDebug :probe:assembleDebug \
    :core:test :prototypes:editor:lintDebug :prototypes:editor:assembleDebug \
    :prototypes:editor:assembleDebugAndroidTest
```

### Build & measure the Phase 0 control probe

`./scripts/lab-build` with no arguments runs JVM tests, Android lint, and builds the standalone control APK (`probe/build/outputs/apk/debug/probe-debug.apk`):

```sh
./scripts/lab-build
adb -s "$SERIAL" install -r probe/build/outputs/apk/debug/probe-debug.apk
adb -s "$SERIAL" shell am start -n org.sketchfield.probe/.ProbeActivity
python3 scripts/latency.py capture captures/baseline.json --serial "$SERIAL" --workload W0-40-dots --preset "$PRESET"
```

See the [latency guide](docs/latency.md) and [BOOX pen lab](docs/boox-pen-lab.md) for A/B experiments and scoring. **Event-to-app-draw is not pen-to-visible-ink.**

## Repository layout

| Path | Responsibility |
| --- | --- |
| [`core/`](core/) | Pure-Kotlin document model, spatial index, brushes, geometry, gestures, paper grids, SVG export, and JVM unit tests |
| [`prototypes/editor/`](prototypes/editor/) | Android Sketchbook library, infinite-canvas editor, SQLite storage, backups, and opt-in BOOX fast-ink adapter ([guide](prototypes/editor/README.md)) |
| [`viewer/`](viewer/) | Zero-dependency offline HTML5 desktop viewer for `.sf-backup` and Sketchbook `.zip` archives ([guide](viewer/README.md)) |
| [`probe/`](probe/) | Disposable Phase 0 Android control and BOOX lab A/B experiments |
| [`scripts/`](scripts/) | Digest-pinned container build wrapper (`lab-build`) and latency capture/scoring tools |
| [`docs/architecture.md`](docs/architecture.md) | Input ownership, live-to-final handoff, coordinates, editing, and storage design |
| [`docs/format-v1.md`](docs/format-v1.md) | Frozen v1 per-sketch SQLite, `.sf-backup`, sidecar metadata, and `.zip` archive schemas |
| [`docs/distribution.md`](docs/distribution.md) | Release signing identity, Obtainium auto-updates, and IzzyOnDroid / F-Droid checklist |
| [`docs/research.md`](docs/research.md) | Technical landscape, product references, rendering alternatives, and BOOX pen-path reuse record |
| [`docs/roadmap.md`](docs/roadmap.md) | Decision gates, what to build next, and exit criteria |
| [`docs/validation.md`](docs/validation.md) | Hardware A/B experiments, workloads, and acceptance criteria |
| [`docs/run-record.md`](docs/run-record.md) | Sanitized experiment run record format (raw captures stay in ignored `captures/`) |
| [`docs/design/README.md`](docs/design/README.md) | Offline UI/UX design board and visual explorations |
| [`CHANGELOG.md`](CHANGELOG.md) | Notable unreleased changes and milestones |
| [`CONTRIBUTING.md`](CONTRIBUTING.md) | Pinned toolchain, native Linux / Android Studio setup, device rules, and review checklist |

## Licensing

Original Sketchfield code is licensed under the [Apache License, Version 2.0](LICENSE) (see also [NOTICE](NOTICE)). The [reuse review](docs/research.md#reuse-and-license-review) is not a grant to distribute third-party SDKs.

- The Gradle wrapper carries its own [Apache-2.0 license and notices](third_party/gradle/).
- The UI bundles Geist Sans under its [SIL Open Font License](prototypes/editor/src/main/assets/licenses/geist-OFL.txt).
- No BOOX SDK binaries or reference-app code are vendored in this repository.
