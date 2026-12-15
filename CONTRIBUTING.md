# Developing Sketchfield

Work on the [current decision gate](docs/roadmap.md), not the entire product backlog. The lab APK is intentionally disposable. Keep device findings with enough context for another developer to reproduce them.

## Reference build: Linux x86-64

Prerequisites: Bash, Git, GNU coreutils, a working **local** Docker Engine (test with `docker info`), several GB of free disk and network access on the first build. Only USB deployment needs host platform-tools. Use the SDK and build image subject to their upstream licenses. Android Studio is optional.

```sh
./scripts/lab-build                           # measured control only: JVM tests + lint + debug APK
./scripts/lab-build :probe:testDebugUnitTest  # pass individual Gradle tasks
./scripts/lab-build --offline :probe:assembleDebug   # after warming these inputs
```

The script resolves paths relative to the repo, checks the wrapper JAR, and mounts only the checkout and a dedicated cache into the container (no USB, Docker socket or host home). Keep release keys and tokens outside both directories: `.gitignore` does not hide files from a bind mount. It runs as the invoking host user or the equivalent user in rootless Docker. Do not run it with sudo. The reference target is Linux/amd64; a different OS/architecture may need additional verified tool artifacts.

| Input | Pinned configuration |
| --- | --- |
| Build image | Cirrus Labs Android SDK, Linux/amd64 manifest digest in [`scripts/lab-build`](scripts/lab-build); Ubuntu 24.04, OpenJDK 21.0.6 |
| Android SDK in image | Command-line tools 12.0, platform 35 revision 2, build-tools 35.0.0, platform-tools 35.0.2 |
| Build plugins | Gradle 8.9, Android Gradle Plugin 8.7.2, Kotlin 2.1.10; JVM bytecode 17 |
| Probe | compileSdk 35, targetSdk 34, minSdk 29. Android 12 is the **validation device**, not the compile SDK. Sideloaded experiment, not a Play release target. |

