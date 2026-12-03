# Direct BOOX pen in Sketchbook (private debug build)

Open a named sketch and draw with the black nib. On a supported BOOX the app requests live ink on the display from the Android samples, without a menu option. Android still collects the stroke, commits it once at lift, and draws the final vectors. **This is a candidate for the Note Air 3 C, not a measured latency result.** The Android front-buffer build did not solve the reported lag. The earlier raw-reader build at `5f3f439` received Android input but no SDK drawing callbacks. Neither build is the mechanism tested here.

## Build and scope

```sh
./scripts/lab-build --offline -PbooxEditorLab=true -PbooxFastInk=true \
  :prototypes:editor:lintDebug :prototypes:editor:assembleDebug :prototypes:editor:assembleDebugAndroidTest
```

Both flags are required for this private APK. It has the normal package, Sketchbook launcher and no extra permission. The direct build links the pinned pen 1.5.9 and device 1.3.7 AARs without transitives, raw-reader JNI, Rx or a vendor content provider. The SDK initializes its device implementation on first access; this path needs no Rx application context. The default build remains vendor-free. Do not redistribute the vendor APK.

## Command contract

The pinned [Onyx Activity](https://github.com/onyx-intl/OnyxAndroidDemo/blob/ec512c79c0d39c1e294214d36580ce4c914bbea6/app/OnyxPenDemo/src/main/java/com/onyx/android/eink/pen/demo/scribble/ui/ScribbleEpdControllerDemoActivity.java) starts the pen, selects a style, resumes drawing on down, moves to a point in the host View, sends move history and the current point, then finishes and raises the pen. The [scribble API note](https://github.com/onyx-intl/OnyxAndroidDemo/blob/ec512c79c0d39c1e294214d36580ce4c914bbea6/doc/Scribble-API.md) distinguishes View coordinates from mapped display coordinates and warns that other screen updates can be held during scribbling.

The pinned public `EpdPenManager` bytecode supplies a complete host-local family. This editor binds the sheet, starts with a black fixed-width pencil scaled to the view, resumes, then uses `moveTo(x,y,width)` and `quadTo(x,y,DU)` on that same host. It includes the last coordinate and calls `penUp()` **once**, not also `onTouchUp()` (which itself calls both). It pauses and stops before Android commits and replays. As in the pen reference handoff, it requests a handwriting repaint of the sheet only, never a screen-wide refresh. Unlike the Activity's timed pause and queued pressure-point stream, this adapter sends every point inline on the input thread. A cancel raises the pen without sending another point. It never opens a raw reader or changes system refresh settings.

Only the known SDM SDK implementation is selected, and only if its public `supportScreenHandWriting()` finds the pen-state method. The SDK's base implementation has no-op draw methods. The support check does **not** confirm point delivery. `getPenState()` is read before start, while drawing, and after stop; zero can be the SDK's default when no answer is available. Neither the return of a void call nor the state query proves pigment moved.

Only a focused, unobscured, fully visible sheet with a submitted scene can send a single black nib contact to the SDK. No framework traversal repaints the sheet while the pen owns it. Menus, layout/focus/lifecycle changes, unexpected pointers or samples outside the sheet release it. Recontact before the preceding replay frame is submitted stays on Android for that contact. A missing capability or SDK exception selects the existing Android fallback (front buffer when available); a partially interrupted stroke can replay from Android's retained samples. Erasing remains Android-owned.

## Check on the tablet

Use a disposable named sketch. With the nib **still moving**, does a line follow it more closely than in the installed Android build? Does it settle in the same position at lift without a second mark? Pan away and back, Undo once, and wait for **Saved**. A line that first appears at lift fails the live-ink gate.

For a request record, inspect the named Activity with
`adb -s "$SERIAL" shell dumpsys activity org.sketchfield.prototype.editor/.NamedEditorActivity sf-pen`.
Look for `backend=boox-direct`, `reason=lift`, a new epoch with start/moveTo/quad/up/stop requests, SDK state readings and an Android lift. Fallback is identified separately. There are no sample coordinates or per-MOVE log messages. Compare against observation of the **physical panel**; an emulator, screenshot or nonzero counter cannot confirm hardware ink.
