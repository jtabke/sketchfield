# BOOX live-ink experiment (B)

**Earlier `raw-on` trial: FAILED on the Note Air 3 C.** The operator saw no mark. The installed B for that trial was `a4ad4fab6db963fcf5fb0ca2c65bfb47ed24aa94` (preserved APK SHA-256 `7de497f4da7b59a9dc78144ae3940f4718e49648b304326c9e76a0b0a08db7bc`). An active helper is not evidence of input delivery, firmware ink or a settled stroke. The `reference` arm is a separate comparison, not an explanation of that blank. Ink in B is temporary.

## The comparison

One optional APK, one black pencil, one vector finalizer. Choose the mode **before** a run; the toolbar names it. Omitting the `mode` extra selects `surface`, not a raw mode:

| Launch mode | Pen sample source | Who draws during motion? |
| --- | --- | --- |
| `surface` (default) | Android stylus events, including history | The app posts to the surface. No SDK session. Useful for isolating the change of surface or recovering from an unsupported device. |
| `raw-off` | BOOX SDK raw reader | The app posts the live points to the same surface; the firmware renderer is off. |
| `raw-on` | **The same** BOOX SDK raw reader | Only the firmware track. Sketchfield requests **no frame per MOVE**. The app still collects the actual points. |
| `reference` (explicit only) | BOOX SDK callback, **not** a second Android point stream | Request the Boox Draw helper pairing on a normal window `View`. Only the SDK owns the live track. A failed attach **stops**, never substitutes Android ink. |

Compare **raw-off vs raw-on**, not just A vs B. They share the same SDK version, input stream type, handling of the cumulative list, 4-world-unit pen, camera, APK, permissions and refresh profile. Mode A uses a different, pressure-varying brush and normal Android window. B keeps raw pressure and timestamps but deliberately draws a monoline; this trial does not validate pressure-brush parity.

