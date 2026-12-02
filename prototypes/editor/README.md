# Temporary stroke editor

Draw with the nib. Flip the pen and sweep its eraser across ink to remove **whole strokes**. One **Undo** restores everything hit by that sweep; **Redo** removes it again. Flip back to draw. Pan with two fingers; fingers do not draw or erase. **Synthetic sketch only. Not for real notes.**

### Autosave: one private checkpoint per sheet

- **Open:** editing starts only after the worker checks the app’s private `no_backup/synthetic-sheet/sheet.sf-checkpoint`. No file means **New sketch**. A valid file restores the original marks, painter order and next ID. Activity recreation keeps the same session; a process restart restores the edits’ effects but starts with empty Undo/Redo history and the camera at the origin.
- **Edit:** each completed add, nonempty erase, Undo or Redo shows **Unsaved**. Only the return from a successful whole-file replacement for the current revision changes it to **Saved**. Saved never includes a pen still down. A preview, cancel, miss, pan or idle screen does not request a save.
- **Retry:** **Unsaved · Save failed** keeps the edited sheet on screen. You can keep editing; tap **Retry** to save the latest state. If opening fails (including an unknown or truncated file), editing stays off. **Retry** reads the file again; it does not reset or overwrite it.
- **Close:** drawing does not wait for storage. Leaving the Activity does not flush it; wait for **Saved** before closing if you need the latest marks on reopen. Process death can lose unacknowledged edits. Autosave is not a power-loss guarantee or a backup. See the [checkpoint tests and limits](checkpoint/README.md).

### Experimental backup: keep the original

From the top-row menu, **Export Saved r… to new file…** writes the named revision through Android’s system picker. **Restore backup as separate copy…** fills one empty private recovery slot without switching the sheet under the pen. Use **Open recovered copy** to draw on it and **Return to original** to get back. Both sketches and the external source remain independent. An occupied slot is never replaced; Undo history is not transferred. See the [backup limits, fixture and emulator check](backup/README.md). This is not public interchange v1.

The sheet recognizes Android `TOOL_TYPE_ERASER` on contact, or `TOOL_TYPE_STYLUS` with `BUTTON_STYLUS_PRIMARY` held at contact. No toolbar toggle is needed. Pressing or releasing the switch after contact does not change modes. If the pointer's tool type changes before lift, the sheet discards that contact and waits for a new one. Hover, mouse buttons and finger contact never select erase. The actual signals from the BOOX pen have not been checked.

This APK (`org.sketchfield.prototype.editor`) depends on [the JVM core](../../core/), not on the control or the BOOX SDK. Panning moves the camera, not the samples. At this prototype's fixed scale one world unit is one view pixel.

- **Nib:** preview the current samples. At lift, snapshot them once for replay in painter order. Nominal pressure 0–1 gives widths of 2–6 world units; width is clamped, stored pressure is not.
- **Eraser:** sweep a radius of 8 world units between successive positions, against the same ink widths used for drawing. Hide hit strokes immediately, but remove them from the document only at lift. Cancellation brings them back. Neither a canceled gesture nor a miss clears Redo.

## Build and repeat the check

From the repository root, using the [pinned lab environment](../../CONTRIBUTING.md):

```sh
./scripts/lab-build :core:test :prototypes:editor:lintDebug :prototypes:editor:assembleDebug \
  :prototypes:editor:assembleDebugAndroidTest
```

The runnable APK is `prototypes/editor/build/outputs/apk/debug/editor-debug.apk`. The JVM tests cover brush replay, swept geometry, and undo/redo of the original stroke objects in painter order. The default `./scripts/lab-build` still checks the measured control.

For the UI check, **start and unlock your own disposable AVD**. Set `SERIAL` to its exact `emulator-PORT` and `AVD_NAME` to its name. Skip this step if you do not own an available emulator. With host `adb` on PATH:

```sh
prototypes/editor/check-emulator "${SERIAL:?set the disposable emulator serial}" "${AVD_NAME:?set its AVD name}" && \
  adb -s "$SERIAL" shell am start -n org.sketchfield.prototype.editor/.EditorActivity   # open the manual sketch
```

The check verifies the AVD name before installing the APKs. It draws, pans, and injects an eraser sweep with just two off-ink contact positions. Screen pixels must show both lines and one dot erased, a nearby dot intact, one-step Undo/Redo, and ordinary nib drawing after erase. It also checks cancellation, a miss at the pre-pan position, and switch-at-contact behavior. An exact mixed-pointer batch delivered to the displayed sheet exercises history and palm suppression. Screenshots stay in memory. Expect `PASS: pen erase, undo/redo, pan and return to nib`.

