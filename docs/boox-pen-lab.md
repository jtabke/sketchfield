# BOOX live-ink experiment (B)

On the Note Air 3 C the operator saw the buffered control's line trail the moving nib; BOOX Notes and Boox Draw felt faster. This is enough to prioritize live ink. It is **not** a timing measurement. The original 40-dot capture timed Android draws, not visible ink or motion. **B is host-tested, not validated on a BOOX panel.** Ink in this lab is temporary.

## The comparison

One optional APK, one black pencil, one `SurfaceView`, one vector finalizer. Choose the mode **before** a run:

| Launch mode | Pen sample source | Who draws during motion? |
| --- | --- | --- |
| `surface` (default) | Android stylus events, including history | The app posts to the surface. No SDK session. Useful for isolating the change of surface or recovering from an unsupported device. |
| `raw-off` | BOOX SDK raw reader | The app posts the live points to the same surface; the firmware renderer is off. |
| `raw-on` | **The same** BOOX SDK raw reader | Only the firmware track. Sketchfield requests **no frame per MOVE**. The app still collects the actual points. |

Compare **raw-off vs raw-on**, not just A vs B. They share the same SDK version, input stream type, handling of the cumulative list, 4-world-unit pen, camera, APK, permissions and refresh profile. Mode A uses a different, pressure-varying brush and normal Android window. B keeps raw pressure and timestamps but deliberately draws a monoline; this trial does not validate pressure-brush parity.