[Notable's input handler](https://github.com/Ethran/notable/blob/dc7e43b4ae08287404d5451a7bade6a96e145a08/app/src/main/java/com/ethran/notable/editor/canvas/OnyxInputHandler.kt#L62-L84) captures the cumulative stroke separately from the firmware track. Its [raw drawing controller](https://github.com/Ethran/notable/blob/dc7e43b4ae08287404d5451a7bade6a96e145a08/app/src/main/java/com/ethran/notable/editor/canvas/RawDrawingController.kt#L20-L43) coordinates who may post while the pen or camera is moving. [Boox Draw 0.0.1](https://github.com/steffest/Boox-EinkDraw/blob/d32711c17926f6518f58e268cc373d1728d4a7d9/app/src/main/java/com/boox/einkdraw/HardwarePenSurfaceView.kt#L1027-L1085) collects points while the hardware writes, then rasterizes a layer and updates its bitmap snapshot on lift. Neither requires us to adopt its document format or copy its implementation.

**Original `raw-off`/`raw-on` pair:** request just the SDK firmware renderer/reader (`FEATURE_SF_TOUCH_RENDER`), not the combined firmware and Android-event renderers. Do not send the same pen sample through a second live path. Apply the zoomed pen width on attach. At lift, take the cumulative list **instead of** concatenating it with individual moves; retain endpoints and use the move stream if no list arrives. Commit one world-coordinate vector. Prepare the final pixels, suspend only the firmware renderer around the surface post, then rearm it; the reader stays on. Repair the damaged area including any stroke that intersects the actual surface clip. The SDK's delayed pen-up callback is disabled; END schedules the post. No whole-layer bitmap copy, fixed settle timer, prediction, disk I/O or app-requested full-screen EPD refresh for each stroke. These are choices to test, **not** claims of beating either reference. The SDK and firmware can still schedule their own work.

A two-finger transform releases raw mode, redraws from vectors and reopens it with the new width. Pause, focus loss, cancellation and surface replacement revoke the old callback generation before closing the helper. Ink is confined to the sheet below the single toolbar. In the original pair, a failed raw attach is labeled as a **surface fallback**, not scored as raw. A surface-post or cleanup failure stops the trial. The public SDK can also silently accept a request on incompatible firmware: its enabled flags and a successful build do not prove a visible track.

## What the reference arm tests

[Boox Draw release V0.0.1](https://github.com/steffest/Boox-EinkDraw/releases/tag/V0.0.1) is commit `d32711c17926f6518f58e268cc373d1728d4a7d9`. Its [host and input dispatch](https://github.com/steffest/Boox-EinkDraw/blob/d32711c17926f6518f58e268cc373d1728d4a7d9/app/src/main/java/com/boox/einkdraw/HardwarePenSurfaceView.kt#L431-L480) use a **View**, despite the class name. Its [setup](https://github.com/steffest/Boox-EinkDraw/blob/d32711c17926f6518f58e268cc373d1728d4a7d9/app/src/main/java/com/boox/einkdraw/HardwarePenSurfaceView.kt#L573-L625) differs from the [official SurfaceView example](https://github.com/onyx-intl/OnyxAndroidDemo/blob/ec512c79c0d39c1e294214d36580ce4c914bbea6/app/OnyxPenDemo/src/main/java/com/onyx/android/eink/pen/demo/scribble/ui/ScribbleTouchHelperDemoActivity.java#L114-L148).

* **Routing.** In both pen SDKs, `create(view, mask, callback, false)` disables the APP touch listener. It is **not** the overload `create(view, boolean, callback)`, where the boolean selects SF vs APP. The two-argument overload chooses based on stylus support. `ALL=3` creates **both** SF (2) and APP (1); it does not auto-select one or include APP_PEN (4). With the listener off, explicitly feeding the sheet's pen-class MotionEvents once runs the APP handler, but its drawing point callbacks are **not** forwarded to the client; for a recognized pen it also skips APP EPD move/quad rendering. SF supplies the client callback. A handled event is not a sample acknowledgement. Fingers navigate; erasing callbacks are counted, not committed.
* **Startup.** Initialize the SDK Rx application context. Set width, disable finger ink and finger-only mode, set black, limit to the visible sheet, open, then apply pencil style and reapply width/color. Call `setRawDrawingRenderEnabled(false)` followed by **combined** `setRawDrawingEnabled(true)`. Open resets cached flags; the first call can be a no-op. The combined call sets render, then input, then brush/eraser defaults. The final queried render flag should be **true**, not false. The original pair force-disables the backends, then enables input and render separately, in the opposite order.
* **Handoff.** No holder or overlying ink View in this arm. Like the [release finalizer](https://github.com/steffest/Boox-EinkDraw/blob/d32711c17926f6518f58e268cc373d1728d4a7d9/app/src/main/java/com/boox/einkdraw/HardwarePenSurfaceView.kt#L1020-L1085), accept one list (or moves without a list), commit on END, and publish on pen-up refresh or a single 120 ms fallback. Recontact defers that post. No app live path, per-lift renderer disable/rearm, or invalidation loop. We replay vectors with the same 4-unit pencil as the controls (Draw defaults to 5 px). We request a **sheet-scoped** handwriting invalidate with the normal window draw, not Draw's full-root refresh from `onDraw`.
* **Boundary.** The [release build](https://github.com/steffest/Boox-EinkDraw/blob/d32711c17926f6518f58e268cc373d1728d4a7d9/app/build.gradle.kts) uses pen 1.5.2 / base 1.8.4 / device 1.3.3, compile/target 34, min 26, and a portrait Activity. Its build declares no ABI filter: the public pen AAR has arm64, armv7, x86 and x86_64 readers, while its added native brush engine is arm64 only. The release also uses app-extracted classes and a hidden-API exemption. We keep B's verified 1.5.9 / 1.8.10 / 1.3.7, compile 35 / target 34 / min 29, arm64 and normal window policy. No exemption, extracted brush code, global refresh change or added permission. The public pen guide/demo and the pen AAR manifest specify no app-declared pen service or grant. The excluded base SDK optional shared library is `org.apache.http.legacy`, not a pen library.

**Contact boundaries (host replay).** The [Onyx pen guide](https://github.com/onyx-intl/OnyxAndroidDemo/blob/ec512c79c0d39c1e294214d36580ce4c914bbea6/doc/Onyx-Pen-SDK.md#4receive-touch-point-data) puts the cumulative LIST before END. In the pinned 1.5.9 bytecode, `RawInputReader.releaseReceived` delivers the nonempty list before the end callback; `SFTouchRender.ReaderCallback` posts both in order to the same View. This orders one reader, not Android's sheet events relative to it.

After Android UP(A) then DOWN(B), keep accepting SDK points and LIST for A. If END(A) comes next, commit A; its refresh must not post over B. If BEGIN(B) comes first, discard the still-unfinished A. If BEGIN arrived after UP but ahead of DOWN, keep its SDK suffix separately: use only that suffix if DOWN confirms recontact before END. Without confirmation, a repeated BEGIN remains in the same stroke. Android supplies neither geometry nor a synthetic END. Revoking the reader drops the unfinished draft and any suffix. This rule does not recover reordered SDK ENDs or explain a blank panel.

The routing and setter order above were checked with `javap -c -p` on `TouchHelper`, `AppTouchRender` (including its callback) and `SFTouchRender`. The comparison input was the **official Maven** [1.5.2 pen AAR](https://repo.boox.com/repository/maven-public/com/onyx/android/sdk/onyxsdk-pen/1.5.2/onyxsdk-pen-1.5.2.aar), SHA-256 `d344e02b42ba5fcb7c03c214b31ec67adf66e8bdba57fd9e96981209e6d6c6a0`; its Git blob matches the release tree's `c36256b7881bbcaa21a8dca1445ebd4a03874339`. It is **not** a new build dependency. Matching public calls does not establish that the firmware implements them. The changed helper pairing, target composition and handoff are tested **together**; a pass would not identify which difference mattered.

## Build and identify the APK

```sh
./scripts/lab-build --offline -PbooxLab=true :probe:testBooxUnitTest :probe:lintBoox :probe:assembleBoox
sha256sum probe/build/outputs/apk/boox/probe-boox.apk
```

The artifact is an **arm64 debug lab APK**, package `org.sketchfield.probe.booxlab`. Without the Gradle property there is **no boox variant and no vendor repository**; `./scripts/lab-build` still makes the original `org.sketchfield.probe`. With a warm cache both builds can run with `--offline`. No SDK distribution, credentials or AARs belong in the checkout.

Standalone reference build: installed source `2c80c2315623299a10b074b90e44131e5a5b9a7e`, APK SHA-256 `89a326d3e426aaf19048ec3b2ce04bbdb2fb830f25f6114ec3a75070e98ba657`. The build host keeps a private copy at `${XDG_DATA_HOME:-$HOME/.local/share}/sketchfield-lab/standalone-reference/<sha256>/probe-boox.apk`, with `SHA256SUMS`. This identifies the signed file, not all future debug builds. Pinned offline tests (17 B, 6 control), lint and assembly passed. `aapt2` found one launcher, arm64 only and **no requested permissions** in B. These are build checks, not panel observations. The subsequent host replay fixes are not in this APK.

**Not an installation instruction.** This candidate uses the existing standalone B package and component. Updating it would replace the disposable B APK and lose its current in-memory sheet. It does not replace control A, Boox Draw or the separate editor prototype. Keep the installed and host-pinned B intact unless the owner explicitly authorizes a later replacement. Each `-S` launch also discards B's temporary sheet.

Only for a separately authorized bench session **with the verified candidate already installed**:

```sh
: "${SERIAL:?select the intended tablet first}"
B=org.sketchfield.probe.booxlab/org.sketchfield.probe.BooxLabActivity
adb -s "$SERIAL" shell am start -S -n "$B" --es mode reference
adb -s "$SERIAL" shell dumpsys activity "$B" sf-pen
```

An `unknown mode` label is not a reference run (older B builds do not know this extra value). The smallest gate is **one moving black pen-tip stroke** (no side button) on the sheet: ink follows the nib before lift, one settled stroke remains after lift and replays after a two-finger pan. A blank live track or missing final mark is a failure regardless of any flag or count.

### Compare the two `sf-pen` replies on the bench host

In a separate diagnostic read, seven strokes belonged to an inactive Android `surface` sheet, not the selected raw sheet. They do not explain the blank run. For a later authorized trial **we** will bracket the existing moving pen-tip stroke: one component reply while idle before contact, one after lift and settle, **before the pan**. The toolbar should say `reference · SDK · pen tip`. No extra action, command or upload for the person drawing.

Give the [offline helper](../scripts/sf_pen.py) the two local texts in order. For example, in Bash with the replies already in memory:

```sh
python3 scripts/sf_pen.py <(printf '%s\n' "$before") <(printf '%s\n' "$after")
```

It neither calls adb nor saves the input. Keep **all** the component's activity blocks in each reply, not just a `grep` match. Exactly one sheet in each must be both resumed and focused **before** checking its mode. Both must report `requested=reference target=window reader=sdk active=true stopped=false fallback=none`, requested `featureMask=3` and true queried `helperCreated`, `helperInput` and `helperRender` flags. These are setup checks; none measures reader activity.

Match the [Android 12 `ACTIVITY` header](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-12.0.0_r1/services/core/java/com/android/server/wm/ActivityTaskManagerService.java) (lab component, record and PID) and the app's `task`, `session` (elapsed time in ns at Activity creation) and `epoch` (changes on reader revocation, including navigation). A stripped `task=` line has **no process identity**. A missing `ACTIVITY` header, ambiguous focus, reattachment, fallback or decreasing counter yields no comparison. PIDs can be reused; the app supplies no boot ID, process-start ID or APK fingerprint. Use **only** two replies from one known uninterrupted trial on the same device/build. If restart, ordering or provenance is in doubt, discard the pair.

The helper prints **+interval delta / cumulative after total** for each counter. Totals belong to the temporary sheet, not the epoch or the last contact. State flags and the final stroke-count markers are shown separately.

| Observation (deltas across one contact) | What it distinguishes |
| --- | --- |
| `windowTipDown` vs `androidTipDown/Move/Up` | Android classified a tip in this window vs on this sheet. A toolbar tap is not sheet input. If neither Android nor SDK pen counters advance, this sheet reports no pen activity in the interval. Android zero alone need not mean SF zero. |
| `windowEraserDown`, `androidEraserDown` or `eraseBegin/Move/List/End` rise | Eraser stream, intentionally no vector. Do not score this as blank pen ink. |
| Sheet tip and `fed` rise, `sdkBegin` stays zero | Framework events reached the helper; no SDK drawing begin delivered. `handled` does **not** prove an SF point. |
| `sdkBegin`, `sdkMove`, `sdkList`, `sdkListPoints` and `sdkEnd` vs `strokes`, `listStrokes` and `samples` | Callbacks can arrive without a nonempty commit, even at END. `strokes` counts committed vectors, `listStrokes` the subset that used a cumulative list, `samples` the retained points across **all** committed vectors. `cancels`, `discardedDrafts`, `down`, `stopped/reason` distinguish a discarded/interrupted run. |
| `strokes` advances; `finalDrawnThrough` or `finalPostedThrough` trails the new total | The vector is committed. The markers say **through which committed stroke count**, not how many times a frame was drawn. The first is set in View draw; the second advances on a matching HWUI **frame-commit callback**. `finalPosts` counts those advances, not strokes. Check `awaitingLiftPost` and recontact. With `hwui=false` no such callback is registered: a missing post marker does not prove no frame went out. |
| `finalPostedThrough` catches up, no visible mark | The app submitted a frame; layer/compositor/EPD presentation is still unproven. This is not an input-success or latency result. |

No point values, per-MOVE logs, capture files or diagnostics overlay. `surfacePosts` counts actual holder posts; zero is expected for `reference`. Do not run A's `sf-latency` recorder against B.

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

The [BOOX build](../probe/build.gradle.kts) excludes the SDK's network/storage dependencies and two transitives with no license declaration in their POMs (`onyxsdk-pennative:1.0.5`, `onyxsdk-commons-io:2.5`). That does not remove classes or resources *inside* a selected AAR. No hidden-API exemption, privileged or network permission, or global refresh-setting change. Android lint flags a trust manager in the base AAR: the lab does not call its network code and **must not gain network permission**.

### Standalone APK inventory

**Inspected, not rebuilt:** standalone reference `2c80c23`, package `org.sketchfield.probe.booxlab`, APK SHA-256 `89a326d3e426aaf19048ec3b2ce04bbdb2fb830f25f6114ec3a75070e98ba657`. Rehashed the cached runtime AARs/JARs and BOOX `.module` files against the pins above.

- **Code.** All 1,358 class names in the six AARs' `classes.jar` files occur as *definitions* in the APK's three DEX files. The DEX also defines classes from EventBus 3.0.0, RxAndroid 2.1.0, RxJava 2.2.0, [fastjson2 2.0.48.android8](https://repo.maven.apache.org/maven2/com/alibaba/fastjson2/fastjson2/2.0.48.android8/fastjson2-2.0.48.android8.pom), Kotlin stdlib 2.1.10 and JetBrains annotations 13.0 (POMs: Apache-2.0), plus [Reactive Streams 1.0.2](https://repo.maven.apache.org/maven2/org/reactivestreams/reactive-streams/1.0.2/reactive-streams-1.0.2.pom) (CC0). Versions identify inputs; a name match in merged DEX does not identify the original JAR bytes or prove the app calls the code.
- **Resources.** Penbrush's `res/drawable/pencil.png` has different PNG bytes but identical decoded 256 × 256 RGBA pixels in the APK. “No copyright, use freely” is the AAR image's *color profile* notice, not an artwork license; the APK PNG omits that profile. Pen's `res/layout/activity_test_scribble.xml` is compiled; base's localized strings are in `resources.arsc`. No fonts or `assets/` directory.
- **Native code.** Both native files are byte-for-byte copies from `jni/arm64-v8a/` in `onyxsdk-pen:1.5.9`. There is no other ABI or `libneo_pen.so`. The reader requires the shared runtime (`DT_NEEDED`). The ELF notes identify build targets, not supported firmware.

| APK member under `lib/arm64-v8a/` | SHA-256 (uncompressed member) | Android ELF note (API / NDK) |
| --- | --- | --- |
| `libonyx_pen_touch_reader.so` | `1ebe5fd6a3696478a0ae3633c7dc1c54b0a2a5bb51448751177adb904b5c7f67` | 24 / r27d |
| `libc++_shared.so` | `f4e1e97c1943e60311e47e8b024d78f5b3b7229b3ccc65feb33af83d6025a670` | 21 / r27-beta1 |

The runtime's ELF note alone would misidentify it: `llvm-strip --strip-unneeded` on `sysroot/usr/lib/aarch64-linux-android/libc++_shared.so` from Google's [NDK r27d Linux archive](https://github.com/android/ndk/releases/tag/r27d) gives the **exact APK runtime hash**. Use that release's `NOTICE.toolchain` and the [libc++ license](https://android.googlesource.com/toolchain/llvm-project/+/d8003a456d14a3deb8054cdaa529ffbf02d9b262/libcxx/LICENSE.TXT) (Apache-2.0 with LLVM exceptions and additional notices), not the pen POM, to identify the runtime notices.

**Generic check:** the editor test drive (`b62257b`, APK SHA-256 `874e8f56871b5b8f452558ae013d18da437aa6f4534dcd9bfb379c2be00b8157`) contained no `com.onyx` DEX definitions and no native libraries. Keep the public pen sequence in the optional BOOX adapter, not the portable editor.

**Before sharing B:** no named LICENSE or NOTICE file in the APK or the six AARs. The APK's only `META-INF` entry is build metadata; the [wrapper notices](../third_party/gradle/) cover Gradle, not the APK. Where [BSD-3](https://opensource.org/license/bsd-3-clause) applies, supply the holder's copyright, conditions and disclaimer with the distribution. Also supply the applicable [Apache license and upstream notices](https://www.apache.org/licenses/LICENSE-2.0) for the material actually shipped.

**Owner question:** Do the vendor's BSD-3 declarations cover evaluation and binary redistribution of these exact SDK classes, arm64 reader and resources (including the pencil image) *inside an independently signed APK*? Which copyright notices or exclusions apply, and which Note Air 3 C Android 12 firmware builds support this reader and raw renderer? Keep B local pending that decision.

## What remains unverified

Use the [physical validation protocol](validation.md) and [matched-speed trail scoring](latency.md). Score the gap **while moving** at comparable nib speed, separately from first contact. Inspect fast recontact and lift at 1× and zoomed: no gap, flash, double line, width/position jump or dropped dot; pan away and back to force vector replay. Also check toolbar edges, pen plus palm, navigation and repeated interruption/recovery. A failed wraparound post, missing reader event or old-epoch callback is not a fast result. Use `reference` to compare without the original holder's immediate rearm; do not attribute the prior blank to rearm, stacking or input routing without evidence. Do not build the sketchbook on B until the hardware gates pass.
