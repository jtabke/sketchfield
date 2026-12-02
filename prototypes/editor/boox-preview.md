# BOOX editor lab: firmware preview, editable result

**Host-tested candidate, not a backend decision.** The normal editor draws Android View frames while the nib moves. This separate **Sketchfield BOOX Editor Lab** requests a firmware track on a SurfaceView instead. It is not the [standalone raw-off/raw-on comparison](../../docs/boox-pen-lab.md) at `a4ad4fa`; keep that comparison for isolating the preview itself. No BOOX panel or physical pen was used for the editor checks.

## Build and identify

```sh
./scripts/lab-build --offline -PbooxEditorLab=true :prototypes:editor:testBooxEditorUnitTest \
  :prototypes:editor:lintBooxEditor :prototypes:editor:assembleBooxEditor :prototypes:editor:assembleBooxEditorAndroidTest
sha256sum prototypes/editor/build/outputs/apk/booxEditor/editor-booxEditor.apk
```

The **arm64 debug** APK is `org.sketchfield.prototype.editor.booxlab`, activity `org.sketchfield.prototype.editor.EditorActivity`. It has **no uses-permissions** and its own private synthetic checkpoint. Use only throwaway marks; do not import real files. Neither the normal editor nor either probe needs to be replaced. This build uses the standalone lab's six allowlisted BOOX AARs, support libraries and [existing verification hashes](../../gradle/verification-metadata.xml); no distribution grant is implied. Without either lab property there is no BOOX repository, variant, SDK code or native library in the default editor.

## What owns the stroke?

- **While attached:** only the SDK reader supplies ink. Only the firmware is asked to preview it. The SDK itself dispatches callbacks to the host View; the app's MOVE/LIST handlers collect points without requesting a draw or updating the toolbar. At END the cumulative list replaces individual moves; preserve missing endpoints or use the SDK move stream when the list is absent. No predictions or duplicate Android samples.
- **At lift:** use the contact's original camera to convert sheet pixels to world coordinates. Keep SDK timestamps and convert device pressure to nominal editor units by dividing by the SDK's reported positive maximum (no guessed 4096 or data clamp). The real `EditorSession` adds one `StrokeDocument` stroke. Its normal `BasicPen`, bounds replay, Undo/Redo and asynchronous Saved acknowledgement are unchanged. The lab requests a **4-world-unit firmware pencil at the current zoom**, matching only the nominal midpoint of the final 2–6-unit BasicPen. Pressure calibration and live/final width parity on a BOOX are **unverified**.
- **Missing SDK END:** use the pen pointer's Android UP and next DOWN as contact boundaries, as in Sketchfield's standalone reference at `9dfe6c2`. UP alone leaves the draft open for a delayed SDK END. The next pen DOWN discards an unfinished draft. If another SDK BEGIN already arrived after that UP, retain only the SDK points from that BEGIN onward. Without confirmed recontact a repeated BEGIN does not split a stroke. Neither Android edge adds points, commits an edit or feeds the SDK.
- **Handoff:** replay the whole visible W0 sheet, not a new document or cached ink layer. Disable only firmware *rendering* around the surface post, then rearm; do not stop the reader. If another SDK contact is down, defer the post to its lift. A surface post is not proof that pixels are visible.
- **Bounds and interruption:** limit raw input to the visible sheet below the toolbar. Discard an invalid/out-of-limit contact. Retire the receiver before closing the helper on cancel, a two-finger transform, Overview, popup, focus loss, pause or surface replacement. An old callback cannot edit the new page. Lift all fingers after a pinch before writing.
- **Eraser:** a coherent SDK erase gesture uses the existing whole-stroke sweep, radius 8 view pixels, committed only at lift. There is no app-drawn live erase preview in raw mode. If Android signals a flipped tip/primary button at DOWN, discard that contact, close the helper and label the portable fallback. **Lift and erase again** on a new DOWN. If attachment fails, no raw edit is accepted; subsequent clean gestures use normal Android input on the same page. A close/post error stops pen input rather than layering a new pen over an uncertain track.