The pins make comparisons repeatable; they are not a recommendation to use these tool versions indefinitely. See the [AGP compatibility table](https://developer.android.com/build/releases/agp-8-7-0-release-notes) and [Kotlin/Gradle compatibility](https://kotlinlang.org/docs/gradle-configure-project.html#apply-the-plugin) when moving the set together.

- **Outputs:** APK under `probe/build/outputs/apk/debug/`; unit-test report under `probe/build/reports/tests/testDebugUnitTest/`; lint report at `probe/build/reports/lint-results-debug.html`. Lint errors fail the check. Inspect warnings; tool-version and release-readiness suggestions are not performance results.
- **Cache:** `${XDG_CACHE_HOME:-$HOME/.cache}/sketchfield-lab/` holds Gradle inputs and a *debug* keystore. `./scripts/lab-build :probe:clean` removes build outputs, not the cache. Rebuilding with another keystore can produce a different APK hash and Android will refuse an in-place update over a differently signed APK. This is a repeatable toolchain, **not** a claim of bit-identical debug packages.
- **Offline:** after a successful build, Gradle can repeat those tasks with `--offline`. A new host needs the image and dependencies first. None of this is an app runtime network requirement.

### Portable regression check

From the root of a clean checkout, run the host tests with Python 3 and the Gradle tasks in the pinned build image, just as [CI](.github/workflows/check.yml) does:

```sh
python3 -m unittest discover -s scripts -p 'test_*.py' && \
  ./scripts/lab-build :probe:testDebugUnitTest :probe:lintDebug :probe:assembleDebug \
    :core:test :prototypes:editor:lintDebug :prototypes:editor:assembleDebug \
    :prototypes:editor:assembleDebugAndroidTest
```

`:core:test` runs the editor’s [checkpoint and recovery tests](prototypes/editor/checkpoint/) and [backup fixture tests](prototypes/editor/backup/PortableBackupTest.kt) on the JVM. The build packages the generic editor and its instrumentation APK; it does **not** run instrumentation. No BOOX SDK, credentials, device or emulator is required. Emulator benchmarks and BOOX trials are opt-in. CI has read-only repository permissions and does not publish or deploy.

## Native Linux / Android Studio alternative

Install JDK 21 and the official [Android SDK command-line tools](https://developer.android.com/tools/sdkmanager) or use Studio's SDK Manager. For the example below, unpack the tools so that `$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager` exists. Set `JAVA_HOME` to the JDK and use:

```sh
export ANDROID_HOME="$HOME/Android/Sdk"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$PATH"
sdkmanager --licenses   # read/accept the terms yourself
sdkmanager "platforms;android-35" "build-tools;35.0.0" "platform-tools"
./gradlew :probe:testDebugUnitTest :probe:lintDebug :probe:assembleDebug
```

Use the wrapper, not a system Gradle. Open the **root** directory in Studio. Prefer `ANDROID_HOME` over a machine-specific `local.properties`; if you use that file for Studio, keep it untracked and do not point the container build at a host-only SDK. The container is the reference if a native patch revision differs.

## Device work

1. Enable developer options and USB debugging **on the intended test device**. Connect it, unlock it, and approve the host RSA prompt. On Linux configure your distribution's Android udev rules if access is denied. Do not run adb as root.
2. Run `adb devices -l`; set `export SERIAL='the-identifier-from-that-list'`. Use the [install and launch commands](README.md#try-the-control-on-a-tablet). The package is `org.sketchfield.probe`, distinct from any future product app. An emulator is fine for a launch check; ordinary taps are deliberately not ink.
3. For measurements use the [action latency loop](docs/latency.md), [hardware protocol](docs/validation.md) and [run record](docs/run-record.md). The probe logs stroke counts and event age, not point coordinates or notes. Avoid full logcat dumps, serial numbers, user sketches and unrelated app data in reports.
4. To remove **only the disposable probe**: `adb -s "$SERIAL" uninstall org.sketchfield.probe`. An uninstall is not a fix to apply blindly to a real sketchbook with private data.

If `adb devices -l` is empty/unauthorized, stop at the host checks. Do not report input, ghosting or latency as tested. Never change device firmware or global refresh settings as part of a build.

## Change and review checklist

- Base an experiment on `main`, or on the specific local control revision it needs. Use [Conventional Commits](https://www.conventionalcommits.org/): for example, `feat(probe): add a raw-off comparison` or `fix(input): discard a canceled stroke`. Keep each commit scoped to one change and explain why it is needed. Add JVM tests for coordinate, geometry or command invariants; use device trials for panel behavior. Run the [portable regression check](#portable-regression-check) before proposing a change.
- Keep raw SDK types and renderer state out of the document core. Keep original samples; do not put predictions, touch UI state or tiles into the file format. Prefer system APIs to adding a new runtime dependency.
- Use exact dependency versions and HTTPS sources. The wrapper is from [Gradle v8.9.0](https://github.com/gradle/gradle/tree/v8.9.0); verify wrapper JAR and distribution SHA-256 against [Gradle's published checksums](https://gradle.org/release-checksums/). Its [license and notices](third_party/gradle/) apply only to that third-party material.
- [Gradle dependency verification](https://docs.gradle.org/8.9/userguide/dependency_verification.html) pins resolved artifacts and metadata in `gradle/verification-metadata.xml`. Initial hashes record inputs fetched from upstream, not a third-party security audit. For an intentional update, verify provenance and licensing first, run `./scripts/lab-build --write-verification-metadata sha256 :probe:testDebugUnitTest :probe:lintDebug :probe:assembleDebug`, review the changed coordinates and hashes against upstream, then rerun **without** that flag. Do not disable verification to get a green build.
- Never commit SDK installations, caches, keystores, tokens, user documents, raw captures or APKs. Include license and attribution requirements for any third-party material. Original Sketchfield contributions are licensed under the [Apache License, Version 2.0](LICENSE); third-party OEM SDK redistribution remains subject to upstream terms.
- For an architectural change, record the alternative, evidence, decision and retest trigger in `docs/`. For a performance claim, include the device, firmware, refresh mode, workload and measurement method; otherwise say **not measured**.