[Notable's input handler](https://github.com/Ethran/notable/blob/dc7e43b4ae08287404d5451a7bade6a96e145a08/app/src/main/java/com/ethran/notable/editor/canvas/OnyxInputHandler.kt#L62-L84) captures the cumulative stroke separately from the firmware track. Its [raw drawing controller](https://github.com/Ethran/notable/blob/dc7e43b4ae08287404d5451a7bade6a96e145a08/app/src/main/java/com/ethran/notable/editor/canvas/RawDrawingController.kt#L20-L43) coordinates who may post while the pen or camera is moving. [Boox Draw 0.0.1](https://github.com/steffest/Boox-EinkDraw/blob/d32711c17926f6518f58e268cc373d1728d4a7d9/app/src/main/java/com/boox/einkdraw/HardwarePenSurfaceView.kt#L1027-L1085) collects points while the hardware writes, then rasterizes a layer and updates its bitmap snapshot on lift. Neither requires us to adopt its document format or copy its implementation.

**What is different here:** request just the SDK firmware renderer/reader (`FEATURE_SF_TOUCH_RENDER`), not the combined firmware and Android-event renderers. Do not send the same pen sample through a second live path. Apply the zoomed pen width on attach. At lift, take the cumulative list **instead of** concatenating it with individual moves; retain endpoints and use the move stream if no list arrives. Commit one world-coordinate vector. Prepare the final pixels, suspend only the firmware renderer around the surface post, then rearm it; the reader stays on. Repair the damaged area including any stroke that intersects the actual surface clip. The SDK's delayed pen-up callback is disabled; END schedules the post. No whole-layer bitmap copy, fixed settle timer, prediction, disk I/O or app-requested full-screen EPD refresh for each stroke. These are choices to test, **not** claims of beating either reference. The SDK and firmware can still schedule their own work.

A two-finger transform releases raw mode, redraws from vectors and reopens it with the new width. Pause, focus loss, cancellation and surface replacement revoke the old callback generation before closing the helper. Ink is confined to the sheet below the single toolbar. A failed raw attach is labeled as a **surface fallback**, not scored as raw. A surface-post or cleanup failure stops the trial. The public SDK can also silently accept a request on incompatible firmware: its enabled flags and a successful build do not prove a visible track.

## Build and identify the APK

```sh
./scripts/lab-build -PbooxLab=true :probe:testBooxUnitTest :probe:lintBoox :probe:assembleBoox
sha256sum probe/build/outputs/apk/boox/probe-boox.apk
```

The artifact is an **arm64 debug lab APK**, package `org.sketchfield.probe.booxlab`. Without the Gradle property there is **no boox variant and no vendor repository**; `./scripts/lab-build` still makes the original `org.sketchfield.probe`. With a warm cache both builds can run with `--offline`. No SDK distribution, credentials or AARs belong in the checkout.

For a separately authorized bench session, these commands target only B. The install has **no replace flag**; stop if the package or signature is unexpected. Each `-S` launch starts a new temporary sheet.

```sh
: "${SERIAL:?select the intended tablet first}"
apk=probe/build/outputs/apk/boox/probe-boox.apk
B=org.sketchfield.probe.booxlab/org.sketchfield.probe.BooxLabActivity
adb -s "$SERIAL" install "$apk"
adb -s "$SERIAL" shell am start -S -n "$B" --es mode raw-off
# After the raw-off trial, same sheet layout and pencil:
adb -s "$SERIAL" shell am start -S -n "$B" --es mode raw-on
adb -s "$SERIAL" shell dumpsys activity "$B" sf-pen
```

`sf-pen` reports the requested mode, reader, active/stopped/fallback state, committed stroke and sample counts, strokes supplied by a cumulative list, zoom and number of software surface posts. No pen coordinates are printed. A valid raw run has `reader=sdk active=true stopped=false fallback=none`, plus the expected **finished** strokes. If a raw track appears but the count stays zero, or the vectors do not return after panning, the path **failed**. Do not call the regular control's `sf-latency` recorder against B or interpret a post count as panel timing.

**Cancellation regression (Android fallback only):** On an API 31 emulator, dispatch these stylus events through the Activity in one main-thread task: commit a dot, send DOWN/MOVE/CANCEL, then send a fresh DOWN/UP without yielding. The canceled stroke must not count. `sf-pen` must report two strokes and `down=false` both immediately after the fresh tap and after the queue drains. This checks event handling, not firmware ink or panel latency.

## SDK provenance and boundary

The [official pen guide](https://github.com/onyx-intl/OnyxAndroidDemo/blob/ec512c79c0d39c1e294214d36580ce4c914bbea6/doc/Onyx-Pen-SDK.md) documents the separate controls, view-local limit, cumulative list and close/unlock. For this experiment the official Maven origin works over **certificate-verified HTTPS** in the pinned build container, without an insecure HTTP repo, alternate binary mirror or TLS downgrade. Only the explicit BOOX group is resolved there. The vendor coordinates match the core versions in [Notable's version catalog](https://github.com/Ethran/notable/blob/dc7e43b4ae08287404d5451a7bade6a96e145a08/gradle/libs.versions.toml); no reference-app code or libraries extracted from a tablet or APK are used.

Direct BOOX AAR inputs (`com.onyx.android.sdk`); each linked **vendor POM** declares **BSD-3**:

| Artifact | Version | Artifact | Version |
| --- | --- | --- | --- |
| [onyxsdk-pen](https://repo.boox.com/repository/maven-public/com/onyx/android/sdk/onyxsdk-pen/1.5.9/onyxsdk-pen-1.5.9.pom) | 1.5.9 | [onyxsdk-device](https://repo.boox.com/repository/maven-public/com/onyx/android/sdk/onyxsdk-device/1.3.7/onyxsdk-device-1.3.7.pom) | 1.3.7 |
| [onyxsdk-base](https://repo.boox.com/repository/maven-public/com/onyx/android/sdk/onyxsdk-base/1.8.10/onyxsdk-base-1.8.10.pom) | 1.8.10 | [onyxsdk-baselite](https://repo.boox.com/repository/maven-public/com/onyx/android/sdk/onyxsdk-baselite/1.1.2/onyxsdk-baselite-1.1.2.pom) | 1.1.2 |
| [onyxsdk-penbrush](https://repo.boox.com/repository/maven-public/com/onyx/android/sdk/onyxsdk-penbrush/1.1.2/onyxsdk-penbrush-1.1.2.pom) | 1.1.2 | [onyxsdk-geometry](https://repo.boox.com/repository/maven-public/com/onyx/android/sdk/onyxsdk-geometry/1.1.8/onyxsdk-geometry-1.1.8.pom) | 1.1.8 |

For each of these six BOOX coordinates, [Gradle verification metadata](../gradle/verification-metadata.xml) pins the AAR and Gradle module metadata (`.module`), not the POM. The BSD-3 declarations come from the separately inspected vendor POMs linked above.

The BOOX dependencies are allowlisted rather than importing the base SDK's network, storage, native brush-replay and utility stack. The only native files in B are the official pen AAR's arm64 reader and C++ runtime. No `libneo_pen.so`, hidden-API exemption, privileged permission, network permission or global refresh-setting change. Android lint flags an unrelated trust manager in the OEM base AAR: the lab does not call its network code and **must not gain network permission**.

This is evidence about these exact artifacts, not a blanket license for every BOOX binary. Two excluded transitives (`onyxsdk-pennative:1.0.5`, `onyxsdk-commons-io:2.5`) do not declare a license in their POMs. Before sharing a vendor APK, inventory the actual packaged code, embedded native libraries and assets, check rights and notices, and confirm supported firmware. No distribution decision here.

## What remains unverified

Use the [physical validation protocol](validation.md) and [matched-speed trail scoring](latency.md). Score the gap **while moving** at comparable nib speed, separately from first contact. Inspect fast recontact and lift at 1× and zoomed: no gap, flash, double line, width/position jump or dropped dot; pan away and back to force vector replay. Also check toolbar edges, pen plus palm, navigation and repeated interruption/recovery. A failed wraparound post, missing reader event or old-epoch callback is not a fast result. If immediate rearming hides the final post on this firmware, compare a different handoff order before changing the brush. Do not build the sketchbook on B until the hardware gates pass.
