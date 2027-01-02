# Changelog

All notable changes to Sketchfield will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

## [Unreleased]

## [0.7.0-alpha] - 2027-01-01

### Added
- **Sketchfield v2 Studio (`:app`, `core/v2`, `platform/android`, `platform/boox`):** Ground-up E Ink-first rebuild with direct-GPU compiled vector paths, single-texture fill backdrops (`CanvasRenderPipeline`, `BackdropCachePlanner`), O(1) incremental stroke append, ~30 Hz EPD frame pacing, official BOOX `EpdDeviceManager` / `EpdController` refresh lifecycle, and automated architecture + BOOX on-device parity verification (`scripts/dev-verify`, `scripts/verify-brush-parity`).
- **6-Brush Lineup with Native BOOX Charcoal Parity (`ProductBrush`, `BooxCharcoalRenderer`, `StrokeRenderer`):** **Pencil** (rendered via Onyx's native C++ `NeoCharcoalPen` on BOOX for 1:1 live-to-rerender charcoal grain, tilt widening, and overlap buildup, with GPU charcoal-dab fallback on generic Android), **Fineliner**, **Contour**, **Chisel** (40° calligraphy nib), **Brush**, and **Marker** (smooth single-pass Copic `MULTIPLY` wash with clean multi-coat layering), with honest per-brush size ranges, 1:1 live popover previews, and 27 dp rail icons with size-scaled color dots.
- **Dashed & Dotted Line Styles (`LineStyle`, `StudioToolSheets`):** Unified Solid, Dashed, and Dotted line styles for straight lines and shapes with 1-tap Whole-Stroke erasing, Partial-Line splitting, and portable SVG `stroke-dasharray` export.
- **Analytical Partial-Line Eraser & Visual-First Tool Popovers (`StrokeSplitter`, `SceneDocument.replaceObjects`, `OverlayHost`, `StudioToolSheets`):** True vector partial-line erasing alongside Whole-Stroke erasing, tool-anchored popovers with 1:1 live size & cut-gap previews, and redesigned visual tile grids for Shapes, Symmetry, and Paper.
- **Obsidian Drafting Ring Brand Mark & `Sketch` Launcher Label (`ic_launcher_*`, `docs/design/`):** Custom adaptive Android launcher icon and matching vector brand mark + social preview featuring a precision 4-way drafting ring and sculpted two-tone ivory/vermilion fountain-pen nib, paired with the clean **Sketch** home-screen launcher label.
- **Full-Screen Directory, Quick Folder Tree & Instant Keyboard Rename (`DirectoryView`, `StudioDirectorySheets`, `SqliteNotebookStore` v2):** Calm top bar, left Folders sidebar with inline `+` folder creation, right Sketches gallery with sort toggle, `+ New sketch`, live thumbnails, and an `Open` badge on the active sketch, plus a Quick Folder Tree popover and 1-tap keyboard rename.
- **Live Hold-to-Snap Shapes & Constant Screen-Space Brushes (`ShapeRecognizer`, `ProductBrush.worldScaleForZoom`):** Real-time shape snapping *while the stylus is still down* (~380 ms hold) with free-angle live straight-line aiming, plus zoom-invariant screen-space brush sizing across 10%–1200% zoom.
- **High-Contrast E Ink Chrome & Kaleido 3 Native Palette (`EinkUi`, `OverlayHost`, `PaletteColor`):** Pure `#FFFFFF` surfaces with zero gray background dithering, `#000000` ink, bold `1.5–2.5 dp` borders, floating icon-driven Lasso action bar, and 13-color Kaleido 3 calibrated palette.
- **Direct BOOX + Generic APK Releases (`.github/workflows/release.yml`):** Publishes both `sketchfield-v*-boox-*.apk` (with BOOX fast raw ink + native Charcoal) and `sketchfield-v*-generic-*.apk` (zero vendor SDKs) on GitHub Releases.

### Removed
- **Retired legacy v1 `:prototypes:editor` and `org.sketchfield.core.*`:** Consolidated onto `:app`, `:core` (`org.sketchfield.v2`), `platform/`, and the reproducible `:probe` control.

## [0.6.0-alpha] - 2026-12-21

### Added
- **Reusable Vector Stamps Library (`StampLibrary`, `StampStore`):** Save any selected stroke/group as a centered, grouped reusable stamp (`Selection → Save selection as stamp…`) and drop built-in (*Checkmark*, *North Arrow*, *Door Swing*, *Callout Star*) or custom stamps at the viewport center (`Insert → Vector stamps…`), persisted atomically in `SFST` v1 binary format.
- **Calibrated Drafting Scale & Units (`CanvasScale`, `EditorPage`, `CanvasRuler`):** Calibrate grid squares to `px`, `mm`, `cm`, `in`, `ft`, or `m` so the live Line/Shape measurement badge and Straightedge Ruler show real-world dimensions without modifying stored coordinates.
- **Calligraphy Chisel Nib (`StrokeStabilizer.applyCalligraphyNib`):** Toggle direction-sensitive 40° fountain-pen chisel modulation for Pen and Ink Brush, stored as standard pressure samples with full v1 format, SVG, PDF, and desktop-viewer compatibility.
- **Unified Settings Sheet, Gestures Cheatsheet & Paper Tones (`PaperTone`, `EditorSettingsDialogs`, `CanvasPen`, `CanvasGrid`):** Added `⋮ → Settings…` (paper tones: *White*, *Warm Cream*, *Cool Gray*, and *Dark Slate* with auto-inverted chalk ink; calibrated scale; stylus side-button action; calligraphy nib; rail side; snaps & rotation lock) plus a 1-tap `⋮ → Gestures & shortcuts…` reference sheet.
- **Offline Single-File Desktop Companion Viewer (`viewer/index.html`, `viewer/README.md`):** Zero-dependency browser viewer for Linux/macOS/Windows that opens `.sf-backup` (`SFCP` v0–v7 with CRC-32 verification) and full Sketchbook `.zip` archives locally via drag-and-drop, with pan/zoom, layer toggles, paper tones, and desktop PNG/SVG export.

### Changed
- **Controller Modularization (`EditorSelectionBar`, `EditorKeyboardShortcuts`, `EditorSettingsDialogs`, `StampStore`, `SketchbookBulkController`):** Extracted selection-bar, floating-pill, keyboard-shortcut, settings, stamp-library, and Sketchbook bulk-select controllers out of `EditorActivity` and `SketchbookActivity`.

## [0.5.0-alpha] - 2026-12-16

### Added
- **Layer Power Tools (`StrokeDocument.duplicateLayer`, `mergeLayerDown`, `clearLayer`, `LayerPanel`):** Added **Duplicate layer**, **Merge down**, and **Clear layer** to every layer's `⋮` menu — each persisted cleanly through `StrokeDelta` and reversible in a single atomic Undo step.
- **Canvas Discovery & Minimap Landmarks (`ViewPopover`, `EditorDialogs`, `EditorMenus`):** Added **Find text…** (live search across all visible text labels with 1-tap jump-to-match), **Sketch info…** (stroke/point/layer/image/text/frame counts & revision), and rendered **Page Frames** + **Saved View** diamond pins right inside the interactive Canvas Minimap.
- **Stroke Z-Order, Dashed/Dotted Lines & Image Tracing Dim (`StrokeDocument.reorderStrokes`, `DiagramShapes.applyDash`, `CanvasImages`):** Added **Bring to front** / **Send to back** on selected strokes, portable **Solid / Dashed / Dotted** line styles for Diagram Shapes and Straightedge Ruler lines (encoded via native contour breaks with zero format change), and a 1-tap **Dim images for tracing (40%)** toggle.
- **Share-to-Sketchfield, Bulk Multi-Select & Keyboard Shortcuts (`AndroidManifest`, `SketchbookActivity`, `EditorActivity`):** Added Android `ACTION_SEND` support (`image/*` & `application/pdf`) to share external files straight into a new sketch, Sketchbook **Select sketches…** batch Move/Delete mode, and full Bluetooth/folio keyboard shortcuts (`Ctrl+Z` / `Ctrl+Shift+Z`, `1–5`, `E`, `L`, `S`, `T`, `R`, `F`, `0`, `Esc`).

## [0.4.0-alpha] - 2026-12-16

### Added
- **Export Options Sheet & Fidelity (`SvgExport.Options`, `ViewPng`, `ViewPdf`, `EditorDialogs`):** Choose **Current view** vs. **Entire canvas**, toggle **Include paper grid** (Dot, Square, Lined, Isometric rendered cleanly in PNG, SVG, and PDF), and toggle **Transparent background** on PNG and SVG exports.
- **Tap-to-Add Multi-Select (`StrokeSelection`):** Finger-tapping additional strokes or groups while selection is active now adds/removes them from the selection so 1-tap **Align** and **Group** work effortlessly without drawing a lasso.
- **Live Symmetry / Mirror Guide (`SymmetryGuide`, `CanvasSymmetry`, `StrokeDocument.addStrokeBatch`):** Toggle Vertical or Horizontal mirror drawing from `ViewPopover`, drag the `⇄`/`⇅` axis handle anywhere on the canvas, tap `×` to dismiss, and commit both halves atomically in a single Undo step.
- **Customizable Quick Brush Presets (`EditorPreferences.FavoriteBrush`, `InkPopover`):** Added 3 1-tap preset slots right inside `InkPopover` (tap to switch brush + width + color + smoothing + pressure curve immediately; long-press any slot to save your current settings).
- **Generic Low-Latency Stylus Lookahead (`StrokePredictor`, `EditorSheet`, `EditorPage`):** Added velocity- and curvature-damped 1-frame lookahead prediction (~14 ms) for non-BOOX generic Android live preview (ephemeral only — never committed to document geometry) plus API 29 unbuffered pointer dispatch fallback.
- **Frozen v1 Format Contract & Durability Soak (`docs/format-v1.md`, `DocumentDurabilitySoakTest`, `docs/distribution.md`):** Documented the frozen SQLite / `.sf-backup` / sidecar v1 schemas, added a 250-step randomized multi-op Undo/Redo + crash-recovery delta replay soak test, and added the IzzyOnDroid / F-Droid distribution checklist.

## [0.3.1-alpha] - 2026-12-16

### Added
- **On-canvas Straightedge Ruler close pill (`RulerGuide`, `CanvasRuler`, `EditorPage`):** Added a crisp 1-tap `×` close button right next to the angle badge on the Straightedge Ruler, responding cleanly to both finger and stylus taps without depositing stray ink.
- **Floating selection Align button (`EditorActivity`, `editor.xml`):** Added a 1-tap **Align** button directly on the floating selection pill whenever 2+ strokes or groups are selected.
- **Use as template (`StrokeDocument.templateSnapshot`, `Sketchbook`, `SketchbookActivity`):** Added **Use as template…** to every Sketchbook card menu to spawn a fresh dated sketch without modifying the original — preserving paper grids, bookmarks, and Page Frames — with an optional toggle to keep only locked layers & page frames while clearing unlocked ink. Regular **Duplicate** now preserves Page Frames as well.
- **Floating Page Jump Bar (`PageNavigator`, `EditorActivity`):** Automatically appears at the bottom center (`‹ 1 / N ›`) whenever a sketch has 2+ Page Frames or 2+ imported PDF pages, letting you jump and fit cleanly between pages while auto-hiding in Focus mode, Ruler mode, or active selection.
- **Pinned Reference Image Window (`ReferenceImagePin`, `EditorMenus`):** Added `Insert → Pin reference image…` to float any image from device storage in a draggable, `S/M/L`-resizable monochrome reference card completely isolated from document history and exports.
- **F-Droid / IzzyOnDroid Fastlane metadata, GitHub Issue templates, & Obtainium docs:** Added `fastlane/metadata/android/en-US/`, `.github/ISSUE_TEMPLATE/`, and an Install & Auto-Update section in `README.md` with the public APK signing certificate SHA-256 fingerprint.

### Fixed
- **Smoothing slider thumb clipping (`InkPopover`):** Matched `thumbOffset` and horizontal padding on the Smoothing slider so the ringed E Ink thumb renders cleanly at `0%` and `100%`.

## [0.3.0-alpha] - 2026-12-15

### Added
- **Exportable Page Frames & Multi-Page PDF (`PageFrames`, `CanvasFrames`, `ViewPdf.writeFrames`):** Place A4, A4 Wide, Letter, 16:9 Slide, or Square page frames anywhere on the infinite canvas, jump/reorder/delete them in the Page Frames dialog, persist them per sketch, and export a clean multi-page vector PDF (one page per frame) while keeping full infinite-canvas freedom outside frames.
- **Smart Connectors & Filled Shapes (`SmartConnectors`):** Magnetic 5-point cardinal+center endpoint snapping when drawing Lines or Arrows near closed diagram shapes or text labels, sticky connector re-attachment when moving selected shapes in Lasso/Quick-Select (one atomic Undo step), and an optional **Fill closed shapes** toggle in the Shape menu (portable translucent fill grouped with the outline).
- **Canvas Eyedropper & Tone-Grouped Palette (`InkColorMapper`, `InkPopover`):** Grouped the 12 Kaleido 3 swatches into clean Neutrals / Cool / Warm rows and added a one-tap **Eyedropper** button that samples strokes, text labels, or imported image/PDF pixels onto the nearest Kaleido 3 swatch using perceptual redmean distance.
- **Variable Eraser Size & Align/Distribute (`AlignDistribute`, `EditorDialogs`):** Long-press the Eraser button for a dedicated E Ink Eraser dialog with Whole/Partial toggle and a live-preview Eraser Size slider (`6–40 pt`, synced with the Wacom EMR hover cursor), plus 6-way **Align** and horizontal/vertical **Distribute** for multi-stroke/group selections.

## [0.2.1-alpha] - 2026-12-15

### Added
- **O(1) BOOX backing cache (`SceneBackingCache`):** Added an `ARGB_8888` viewport backing cache for `BooxSceneSurface` so append-only `TouchHelper` / `DirectPen` lift handoffs stamp only newly committed strokes instead of replaying every intersecting stroke, and serve instant pan/zoom preview snapshots.
- **R8-minified signed release builds (`build.gradle.kts`, `proguard-rules.pro`, `.github/workflows/release.yml`):** Added R8 shrinking + optional keystore signing support (shrinking the zero-vendor generic release APK to **1.5 MiB**, down from 7.67 MiB debug) with automatic release-workflow signing when repository secrets are present.

### Changed
- **Ribbon-batched Pencil replay (`CanvasPen`):** Switched multi-sample Pencil strokes to contiguous filled-ribbon runs by quantized grain/alpha band, eliminating per-stroke `saveLayerAlpha` CPU bitmap allocations and cutting draw calls by >100× on Pencil-heavy notebooks.
- **Tight translucent layer bounds (`EditorPage`, `Viewport.projectBounds`):** Scoped translucent-layer `saveLayerAlpha` strictly to visible intersecting items and skipped empty layers on regional repaints.
- **544 Hz BOOX raw sample coalescing (`RawStrokeCollector`, `TouchHelperPen`):** Coalesced redundant `< 0.75 px` interior raw samples (~4–5× smaller BOOX strokes with exact endpoints and pressure ramps preserved) and extended `IDLE_HANDOFF_MS` to `1200 ms` for uninterrupted sketching.
- **Single-pass ribbon hairpin joins:** Folded acute-reversal join capping into the existing ribbon normal pass, keeping Note Air 3 C W1/W2 replay at **7.95 / 7.99 ms p95** (`W2/W1 = 1.005×`) as recorded in ADR 0001.

## [0.2.0-alpha] - 2026-12-15

### Added
- **PDF page import (`PdfPageImport`, `PageLayout`):** Import single or multi-page PDFs onto the infinite canvas using Android's zero-dependency `PdfRenderer`, with horizontal/vertical spread layout and automatic dedicated `"PDF"` layer placement beneath active ink.
- **Precision drafting (`GridSnap`, `RulerGuide`, `CanvasRuler`):** Snap-to-Grid across Dot, Square, Lined, and exact staggered Isometric triangular lattices (with 30° isometric angle snapping), plus a draggable/two-finger-rotatable Straightedge Ruler with magnetic 15° snap and edge-locked stylus drawing.
- **Diagram shape tool (`DiagramShapes`):** Re-tap or long-press the Shape rail button to draw crisp Line, Arrow, Rectangle, Rounded box, Ellipse, or Diamond shapes honoring angle, isometric, and grid snap.
- **Stroke feel tuning (`StrokeStabilizer`, `PressureCurve`):** Zero-phase stroke smoothing slider (0–100%), Soft / Linear / Firm pressure curves, and Wacom EMR `AXIS_TILT` side-shading for Graphite Pencil in `InkPopover`.
- **Full Sketchbook backup & two-way sync (`SketchbookArchive`, `SyncFolderPlan`):** One-tap full `.zip` sketchbook archive export/import preserving folders, pins, and paper grids, plus two-way SAF sync-folder pull/push with deterministic conflict copies and optional auto-sync on close (Syncthing-ready).
- **Automated generic releases (`.github/workflows/release.yml`):** Tag-triggered (`v*`) workflow that runs the full portable test/lint suite, verifies zero vendor SDK artifacts in the generic APK, and publishes the APK + `.sha256` checksum.
- **Hardware baseline & architecture record:** Added sanitized Note Air 3 C hardware baseline run record and ADR 0001.

### Changed
- **5.2× faster software replay (`CanvasPen`):** Tessellated opaque variable-width strokes into zero-GC filled tapered-ribbon `Path`s, cutting W1/W2 replay on the BOOX Note Air 3 C from **38.4 ms → 7.4 ms p95** (under half the 16 ms P1 budget) and W1 Overview from **69.9 ms → 32.4 ms p95**.

### Fixed
- **Live-to-saved stroke parity on BOOX (`TouchHelperPen`, `DirectPen`, `RawStrokeCollector`, `CanvasPen`):** Calibrated BOOX firmware preview widths to nominal full-pressure width (`BasicPen.width(1.0f)`) so Pen, Pencil, and Brush strokes no longer thicken/bloat on lift; tuned `HIGHLIGHTER_ALPHA` to `120` to better match firmware marker opacity; wired Pressure Curve, Stroke Smoothing, Ruler, and Grid Snap into BOOX raw drawing; and added round joins at sharp bends/hairpins in `CanvasPen` filled ribbons.
- Aligned replay instrumentation audits with sub-pixel LOD, filled-ribbon paths, dot clipping, and bounded Undo history.

## [0.1.0-alpha] - 2026-12-15

### Added
- **Infinite vector canvas (`core/`):** Double-precision world coordinates, pan/pinch-zoom (0.125×–16×), two-finger rotation with optional lock and 15° angle snap, spatial index, Overview fit-all, named saved views, interactive **Canvas Minimap**, and off-screen directional **"Back to drawing"** compass pill (`OffscreenCompass`).
- **Brushes & color system:** Five vector brushes (Fineliner, Pressure pen, Pencil, Ink brush, translucent Highlighter) with per-brush presets, coarse + fine width sliders with framed curved squiggle preview, zoom-relative width toggle, 12-color Kaleido 3 palette, and 4 pinnable quick-color slots.
- **Editing & power tools:** Whole-stroke and partial erasing, palm-safe finger tap-to-select, lasso selection with 4-corner vector resize, group/ungroup, flip H/V, copy/paste, straight Line tool with live angle/length badge, hold-to-shape recognition with 1-tap *Keep raw*, text labels, embedded images, and multi-layer stacks (opacity, visibility, lock, reorder).
- **E Ink-native UI & gestures:** Unified zero-animation monochrome modals (`EInkDialogs`), icon-anchored dropdown menus with inline submenus (`EInkMenu`), ringed E Ink sliders, inline action-capable notice pills, Focus mode, inline tap-to-rename title, Wacom/EMR hover cursor (`HoverCursorView`), and palm-safe single 2-finger tap Undo / 3-finger tap Redo (`MultiFingerTap`).
- **Sketchbook library & exports:** Per-sketch SQLite storage, nested folders (create, rename, move, delete), multi-column thumbnail gallery with relative timestamps and pin/template badges, search from any folder, 5 paper templates (Blank, Dot, Square, Lined, Isometric), editable `.sf-backup` export/restore, and PNG, vector SVG, and PDF export.
- **Opt-in BOOX direct-pen backend:** `TouchHelper` fast-ink integration with rotated viewport support and hardware-accelerated pan/zoom preview (kept strictly opt-in; generic builds have zero vendor dependencies).
- **Branding & open-source readiness:** *Breaking the Page* vector brand mark across launcher icon, UI, and docs; Apache License 2.0 (`LICENSE`, `NOTICE`); GitHub Actions portable CI with Gradle caching; and real Note Air 3 C screenshots.

### Changed
- Extracted `Stroke`, `MultiFingerTap`, and `OffscreenCompass` into `core/` with deterministic JVM unit tests.
- Modularized editor UI into `EInkTheme`, `PaperTemplatePicker`, `EditorPreferences`, `EditorDialogs`, and `EditorMenus`.

### Fixed
- Set `PixelFormat.RGBA_8888` explicitly on `BooxSceneSurface` so neutral gray ink and UI strokes render without 16-bit `RGB_565` green/magenta tinting on Kaleido 3 E Ink.
