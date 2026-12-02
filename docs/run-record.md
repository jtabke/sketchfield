# Hardware run record — template (no results yet)

Copy this file to `captures/<run-id>/record.md`. Keep raw videos, identities and logs out of version control. Share a sanitized summary and artifact checksums only with permission. Use **not run**, **unscorable** or **unsupported**, not zero, for missing data.

- Run ID / date / operator:
- Source revision + local changes / APK SHA-256 / build type:
- Device model / Android API and build fingerprint / BOOX firmware / Notes version:
- Stylus, nib, buttons, orientation / active drawable bounds / resolution and density:
- Path N, A, raw-off, B or C / SDK artifact version + hash if applicable:
- Per-app optimization, BSR/refresh preset, color/contrast, front light, battery and thermal state:
- Workload / seed, generator and fixture hash / camera path, zoom and visible count:
- Camera model, actual fps, exposure, px/mm, lighting / run order, warmups, exclusions:
- App-clock capture JSON path(s) and matching workload/preset (see [capture and report](latency.md)); optical CSV/video ID(s), kept separate:
- Hypothesis, target gate and **one variable changed**:

Examples from the Linux host (set `SERIAL` first, start the probe and run the trial):

```sh
git rev-parse HEAD
git status --short
sha256sum probe/build/outputs/apk/debug/probe-debug.apk
adb -s "$SERIAL" shell getprop ro.build.fingerprint
adb -s "$SERIAL" shell getprop ro.build.version.sdk
adb -s "$SERIAL" shell wm size
adb -s "$SERIAL" shell wm density
adb -s "$SERIAL" shell dumpsys meminfo org.sketchfield.probe
adb -s "$SERIAL" logcat -d --pid="$(adb -s "$SERIAL" shell pidof -s org.sketchfield.probe | tr -d '\r')" -s SketchfieldProbe:I
```

Raw contact-scoring CSV header: `run_id,session,path,preset,trial,contact_frame,first_mark_frame,fps,occluded,note`. Use the [moving-tip CSV and speed band](latency.md#score-the-trail-behind-a-moving-nib) for continuous writing, not contact timestamps. Keep handoff and navigation observations separate. Keep raw frames, not just percentiles. Score this contact CSV or the [general action CSV](latency.md#score-the-physical-action-separately) with `python3 scripts/latency.py optical captures/video.csv` (`occluded` is 0 or 1).

| Metric / units | Workload and n (rejected n) | p50 | p95 | Worst / failures | Reference run | Pass / fail / not run |
| --- | --- | --- | --- | --- | --- | --- |
| Contact to first visible mark, ms | | | | | | |
| Moving-tip lag, ms | | | | | | |
| Live → final centerline shift, mm / blank frames / duplicates | | | | | | |
| Pan first response / settled image, ms | | | | | | |
| Residual contrast fraction; full flashes while writing | | | | | | |
| CPU query + draw, ms / process PSS, MiB | | | | | | |
| Unintended palm gestures / cancellation and resume failures | | | | | | |

**Observed:** What did the panel, trace, model and user actually do? Include anomalies and clock/quantization limits.

**Interpretation:** Which mechanism might explain it? What other mechanism fits? Which next observation would distinguish them?

**Decision:** Adopt / reject / retest, for precisely which firmware and configuration? List unresolved gates and sanitized evidence IDs.
