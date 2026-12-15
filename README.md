<p>
  <img src="docs/design/sketchfield-mark.svg" alt="Sketchfield logo" width="56" height="56" />
</p>

# Sketchfield

*Space to think. Freedom to draw.*

Sketchfield is a local-first, two-dimensional infinite-canvas sketchbook engineered for E Ink tablets, starting with the **BOOX Note Air 3 C (Android 12)**. Its core document, geometry, ink, and canvas math live in a pure-Kotlin JVM module (`core/`) with zero Android or vendor SDK dependencies, paired with a high-contrast E Ink Android editor and an opt-in BOOX direct-pen backend.

> **Status: Active prototype & Phase 0 hardware validation.** Physical pen-to-panel latency has not yet been formally measured; treat installed builds as prototype software and keep backups of important sketches.

## Highlights

- **Infinite vector canvas:** Pan, pinch-zoom (0.125×–16×), two-finger rotation with optional lock/angle snap, Overview fit-all, named saved views, an interactive **Canvas Minimap**, and an off-screen directional **"Back to drawing"** compass pill.
- **Brushes & Kaleido 3 palette:** Five vector brushes (Fineliner, Pressure pen, Pencil, Ink brush, translucent Highlighter) with per-brush presets, coarse + fine width sliders with a curved squiggle preview, zoom-relative sizing, a 12-color Kaleido 3 palette, and 4 pinnable quick-color slots.
- **Editing & power tools:** Whole-stroke and partial erasing, palm-safe finger tap-to-select, lasso selection with 4-corner vector resize, group/ungroup, flip H/V, copy/paste, straight Line tool with live angle & length readout, hold-to-shape recognition with 1-tap *Keep raw*, text labels, embedded images, and multi-layer stacks (opacity, visibility, lock, reorder).
- **E Ink-native UI & gestures:** Zero-animation monochrome modals, dropdown menus, popovers, sliders, and inline notice pills; single 2-finger tap Undo / 3-finger tap Redo; Focus mode; inline tap-to-rename title; Wacom/EMR hover cursor; and opt-in BOOX direct-pen fast ink (`TouchHelper`).
- **Local-first Sketchbook & exports:** Private per-sketch SQLite storage, folders, search from any folder, multi-column thumbnail gallery with relative timestamps and pin/grid badges, 5 paper templates (Blank, Dot, Square, Lined, Isometric), editable `.sf-backup` export/restore, and PNG, vector SVG, and PDF exports.

## Build on Linux

Prerequisites: x86-64 Linux, Bash, Git, and a working local Docker Engine. No Android Studio, account, signing secret, or vendor SDK is required for the portable build.

### Build the generic Sketchbook & Editor APK

```sh
./scripts/lab-build :core:test :prototypes:editor:lintDebug :prototypes:editor:assembleDebug
```

Output APK: `prototypes/editor/build/outputs/apk/debug/editor-debug.apk`.

Install onto a USB-connected Android tablet (never uninstall or clear app data when updating an existing installation):

```sh
adb devices -l
export SERIAL='replace-with-the-identifier-from-adb-devices'
adb -s "$SERIAL" install -r prototypes/editor/build/outputs/apk/debug/editor-debug.apk
adb -s "$SERIAL" shell am start -n org.sketchfield.prototype.editor/.SketchbookActivity
```

For BOOX Note Air 3 C direct-pen builds (opt-in, requires locally cached BOOX SDK artifacts), see [direct-pen.md](prototypes/editor/direct-pen.md).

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
| [`core/`](core/) | Pure-Kotlin document model, spatial index, brushes, geometry, paper grids, SVG export, and JVM unit tests |
| [`prototypes/editor/`](prototypes/editor/) | Android Sketchbook library, infinite-canvas editor, SQLite storage, backups, and opt-in BOOX fast-ink adapter ([README](prototypes/editor/README.md)) |
| [`probe/`](probe/) | Disposable Phase 0 Android control and BOOX lab A/B experiments |
| [`scripts/`](scripts/) | Digest-pinned container build wrapper (`lab-build`) and latency capture/scoring tools |
| [`docs/architecture.md`](docs/architecture.md) | Input ownership, live-to-final handoff, coordinates, editing, and storage design |
| [`docs/research.md`](docs/research.md) | Technical landscape, product references, rendering alternatives, and BOOX pen-path reuse record |
| [`docs/roadmap.md`](docs/roadmap.md) | Decision gates, what to build next, and exit criteria |
| [`docs/validation.md`](docs/validation.md) | Hardware A/B experiments, workloads, and acceptance criteria |
| [`docs/run-record.md`](docs/run-record.md) | Sanitized experiment run record format (raw captures stay in ignored `captures/`) |
| [`docs/design/README.md`](docs/design/README.md) | Offline UI/UX design board and visual explorations |
| [`CONTRIBUTING.md`](CONTRIBUTING.md) | Pinned toolchain, native Linux / Android Studio setup, device rules, and review checklist |

## Licensing

Original Sketchfield code is licensed under the [Apache License, Version 2.0](LICENSE) (see also [NOTICE](NOTICE)). The [reuse review](docs/research.md#reuse-and-license-review) is not a grant to distribute third-party SDKs.

- The Gradle wrapper carries its own [Apache-2.0 license and notices](third_party/gradle/).
- The UI bundles Geist Sans under its [SIL Open Font License](prototypes/editor/src/main/assets/licenses/geist-OFL.txt).
- No BOOX SDK binaries or reference-app code are vendored in this repository.
