# Temporary stroke editor

Draw with a pen, use **Undo / Redo** on the top row, and pan with two fingers. Fingers do not draw. **Nothing is saved**: recreating the Activity, including rotation, starts a blank sheet. Use synthetic marks, not real notes.

This APK (`org.sketchfield.prototype.editor`) depends on [the JVM core](../../core/), not on the control or the BOOX SDK. While the pen is down it previews a reusable sample buffer. At lift the document snapshots the ordered samples and the sheet clears the preview. A draw replays the visible document strokes in order and then any unfinished stroke. Panning moves the camera, not the samples. The basic pen maps nominal pressure 0–1 to widths of 2–6 world units at a fixed scale of one pixel per unit. It clamps the width input, not the stored pressure.

## Build and repeat the check

From the repository root, using the [pinned lab environment](../../CONTRIBUTING.md):

```sh
./scripts/lab-build :core:test :prototypes:editor:lintDebug :prototypes:editor:assembleDebug \
  :prototypes:editor:assembleDebugAndroidTest
```

The runnable APK is `prototypes/editor/build/outputs/apk/debug/editor-debug.apk`. The JVM tests cover buffer reuse, pressure replay at far coordinates, undo/redo order and branching. The default `./scripts/lab-build` still checks the measured control.

For the UI check, **start and unlock your own disposable AVD**. Set `SERIAL` to its exact `emulator-PORT` and `AVD_NAME` to its name. Skip this step if you do not own an available emulator. With host `adb` on PATH:

```sh
prototypes/editor/check-emulator "${SERIAL:?set the disposable emulator serial}" "${AVD_NAME:?set its AVD name}" && \
  adb -s "$SERIAL" shell am start -n org.sketchfield.prototype.editor/.EditorActivity   # open a blank sheet
```

The check verifies the AVD name before installing the debug and test APKs. It starts a fresh sheet, injects two stylus traces, taps Undo then Redo, and drags two finger pointers. It checks pixels on the composed screen after each step, including ink at the translated positions and paper at the old ones. The screenshots stay in memory. Expect `PASS: final ink redrawn at the new positions`.

This is a small-scene document replay check. It does not select a shipping renderer or test nib tracking, E Ink refresh, or the physical [Phase 0b gate](../../docs/roadmap.md).
