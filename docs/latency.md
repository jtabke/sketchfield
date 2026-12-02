# Action latency: a development loop

Use two measurements. The **app recorder** follows an accepted input to the end of the canvas draw on Android. It is cheap enough for frequent before/after tests. **Optical scoring** follows a physical action to a visible change on the actual panel. It is the test of pen feel. Do not add or subtract timestamps from these two clocks.

## Record → change one thing → compare

Requires Python 3.9+ (standard library), host `adb`, and the updated [debug probe running in the foreground](../README.md#try-the-control-on-a-tablet). No overlay, extra toolbar, network permission or continuous redraw. The host does not install an APK, clear a sketch, change refresh settings or inject gestures.

1. Pick a repeatable task: e.g. 40 dots on an empty sheet, one straight pen stroke at a set speed, or a two-finger pan across a fixed sketch. Record the actual per-app refresh preset. Warm up first; bring both trials back to the same starting scene, zoom and orientation. For an empty sheet, leave the **disposable probe** with Back, reopen it and wait for it to settle. Do not reset a real document. Lift all pointers before starting.
2. Start a capture. When the host says **Recording**, perform the task. Lift and allow the last redraw to finish, then press Enter on the host. Or use `--seconds 15` for a timed run.

   ```sh
   export SERIAL='identifier-from-adb-devices'
   export PRESET='actual BOOX app refresh preset'
   python3 scripts/latency.py capture captures/before.json --serial "$SERIAL" --workload W0-40-dots --preset "$PRESET"
   ```

3. Repeat the baseline to learn its normal variation. Change **one** thing. Repeat the same task with the candidate build, writing to a new file. Never overwrite raw evidence.

   ```sh
   python3 scripts/latency.py capture captures/after.json --serial "$SERIAL" --workload W0-40-dots --preset "$PRESET"
   python3 scripts/latency.py report captures/before.json captures/after.json
   ```

4. Examine each action's number of events and linked draws, p50, p95, worst and the p95 change (candidate minus baseline). If p95 moves, inspect the individual stages and a Perfetto trace (`SF.draw`, input delivery, UI/RenderThread scheduling). Repeat the trial before crediting the change. Confirm any apparent win on video; also check for dropped dots, handoff jumps and ghosting.

The JSON contains raw timing rows, the installed APK's SHA-256, device model and Android build fingerprint, workload/preset labels and initial canvas dimensions, zoom and stroke/sample counts. No coordinates, pressure, sketch contents or device serial. Keep results in ignored `captures/`. Record the source revision, starting viewport, nib, lighting, thermal state and BOOX settings in the [run record](run-record.md): equal counts do **not** prove identical scenes or refresh modes.

## Reading an app sample

| Stage | Start → end (milliseconds of device uptime) |
| --- | --- |
| Event age | Current Android `MotionEvent.eventTime` → entry to the View's event handler. Not physical nib contact, and not the age of the oldest batched sample. |
| Handler | Handler entry → accepted update ready to invalidate the View. Includes the input/geometry work done so far. |
| Wait | Ready to invalidate → start of the next `onDraw` that includes the updated scene. Includes scheduling and coalescing. |
| Draw | Start → end of app canvas drawing, before recorder bookkeeping. Wall time, **not** GPU execution, frame presentation or E Ink refresh. |
| Total | Event time → draw end, calculated **per event** before taking percentiles. Do not sum stage p95s. |

Rows are `pen_down`, `pen_move` (one per accepted current event, not per historical point), `pen_up` (commit to the in-memory sketch, not a durable save), and `nav_update` (one applied two-finger camera update). Pan and pinch can happen together: use separate labeled workloads to compare them. Several updates can share a draw ID. This measures time to the **next drawn state**; it does not claim each intermediate position appeared on the screen. Draw-stage stats use each linked draw once per action. All clocks use millisecond uptime; a zero interval can mean “less than one clock tick.”

Recording is off by default. A targeted `dumpsys activity` request on the debug APK starts a session without redrawing the UI. It preallocates space for 4,096 accepted events; no per-event measurement logs or disk writes. Stop detaches the recorder **before** formatting rows. At capacity it counts dropped events instead of overwriting the beginning. Frame ID 0 means pending at stop; −1 means canceled before draw. Neither is a zero-latency success. Canceled strokes are counted even if their preview had already been drawn. Stopping mid-gesture or pausing/recreating the activity invalidates the session. On interruption, return to the probe and repeat. A new start replaces an abandoned session, not the sketch.

For a single run, use `report FILE`. For a matched comparison, the contexts, scored action types and numbers of completed pen contacts must match, with no overflow, cancellations or unfinished samples. Move-event counts can differ because Android batches points. Always compare the accepted contacts against the number actually attempted: two runs that both lost the same number of dots can still match. Once repeat baseline trials justify a tolerance, an **optional** check exits nonzero if a software p95 regresses by more than that many ms, or if either run has fewer than 40 linked draws for an action:

```sh
# Example tolerance, not a product budget.
python3 scripts/latency.py report captures/before.json captures/after.json --max-regression-ms 5
```

## Score the physical action separately

Film both the physical input and response at a known frame rate (prefer ≥240 fps). Use the [bench procedure](validation.md#bench-procedure) for contact, visibility thresholds, trial order and unscorable frames. Mark the frames manually in a CSV:

```csv
run_id,session,path,preset,trial,action,input_frame,visible_frame,fps,occluded
```

Use one defined action per trial: `pen_down` = contact → first mark; `pan_start` = first two-finger movement → first visible translation; `pan_settle` = fingers up → crisp settled drawing. Use a new label for a different endpoint. Set `occluded=1` for an unscorable trial; use `occluded=0` and an empty visible frame for an observed input with **no response** during the declared observation window. The older contact-only CSV in the run template also works.

```sh
python3 scripts/latency.py optical captures/video.csv
```

The tool reports scored/occluded/no-response counts, p50/p95/max by run, session, path, preset, action and fps. At 240 fps one frame is about 4.17 ms. The [native-relative pen latency budget](validation.md#proposed-gates) applies to these optical results, **never** the app-clock report. No emulator result is a panel result.

### Score the trail behind a moving nib

A first dot can arrive promptly while a line still trails the nib during writing. To estimate that **moving-tip lag**, use one observation per straight, steady-speed stroke from the same calibrated video. Before scoring, pick a speed band and a position along the stroke, common to Notes, A, raw-off and raw-on. Do not sample corners, startup or deceleration. Keep the source frames and calibration with the private run record.

```csv
run_id,session,path,preset,trial,fps,occluded,start_frame,end_frame,travel_mm,gap_mm
```

Measure **nib travel** along the sheet between the two frames. In the end frame, measure the **gap** from the furthest visible ink back to the nib along the same line, in millimetres. Use frames in which the nib was moving steadily over at least the length of the gap. If the nib or endpoint is obscured, use `occluded=1`; leave unavailable measurements blank. If the nib and sheet are visible but there is no trail, use `occluded=0`, fill in the speed measurements and leave `gap_mm` blank. A measured gap of `0` means the ink reached the nib. An overshooting or displaced track is a defect to note separately, not a zero gap.

```sh
# Example speed band, not a device budget.
python3 scripts/latency.py trail captures/trail.csv --speed-mm-s 90 110
```

Tip speed is `travel_mm × fps / (end_frame − start_frame)`; estimated lag is `1000 × gap_mm / speed` in ms. For example, 5 mm in 12 frames at 240 fps is 100 mm/s; a 1.5 mm gap would estimate 15 ms. These are invented numbers. The report separates paths, sessions, presets and frame rates. It reports occlusions, out-of-band strokes and in-band strokes with no trail rather than treating them as fast responses. Check the actual speeds and counts *before* comparing percentiles. This is an estimate at matched speed, not a first-contact measurement or a hardware pass/fail decision.

## What has been verified

Two end-to-end runs on a local Android 12 (API 31) emulator exercised injected stylus taps, strokes and two-pointer camera updates. All four action types were exported and the matched-run comparison completed; pausing a capture caused it to be rejected as intended. This verifies the recorder and adb workflow, **not** a panel result.

The first Note Air 3 C control run started blank at 1× in the **Speed** preset. All 40 dots produced a down and an up, with no canceled strokes or recorder drops. Pen-down event → end of app draw was 13 ms median and 26 ms p95; the ready-to-draw wait was 23 ms p95. These describe one software run at millisecond resolution. The writer reported a visible trail during motion. No matched-speed video, repeat-baseline variation or native-relative panel result has been measured. Raw captures stay outside Git.

## As the editor grows

Give each new action a start and a meaningful endpoint. Undo → first draw of the reverted revision belongs on the canvas. Opening a preset menu → draw of that **menu** does not. Save → durable acknowledgement belongs on the storage path. Do not invalidate an unrelated View just to end a timer. Keep the unobtrusive control and repeat a run without recording to check the measurement overhead.
