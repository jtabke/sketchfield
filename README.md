# Sketchfield

*Space to think. Freedom to draw.*

Sketchfield is a local-first, two-dimensional sketchbook for E Ink tablets. The first target is the **BOOX Note Air 3 C running Android 12**. The first decision is not which toolbar to build. It is whether a mark can appear promptly under the pen, become an editable vector, and stay in the same place when the user moves the canvas.

**Status: Phase 0 — feasibility, not a sketchbook release.** Pen-to-panel latency has not been measured.

- **Control A (default build below):** the app draws Android stylus samples with Canvas in an ordinary `View`, without the BOOX SDK.
- **[BOOX lab B (opt-in)](docs/boox-pen-lab.md):** `surface` draws Android samples on a `SurfaceView` without an SDK session. On that same surface, `raw-off` (app-drawn live ink) and `raw-on` (firmware-drawn live ink) share the BOOX SDK reader. Installed `raw-on` failed on the Note Air 3 C: no mark. A separate `--es mode reference` arm tests the Boox Draw pairing on a normal View; it is host-tested only.

Separate from A/B, the [Sketchfield editor prototype](prototypes/editor/README.md) opens to Sketchbook. New and restored named sketches use private SQLite storage; the original test sheets remain available from **More actions**. The editor uses a plain-Kotlin stroke document, whole-stroke erasing, Undo/Redo, two-finger navigation and Overview. An [optional BOOX editor lab](prototypes/editor/boox-preview.md) tests raw input on its original sheet, without Sketchbook. Neither editor build replaces the standalone A/B or passes the physical pen gate.

## Build on Linux

From the project root on x86-64 Linux with Bash and a working local Docker Engine:

```sh
./scripts/lab-build
```

This uses a digest-pinned Android SDK/JDK image and the checked-in Gradle wrapper. The first build downloads tools and dependencies. It runs JVM tests and Android lint, then builds `probe/build/outputs/apk/debug/probe-debug.apk`. No Android Studio, account, signing secret or tablet is needed for the build. See [Development](CONTRIBUTING.md) for native Linux setup, cache locations, and dependency updates.

## Try the control on a tablet

Enable USB debugging on the test tablet and authorize your Linux host. Use host `adb` from Android platform-tools:

```sh
adb devices -l
export SERIAL='replace-with-the-identifier-from-adb-devices'
adb -s "$SERIAL" install -r probe/build/outputs/apk/debug/probe-debug.apk
adb -s "$SERIAL" shell am start -n org.sketchfield.probe/.ProbeActivity
```

Draw with the **pen**; drag or pinch with **two fingers**. A finger never deposits ink. The control redraws stored pressure samples with Android Canvas; it does **not** use a vendor fast path. There is no network permission, file access permission, account, autosave or export. **Ink is temporary.** Leaving and recreating the activity (including rotation) can discard it. Do not use it for real notes.

## Measure an interaction

With the debug probe open and warmed up, set `PRESET` to the actual refresh setting. Time a repeatable action without changing the drawing UI:

```sh
python3 scripts/latency.py capture captures/baseline.json --serial "$SERIAL" --workload W0-40-dots --preset "$PRESET"
```

Draw when prompted and press Enter on the host to see the latency breakdown. The [latency guide](docs/latency.md) shows how to compare builds and score high-speed video. **Event to app draw is not pen to visible ink.**

## Where to start

| Path | Use it for |
| --- | --- |
| [Technical landscape](docs/research.md) | Product references, source and license review, rendering alternatives |
| [UI/UX clippings](docs/design/README.md) | Offline visual board: first mark, pen choice, selection and finding a detail again |
| [Architecture](docs/architecture.md) | Input ownership, live-to-final handoff, coordinates, editing, storage |
| [Hardware validation](docs/validation.md) | A/B experiments, workloads, acceptance criteria and stop conditions |
| [Run record](docs/run-record.md) | Repeating an experiment on the same firmware; raw captures stay local |
| [Roadmap and decision gates](docs/roadmap.md) | What to build next, what to defer, and what evidence would change the plan |
| [Development](CONTRIBUTING.md) | Build, test, deploy and review conventions |
| [`probe/`](probe/) | Disposable Android control and host-side invariants, not the product engine |

## Licensing

No project-wide license has been selected for original Sketchfield code. The [reuse review](docs/research.md#reuse-and-license-review) is not a grant to distribute third-party SDKs. The Gradle wrapper has its own [license and notices](third_party/gradle/); no BOOX binaries or reference-app code are vendored.
