# Experimental backup of one synthetic sketch

**Not for real notes.** In Sketchbook, choose **More actions → Open original test sheet** to use this backup flow. The original and its initially empty recovery slot are editable with the same pen, eraser, Undo/Redo and [private checkpoint writer](../checkpoint/README.md). They are separate from [named sketches](../README.md#sketchbook-named-test-sketches), which export and restore with the same backup format. Neither path replaces an existing sketch.

1. Draw on the original and wait for **Saved**. In the top-row menu choose **Export Saved r…**. Choose a **new** file in the system picker. New, unsaved and failed-save revisions cannot be exported. A pen still down is not part of a Saved revision.
2. Choose **Restore as copy…** on the original, then select the file. Wait for **Restored r…**. The original is still on screen. Use **Open test copy** to edit the copy; use **Return to original** or Back to retrieve the original. The menu also shows the most recent transfer result.
3. Each sheet now saves to its own fixed private directory. You can export either sheet again. A second restore into the occupied slot is refused, not a request to overwrite or merge.

### Which revision is safe to use?

The system Create/Open Document pickers grant one `content:` URI. The editor requests local documents, no storage or network permissions, and does not persist the grant. A separate worker does all provider I/O and backup encoding/decoding. The picker request retains the sheet identity (fixed by its Activity) and the selected revision across recreation, not a live document or a path from the file.

- **Export:** the worker reads one atomically published local checkpoint. If its revision no longer matches the selected receipt, export fails before opening the provider. Subsequent pen edits cannot change the worker's decoded snapshot. It checks the destination is empty before opening for write, then streams, closes, reopens and checks length, checksum and EOF before reporting **Verified backup**. Providers must support read-back. This is **not** atomic provider replacement, authentication or a durability guarantee: a provider can fail on write, close or read-back. A new empty or partial file may remain. Choose a fresh name to retry; the editor does not delete provider documents.
- **Restore:** the source is opened only for reading. Only after full validation **and successful close** does the ordinary writer stage a checkpoint in `no_backup/recovered-sheet/`. It checks absence under its lock, verifies the closed stage and uses the same atomic move as autosave. Cancellation, an unknown tag, a truncated stream or failure before the move does not publish a copy. Orphan stages are ignored. If the process dies after the move but before the notice, **Open test copy** finds the published copy. No import ever targets `no_backup/synthetic-sheet/`.
- There is no mutable “current file” for a pending save or picker callback to follow. Each session's worker and receipts stay bound to its own directory. A transfer callback reports an outcome; it does not attach a different document to a running editor.

### Bytes and compatibility fence

`.sf-backup` uses the same self-contained **SFCP** bytes as the prototype checkpoint. There is no ZIP, path, manifest, platform object, camera or undo stack. The [single reader/writer](../checkpoint/shared/Draft0.kt) uses big-endian fields. A plain pressure-ink drawing uses tag 0:

| In order | Meaning |
| --- | --- |
| `SFCP`, i32 `0`, i64 revision, i64 next ID, i32 stroke count | Tag 0 identifies these records **and** BasicPen's round dot and arriving-sample segment width. |
| Per visible stroke, in painter order: i64 ID, i32 sample count, then each `(f64 x, f64 y, i64 timeMs, f32 pressure)` | Original world coordinates and Android sample times/pressures, not view pixels, new timestamps, clamped pressure or render vertices. |
| u32 CRC-32 of all preceding bytes; EOF | Reject corruption and trailing data. |

Tags 1–3 add brush size and cut contours, brush style and color, and layer records, respectively. Tag 4 uses the tag 3 stroke format and adds an image count and records just before the checksum. Each image record holds its object ID, layer ID, four world-coordinate bounds, pixel width and height, and length-prefixed normalized PNG bytes. There are at most eight images, each up to 1,024 pixels per edge and 1 MiB. Android validates and decodes image payloads off the input thread before publishing a restored copy. Unknown tags are refused without conversion or resave.

At most 20,000 strokes and 1,000,000 samples **total**. Require a nonempty sample list per stroke, finite coordinates and pressure, valid revision and allocator, and unique positive object IDs below next ID. Backups also cap revision at `Long.MAX_VALUE / 2` to leave room for new edits and IDs.

The copy starts at the exported revision with the same next ID (including IDs no longer visible). Recompute bounds and replay from the stored samples. Erase, Undo and Redo **effects** survive, not their history; the next edit advances the copy's revision independently of the original.

[far-ramp.sf-backup](fixtures/far-ramp.sf-backup) is a fixed 168-byte compatibility fixture, SHA-256 `40094b2184b18137f73e8246694155a924bc613f898b5e9d9ba04020ca42bc1b`. Revision 7, next ID 5, painter order **1, 3**. ID 1 starts at `(10⁹, −10⁹)` and advances by offsets `(0.125, −0.375)` and `(0.875, −0.625)` from that start. Times are `8000000000, 8000000000, 8000000017`; raw pressures `−0.25, 0.5, 1.25` replay at widths `2, 4, 6`. ID 3 is a dot at `(−10⁹ − 0.125, 10⁹ + 0.25)`, time `42`, pressure `1.25`. Both are deliberately off-screen at the origin. The [host check](PortableBackupTest.kt) exports an add/erase/Undo/Redo history to those exact bytes, restores and draws again. It faults streams on read, write and close, injects short/corrupt read-back, races publication, and rejects oversized, malformed and unsupported files without publishing them.

### Repeat

```sh
./scripts/lab-build --offline :core:test :prototypes:editor:lintDebug \
  :prototypes:editor:assembleDebug :prototypes:editor:assembleDebugAndroidTest
# Only inside the environment that owns the explicitly named, unlocked disposable emulator:
prototypes/editor/check-emulator "${SERIAL:?}" "${AVD_NAME:?}" backup
```

For the cached API 31/KVM image, use the [offline AVD setup](../checkpoint/README.md#repeat-on-a-disposable-avd) with a fresh name and `backup` instead of `checkpoint-cost` in the final command. The [UI check](../src/androidTest/java/org/sketchfield/prototype/editor/BackupUi.kt) operates the **actual English API 31 system picker UI** with a [test APK DocumentsProvider](../src/androidTest/java/org/sketchfield/prototype/editor/SyntheticDocuments.java). Only generated test files and dedicated test-private checkpoints are used; it does not grant a URI by shell or reset the manual sketch.

**Observed at `9ddb52e`:** `backup` passed on the offline KVM AVD `sf-portable-roundtrip-31-5dc4b509` (API 31 x86_64, `SE1A.220826.006.A1`, cached image `e4bd9fca37a3`). Both pickers canceled cleanly. Create returned to a recreated editor; Open restored the earlier Saved line after the original acquired a dot. The check drew a different dot on the recovered sheet, exported it, compared the provider bytes with the independent checkpoints, and checked the original source unchanged. Screen pixels distinguished the two sheets even on cold reopen. The existing `checkpoint` and `redraw` checks passed. App / test APK SHA-256: `693de026554e0b7bdb82bb2f1d6e11a198b874022597952699dd077c81e0d18f` / `764a4d03f0404d73ce12ae11131a7a0d0da770be2825002d3b50a28d6b432585`.

This exercises today's synthetic stroke round trip, not a public interchange v1, a migration, arbitrary third-party providers, power-loss survival or a tablet trial. Before inviting real notes, test the actual device/provider and failure behavior, meet the [reliability gates](../../../docs/roadmap.md), and prove compatibility against real version changes rather than relabeling a version byte.

### SQLite trial: private-file check only

The [opt-in `sqlite-backup` check](../checkpoint/README.md#sqlite-saved-revision-backup-test-only) captures a selected Saved revision on the SQLite trial's worker, then uses the existing Draft 0 writer/verifier and `PortableBackup.restore` outside that worker. It creates a fresh private file and restores to an absent test copy. The check passed both commit/capture orders and both existing Draft 0 caps (exact and one over) on API 31. It does not archive the database or its sidecars.

No SQLite backup menu, picker, or provider path was added. The unchanged host exporter tests cover the empty-destination check, close and read-back failures; the separate `backup` regression still drives the default checkpoint path through the actual picker. The SQLite check supplies no new SAF or durability evidence.
