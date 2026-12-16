# Changelog

All notable changes to Sketchfield will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

## [Unreleased]

### Added
- **PDF page import (`PdfPageImport`, `PageLayout`):** Import single or multi-page PDFs onto the infinite canvas using Android's zero-dependency `PdfRenderer`, with horizontal/vertical spread layout and automatic dedicated `"PDF"` layer placement beneath active ink.
- **Precision drafting (`GridSnap`, `RulerGuide`, `CanvasRuler`):** Snap-to-Grid support across Dot, Square, Lined, and exact staggered Isometric triangular lattices (with 30° isometric line-angle snapping), plus a draggable/two-finger-rotatable Straightedge Ruler with magnetic 15° angle snap and edge-locked stylus drawing.
- **Full Sketchbook backup & sync (`SketchbookArchive`, `SketchbookArchiveManifest`):** One-tap full `.zip` sketchbook archive export/import preserving folders, pins, and paper grids, plus an incremental SAF sync-folder mirror (Syncthing-ready).

### Changed
- **5.2× faster software replay (`CanvasPen`):** Tessellated opaque variable-width strokes into zero-GC filled tapered-ribbon `Path`s, cutting W1/W2 replay on the BOOX Note Air 3 C from **38.4 ms → 7.4 ms p95** (under half the 16 ms P1 budget) and W1 Overview from **69.9 ms → 32.4 ms p95**.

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
