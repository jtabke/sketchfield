# What delayed capture after pen UP on API 31?

**Undo had restored the fixture and the toolbar said Saved, but RenderThread was still drawing that reset frame.** The next dot started behind it. We reproduced the wait, not an editor capture or receipt-scheduling defect. No editor or storage code changed.

## Change only when the test sends the next DOWN

After Undo, **label** waits for the matching Saved label; **frame** also waits for that revision's frame-commit callback. Both arm the same observer. The extra wait is on the instrumentation thread, before input. Neither the dot, file validation, nor the lift → matching Saved endpoint changed.

**Untraced**, `0715631`, identical APKs and [fixtures](../README.md#measure-finalized-replay), reseeded per condition; order reversed for W2. Five warm-ups + 20 scored dots per condition and size. Nearest-rank p50 / p95 ms (`elapsedRealtimeNanos`; main CPU: `threadCpuTimeNanos`):

| Interval | W1 label | W1 frame | W2 label | W2 frame |
| --- | ---: | ---: | ---: | ---: |
| UP return → capture bracket starts | 140.0 / 142.8 | 16.4 / 17.3 | 139.2 / 142.7 | 16.5 / 17.2 |
| Main CPU during that wait | 1.50 / 2.12 | 1.43 / 1.89 | 1.53 / 2.01 | 1.56 / 2.00 |
| **Lift → acknowledged Saved** | **300.3 / 317.0** | **183.3 / 183.7** | **384.6 / 393.0** | **234.7 / 245.8** |
| Lift → Saved frame callback | 471.7 / 490.5 | 355.7 / 361.8 | 553.1 / 556.4 | 403.1 / 411.0 |

UP and capture cost ≤0.76 and ≤0.08 ms p95 main CPU across the pair. Without even arming the reset callback, label cadence still missed 250 ms (W1 316.7 / 317.2; W2 384.8 / 393.0, same 5 + 20). Frame-settled dots met that budget here, **not a speedup or a pass for rapid pen input**. The original APKs on this AVD gave W2 353.0 / 360.7 with the same long pre-capture wait; the reset does not explain every difference between runs.

## Follow one warmed dot, not a percentile

Short Android `atrace` captures, one warmed lift examined per size per condition. Temporary `Trace` sections marked the real Handler post and runnable on each side of the worker, sheet draw, `save` and its `atMove` fences, test injector, window, label and frame callbacks. Example **label** starts, ms from entering `sendPointerSync(UP)`:

| Event | W1 | W2 |
| --- | ---: | ---: |
| Post capture / wrapped window UP returns | 0.22 / 0.85 | 0.27 / 0.81 |
| Dispatch capture / writer begins save | 140.77 / 140.86 | 139.06 / 139.29 |
| Atomic move, before → after (file publication) | 163.71 → 163.95 | 352.02 → 353.55 |
| File save returns / receipt post begins | 163.98 / 163.99 | 353.60 / 353.61 |
| Dispatch receipt / toolbar sets Saved | 316.61 / 316.85 | 353.64 / 353.89 |
| Saved `queueBuffer` returns / frame callback delivered | 492.37 / 492.48 | 521.07 / 521.19 |

- **Before capture:** Android ran a traversal before dispatching the posted capture. Measure + layout took <0.5 ms per size; recording the sheet took 0.47 / 0.61 ms. Main then switched out *sleeping* inside `draw` for 123.5 / 121.5 ms. RenderThread was in `DrawFrames` for Undo's Saved traversal, including emulator GL encoding and swap. As it synced the new frame it woke main, which ran within 0.02 ms. This wasn't a FIFO of app jobs or main being denied a CPU. When the reset frame had queued before DOWN, traced UP return → actual capture was 15.8 / 16.9 ms instead.
- **After capture:** validate/write/verify/replace took 23.1 / 214.3 ms elapsed, 22.4 / 180.8 ms on worker CPU (`sched_switch`). W1 published about 153 ms before main finished intervening traversals and dispatched its receipt. W2 finished writing *after* that congestion; its receipt ran 0.04 ms after posting began.
- **Test work:** UP injection took ~16 ms on the injector thread, but window dispatch started within 0.24 ms. The two test posts bracket the actual capture; the watcher timestamps the label on main. The dot's frame callback is registered at pre-draw **after** Saved. No `waitForIdleSync`, pixel captures or adb round trips in the lift clock. Injection sets the cadence; neither guest scheduling nor a queued buffer measures host GPU time or physical visibility.

## Repeat

Use the [offline API 31 AVD and build instructions](README.md#repeat-on-a-disposable-avd). Here `hw.lcd.density=240` in the private AVD config before boot replaced the `wm density` override: 720 × 1280, sheet 720 × 1100 (previously 720 × 1019), same 100 home strokes. App/test APK SHA-256: `1e647c6d15091076acb083535896b92b9821e866d1de75fb1e9708ca5969b665` / `5b34a3a91f0d6471886c72343a9b7334d12fbd7453814ac29893583ebf128785`.

```sh
timeout 4m prototypes/editor/check-emulator "${SERIAL:?}" "${AVD_NAME:?}" checkpoint-dispatch
# With the linked Docker setup, during a separate warm repeat, redirect on the host:
mkdir -p captures
docker exec "$cid" adb -s emulator-5554 shell atrace -b 16384 -t 2 -a org.sketchfield.prototype.editor \
  gfx view input am wm sched > captures/dispatch.atrace
```

This reproduces the system slices without the temporary app probes. Match `Choreographer#doFrame` to `DrawFrames` by frame ID. The cost check rereads the ordered fixture digest and final two-sample dot, then checks the Undo receipt (1050 / 10050). The existing kill, short-write, Retry, Android reopen and pen/eraser checks passed; separate W2 process start → accepted UP was 713.6 / 737.9 ms over 20 starts. No BOOX or rapid-next-stroke latency was measured.
