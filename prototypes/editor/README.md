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

This is a small-scene document replay check. It does not select a shipping renderer or test nib tracking, E Ink refresh, or the physical [Phase 0b gate](../../docs/roadmap.md).