The [Onyx callback guide](https://github.com/onyx-intl/OnyxAndroidDemo/blob/ec512c79c0d39c1e294214d36580ce4c914bbea6/doc/Onyx-Pen-SDK.md#L38-L84) and [sample](https://github.com/onyx-intl/OnyxAndroidDemo/blob/ec512c79c0d39c1e294214d36580ce4c914bbea6/app/OnyxPenDemo/src/main/java/com/onyx/android/eink/pen/demo/scribble/ui/ScribbleTouchHelperDemoActivity.java#L273-L305) distinguish the cumulative list from END. [Notable](https://github.com/Ethran/notable/blob/dc7e43b4ae08287404d5451a7bade6a96e145a08/app/src/main/java/com/ethran/notable/editor/canvas/OnyxInputHandler.kt#L64-L102) records the page at BEGIN and handles drawing/erasing from the list; our editor intentionally waits for END. In the [pinned pen 1.5.9 AAR](https://repo.boox.com/repository/maven-public/com/onyx/android/sdk/onyxsdk-pen/1.5.9/onyxsdk-pen-1.5.9.aar), `RawInputReader.releaseReceived` sends a nonempty list before END. For both tools `invokeTouchPointListEnd` passes `releaseOutLimitRegion`, true for `PEN_RELEASE_OUT_LIMIT_REGION` (3), **not** “success”. That flag and our bounds checks still discard a crossed-limit contact.

## Host checks and diagnostics

On a fresh named API 31 x86_64 AVD, [the test runner](src/androidTestBooxEditor/java/org/sketchfield/prototype/editor/BooxEditorCheck.kt) substituted only the SDK connection. During 30 raw MOVEs and a competing Android nib gesture there were **zero additional app replay requests or surface posts**, no app ink at the sampled pixels and no edit. It checked cumulative samples, force and timestamps, one add per lift, rapid cancel/recontact, pan/pinch replay, Undo/Redo, erasing and private checkpoint bytes on disk. Opening More retired the old helper; neither its late END nor a simulated partial attach could erase the saved line. The Android-only eraser fallback required a fresh contact.

Omitting the first SDK END across two real Android stylus contacts reproduced a saved connector between the two SDK positions. In erase mode the connector removed a saved line between the positions, not just the intended dot. With the contact-boundary fix the same test saves only the second SDK dot, or erases only that dot; each change advances the revision once and one Undo restores the prior IDs and samples. These are app and checkpoint results, not observations of missing firmware callbacks.

The candidate contains only ARM native libraries; it does not install unchanged on this x86_64-only image. For these **emulator-only** checks, a separately aligned and debug-signed copy omitted exactly `lib/arm64-v8a/{libonyx_pen_touch_reader,libc++_shared}.so`. All other uncompressed APK entries, including every DEX, manifest and resource, matched. This also exercised the real non-BOOX fallback (redraw, zoom, Overview, save failure/Retry and cold reopen). Neither this copy nor the fake runner tests loading a native reader or driving a display track. Use **only the original arm64 artifact** for a future BOOX gate.

To repeat the stream check with the target and test APKs on an **explicitly selected disposable AVD**:

```bash
[[ ${SERIAL:?} =~ ^emulator-[0-9]+$ ]] || exit 1
[[ $(adb -s "$SERIAL" emu avd name | tr -d '\r' | head -1) == "${AVD_NAME:?}" ]] || exit 1
adb -s "$SERIAL" shell am instrument -w -e check raw-stream \
  org.sketchfield.prototype.editor.booxlab.test/org.sketchfield.prototype.editor.BooxEditorCheck
```

**Next hardware gate, only in a separately authorized session:** read `sf-pen` from the foreground editor Activity's dump. `reader=sdk editable=true fallback=none stopped=none` means *attachment*, not visible ink. `rawAdds`, `listContacts`, `pressureMax`, `requests` and `surfacePosts` help distinguish a silent reader from a failed visual handoff; no sketch coordinates are reported. Do not score `reader=android` as raw. After the independent standalone A/B, compare the moving nib at matched speed and preset against Notes/the normal editor. Check dots, fast recontact, a pressure ramp at 1× and zoomed, the toolbar edge/popup, both eraser signals, pan away/back, Undo and Saved/reopen. Interrupt and resume, rotate and leave: verify no double line, jump, missing vector or locked track. Stop on failure. No latency or cleanup claim from the host build.
