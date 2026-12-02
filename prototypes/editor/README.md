# Temporary stroke editor

Draw with the nib. Flip the pen and sweep its eraser across ink to remove **whole strokes**. One **Undo** restores everything hit by that sweep; **Redo** removes it again. Flip back to draw. Pan with two fingers; fingers do not draw or erase. **Nothing is saved**: recreating the Activity, including rotation, starts a blank sheet. Use synthetic marks, not real notes.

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
  adb -s "$SERIAL" shell am start -n org.sketchfield.prototype.editor/.EditorActivity   # open a blank sheet
```

The check verifies the AVD name before installing the APKs. It draws, pans, and injects an eraser sweep with just two off-ink contact positions. Screen pixels must show both lines and one dot erased, a nearby dot intact, one-step Undo/Redo, and ordinary nib drawing after erase. It also checks cancellation, a miss at the pre-pan position, and switch-at-contact behavior. An exact mixed-pointer batch delivered to the displayed sheet exercises history and palm suppression. Screenshots stay in memory. Expect `PASS: pen erase, undo/redo, pan and return to nib`.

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

Debug APK, Android 12 API 31 x86_64 (`SE1A.220826.006.A1`), Emulator 37.3.10, KVM, two guest cores, Ryzen 9 7900X host. Times below are **one app bitmap draw in ms, p50 / p95**, not a frame budget.

| Replay / scene | Document entries visited | Dots / line segments submitted | UI-thread CPU | Elapsed |
| --- | ---: | ---: | ---: | ---: |
| Full / W1 | 1,000 | 1,000 / 63,000 | 12.203 / 12.472 | 12.215 / 12.488 |
| Full / W2 | 10,000 | 10,000 / 630,000 | 57.234 / 58.859 | 57.281 / 58.920 |

The full walk submitted IDs 1 through the scene size in order. Off-screen growth alone made return-draw CPU p95 4.72× larger. At the empty stop, where the visible work was zero in both scenes, it still submitted the same counts (CPU p50/p95 W1 5.063/5.221 ms; W2 50.182/52.087 ms).