For the checkpoint UI check, run `prototypes/editor/check-emulator "${SERIAL:?}" "${AVD_NAME:?}" checkpoint`. Three instrumentation launches use the real editor in fresh processes with a **test-only** private directory. They draw a line and dot, wait for the toolbar acknowledgement, and check the restored screen pixels. Holding the writer lock forces a save failure: the edit must remain visible, the previous file unchanged, and the status must not say Saved. Retry, erase and Undo must survive the final reopen. No manual sketch is cleared.

The opt-in [save acknowledgement and cold reopen check](checkpoint/README.md#android-lift-to-saved-and-cold-reopen) measures real nib lifts on W1/W2 and first accepted input over 20 W2 process starts. It is not part of a default build.

## Measure finalized replay

Build both APKs as above. On your **own disposable emulator**, run:

```sh
prototypes/editor/check-emulator "${SERIAL:?}" "${AVD_NAME:?}" replay
```

The [test APK](src/androidTest/java/org/sketchfield/prototype/editor/ReplayCheck.kt) generates the [W1/W2 workload](../../docs/validation.md#proposed-gates) in memory (generator v1, Java `Random` seed 31). W1 has 1,000 immutable strokes and W2 extends the same scene to 10,000. Each has 64 distinct timestamped pressure samples per stroke. At 1 unit/px, both home views show only IDs 1, 11, …, 991 in that order. Two-finger events pan the 512 × 512 sheet from world origin (0, 0) to (256, 0), where it shows none, then back to (0, 0).

| Fixture | SHA-256 of the stroke IDs and sample records |
| --- | --- |
| W1 | `6e6d7228941b05eee74cf09ab796d645a0221a11a8c3bb9f1ad38e52b28896de` |
| W2 | `01f2e692533ac91c58cb6e97704ff88dc9305a1bbe3c2ce8bb910b6308eb4a5a` |

A separate counting Canvas identifies each submitted stroke by its first dot and counts actual `drawLine` calls. For timing, the UI thread draws the real, detached `EditorSheet` into a reusable 512 × 512 bitmap Canvas at each stop. The clock covers `sheet.draw(canvas)`: the document walk, camera subtraction, brush replay, Canvas calls **and synchronous software rasterization**. Fixture setup, audits, touch dispatch and bitmap allocation are outside the clock. After 8 warm-up pan/return loops, the check reports nearest-rank p50/p95 UI-thread CPU and elapsed ms for 30 **return** draws per scene, alternating which scene goes first. It reports the empty stop separately.

Why a bitmap? On the API 31 x86_64 emulator, an initial `RenderNode` recording trial (`489f925`) submitted 10,000 dots and 630,000 segments even at the empty stop. Its repeated baseline did not finish in 33 minutes; there is no recording percentile from that trial. Bitmap draws exercise the same editor traversal through actual Android draw calls with bounded output memory. They do **not** measure HWUI display-list cost, GPU completion, panel latency, or PSS. There is no CI time threshold. Neither emulator check selects a shipping renderer or tests the physical [Phase 0b gate](../../docs/roadmap.md).

### Emulator results: same 100 strokes after return

Full replay (`bdf726f`) vs per-stroke bounds, on the same disposable AVD. Debug APK, Android 12 API 31 x86_64 (`SE1A.220826.006.A1`), Emulator 37.3.10, KVM, two guest cores, Ryzen 9 7900X host. Times are **one app bitmap draw in ms, p50 / p95**, not a frame budget. Each draw still reads every document entry once; the separate Canvas audit counts the dots and segments replayed.

| Replay / scene | Document entries visited | Dots / line segments submitted | UI-thread CPU | Elapsed |
| --- | ---: | ---: | ---: | ---: |
| Full / W1 | 1,000 | 1,000 / 63,000 | 12.203 / 12.472 | 12.215 / 12.488 |
| Full / W2 | 10,000 | 10,000 / 630,000 | 57.234 / 58.859 | 57.281 / 58.920 |
| Bounds / W1 | 1,000 | 100 / 6,300 | 7.624 / 7.697 | 7.624 / 7.712 |
| Bounds / W2 | 10,000 | 100 / 6,300 | 7.715 / 7.805 | 7.715 / 7.814 |

Full replay submitted every ID in order, even at the empty stop (CPU p50/p95 W1 5.063/5.221 ms; W2 50.182/52.087 ms). Now it submits only the same 100 IDs after return and none at the empty stop (W1 0.037/0.038 ms; W2 0.114/0.119 ms). Return-draw CPU p95 went from 4.72× W1 to 1.01× W1. Scanning 10,000 bounds costs little here relative to drawing the visible ink; this result does not justify a grid.

The editor stores each finalized stroke’s world bounds once, padded by the pen’s maximum radius (3 units). It skips disjoint bounds before replay, leaving one extra view pixel for antialiasing. Intersecting bounds can still submit a whole stroke. This replay change did not copy a scene per frame, add an index or change the live pen or eraser path. Erase work is measured separately below. The [clipping check](src/androidTest/java/org/sketchfield/prototype/editor/ReplayClipping.kt) compares pixels against full replay and checks submission order at the origin and at ±10⁹, including edge caps, dots and edits.

**Next measurement:** on the target tablet, trace query and hardware draw submission at the empty and returned stops; record peak PSS and growth after 10 settled pan/returns with one scene loaded at a time. If the empty stop grows costly there, isolate the bounds scan before adding an index. Dense all-visible work and physical pen/panel behavior are separate tests.

## Measure pen eraser work without a redraw

Drawing and erasing take different paths. The sheet sends each historical and current pen-eraser position in world coordinates to `StrokeEraser.moveTo`. The [JVM check](../../core/src/test/kotlin/org/sketchfield/core/document/EraserWorkloadTest.kt) calls that method on the [same W1/W2 generator](../../tests/fixtures/kotlin/org/sketchfield/fixtures/ReplayScene.kt), with the hashes above checked during setup. Neither the fixture nor its audit is packaged in the editor APK. Run from the repository root:

```sh
./scripts/lab-build --offline :core:test --tests org.sketchfield.core.document.EraserWorkloadTest --rerun
grep 'MOVE' core/build/test-results/test/TEST-org.sketchfield.core.document.EraserWorkloadTest.xml
```

Each pass starts at `(x, 320)` and moves straight to `(x, 24)` in the 512 × 512 home view. Both positions are clear of ink. Only the sweep **between** them can select anything. The check compares preview IDs in painter order with a full exact sweep, then verifies the committed removal and one-step Undo. A separate case checks dots, tangencies, a thick arriving cap and a long crossing at 0 and ±10⁹ units.

Exact **dot / segment tests per MOVE**, full sweep (`9505486`) vs bounds rejection:

| Sparse MOVE | Full W1 | Full W2 | Bounds (W1 and W2) | Selected IDs in painter order (all runs) |
| --- | ---: | ---: | ---: | --- |
| Crossing, x=202 | 1,000 / 62,558 | 10,000 / 629,558 | 9 / 125 | 191, 291, 391, 491, 591, 691, 791, 891, 991 |
| Near miss, x=214.75 | 1,000 / 63,000 | 10,000 / 630,000 | 9 / 567 | none |
| Off ink, x=384 | 1,000 / 63,000 | 10,000 / 630,000 | 0 / 0 | none |

These are calls to the exact swept-segment predicate, not estimates from counting bounds. Each stroke starts with one dot test; replay stops at its first hit. Each full MOVE tested **56,700 off-screen segments on W1 and 623,700 on W2; now it tests zero**. The initial DOWN, audited separately, went from all dots and segments to none in each pass. The counting observer is inlined away on the normal input path.

The eraser checks each stroke's existing immutable ink bounds against the box around **both eraser positions**, expanded by the eraser radius. The box allows a few units in the last place at the combined reach: padding two separate intervals can otherwise reject a tangent that the exact test accepts after rounding. Only disjoint bounds are rejected. In the near miss, nine bounds reach the sweep, but none of the pressure-dependent ink caps do. The exact test still decides selection, not the bounds or the viewport.

| MOVE only, host elapsed ms (p50 / p95) | Full W1 | Full W2 | Bounds W1 | Bounds W2 |
| --- | ---: | ---: | ---: | ---: |
| Crossing | 0.437 / 0.561 | 5.364 / 5.710 | 0.009 / 0.010 | 0.080 / 0.087 |
| Near miss | 0.389 / 0.508 | 5.350 / 5.725 | 0.013 / 0.013 | 0.125 / 0.139 |
| Off ink | 0.401 / 0.756 | 5.803 / 9.030 | 0.001 / 0.002 | 0.020 / 0.021 |

Timing uses the normal, uncounted `moveTo` in a separate run through each pass. The pinned Linux x86-64 OpenJDK 21.0.6 test worker on a Ryzen 9 7900X measures elapsed time with `System.nanoTime` (12 warm-ups, 30 samples per pass and size, alternating W1/W2, nearest ranks). It excludes fixture generation, DOWN, auditing, commit/cancel, Android dispatch and all drawing. Times describe this host; they are not CI thresholds. The per-position scan still visits 1,000 or 10,000 document entries, and long overlapping bounds can still admit a whole stroke. No spatial index was added. Physical erase-to-visible latency and BOOX process memory remain unmeasured.
