# Sketchfield Portable & SQLite Storage Format (v1 Frozen Contract)

This document freezes the storage schemas used by Sketchfield sketches, portable `.sf-backup` files, and `.zip` sketchbook archives so user notebooks remain safely readable across future releases.

## 1. Per-Sketch SQLite Database (`sheet.db`)

Each sketch lives in its own private directory (`no_backup/sketchbook-preview/<uuid>/`) and is published atomically via `title.sqlite-v1` (written to `.pending` and renamed with `ATOMIC_MOVE`).

- **Journal & Durability Mode:** `DELETE` journal + `PRAGMA synchronous = EXTRA` (verified on every open before allowing edits; Android's default corrupt-DB auto-deletion handler is disabled so unreadable files are never silently replaced).
- **Single-writer contract:** All commits execute in one ordered writer thread with strict `base == currentRevision` optimistic checks and rollback on failure.

### Tables

| Table | Schema | Notes |
| --- | --- | --- |
| `document` | `(slot INTEGER PRIMARY KEY CHECK (slot = 1), revision INTEGER NOT NULL, next_id INTEGER NOT NULL)` | Monotonic revision counter and unique object ID allocator. |
| `stroke` | `(id INTEGER PRIMARY KEY, paint_order INTEGER NOT NULL UNIQUE, samples BLOB NOT NULL)` | Painter-order vector strokes. |
| `layer` *(optional)* | `(rank INTEGER PRIMARY KEY, id INTEGER NOT NULL UNIQUE, name TEXT NOT NULL, flags INTEGER NOT NULL, opacity INTEGER)` | Omitted when single default layer; `flags` bit 0 = visible, bit 1 = locked; `opacity` = `26..255`. |
| `image` *(optional)* | `(id INTEGER PRIMARY KEY, layer_id INTEGER NOT NULL, left REAL, top REAL, right REAL, bottom REAL, width INTEGER, height INTEGER, bytes BLOB NOT NULL)` | Bounded raster assets (`MAX_IMAGES`). |
| `texts` *(optional)* | `(id INTEGER PRIMARY KEY, layer_id INTEGER NOT NULL, x REAL, y REAL, font_size REAL, color INTEGER, text TEXT NOT NULL)` | Vector text labels (`MAX_TEXTS`). |

### Stroke `samples` BLOB Encoding (Big-Endian)

1. **Header tag byte:**
   - `0x70 + size.wire` — legacy styled stroke (size + breaks).
   - `0x73` — adds `size`, `style`, `color`, `reserved(0)`.
   - `0x74` — adds `layerId: Int64`.
   - `0x75` — adds `widthScale: Float32` (raw IEEE-754 bits).
   - `0x76` — adds `groupId: Int64` (0 = ungrouped).
2. **Contour breaks:** `breakCount: Int32` followed by `breakCount` sample indices (`Int32`) for non-destructive partial erasing.
3. **Samples:** Remaining bytes are packed 28-byte records `(x: Float64, y: Float64, timeMs: Int64, pressure: Float32)` in world coordinates.

## 2. Portable `.sf-backup` Binary Container (`SFCP`)

Portable single-sketch backups (`Draft0`, magic `0x53464350` = `"SFCP"`) wrap the committed snapshot with a trailing **CRC-32** seal so truncated or corrupted transfers are rejected before touching local data.

- **Version progression:**
  - `0` — Base strokes (`x, y, time, pressure`).
  - `1` — Stroke `size` + contour `breaks`.
  - `2` — Brush `style` + `InkColor`.
  - `3` — Multi-layer stack (`layers`) + per-stroke `layerId`.
  - `4` — Embedded raster images (`images`).
  - `5` — Per-stroke `widthScale` for zoom-relative sizing.
  - `6` — Per-layer `opacity` byte (`26..255`).
  - `7` — Per-stroke `groupId` + vector `texts` (`POWER_DRAFT`).
- **Forward compatibility:** Decoders MUST reject unknown versions (`> 7`) with `UnsupportedVersion` rather than silently dropping unknown fields.
- **Safety bounds:** `MAX_STROKES = 20_000`, `MAX_SAMPLES = 1_000_000` total across all strokes per backup.

## 3. Atomic Sidecar Metadata Files

All sidecar files in a sketch directory are written to `<name>.pending` and promoted via `ATOMIC_MOVE`:

| File | Encoding | Purpose |
| --- | --- | --- |
| `title.sqlite-v1` | UTF-8 (`1..32` chars) | Atomic publication marker and sketch title. |
| `last-view` | 32 bytes (`x, y, scale, angle` Float64) | Last camera position; optional, never part of portable backups. |
| `paper-grid` | 1 byte (`PaperGrid.wire`) | `0=None, 1=Dots, 2=Square, 3=Lined, 4=Isometric`. |
| `view-bookmarks` | Versioned binary (`ViewBookmarks`, magic `SFBM`, v1) | Named camera bookmarks (`MAX_COUNT`). |
| `page-frames` | Versioned binary (`PageFrames`, magic `SFPF`, v1) | Exportable multi-page PDF frames (`MAX_COUNT`). |
| `pinned` | Empty marker file | Pin-to-top flag in Sketchbook library. |
| `folder-v1` | UTF-8 folder UUID | Parent folder assignment. |

## 4. Full Sketchbook `.zip` Archive & Sync Folder

- `manifest.json` (`SketchbookArchiveManifest`, `schemaVersion = 1`) stores folder hierarchy and per-sketch metadata (`id`, `title`, `folderId`, `pinned`, `paperGrid`, `modifiedAtMs`), paired with `sketches/<id>.sf-backup`.
- Two-way SAF sync (`SyncFolderPlan`) compares sketch modification timestamps against synced manifests and resolves concurrent edits by preserving both copies as deterministic conflict copies — never silently overwriting either side.
