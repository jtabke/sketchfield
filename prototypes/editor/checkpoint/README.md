# One synthetic sketch, one local checkpoint

The [temporary editor](../README.md) and these host tests use the same [file implementation](shared/PrototypeCheckpoint.kt) and [session](shared/EditorSession.kt). Each sheet has one fixed app-private directory; each host test uses a temporary directory. The [experimental backup](../backup/README.md) uses the same draft-0 records and publishes a restore only to a separate, empty slot. This is a Phase 0 reliability experiment, not a file type for real notes or portable interchange v1.

Repeat the host recovery checks from the repository root in the [pinned environment](../../../CONTRIBUTING.md). No device or workload benchmark is needed:

```sh
./scripts/lab-build --offline :core:test --tests '*CheckpointCrashTest' --tests '*CheckpointFailureTest' \
  --tests '*CheckpointRoundTripTest' --tests '*EditorSessionTest' --rerun
grep 'CHECKPOINT ' core/build/test-results/test/TEST-org.sketchfield.prototype.checkpoint.CheckpointCrashTest.xml
```

The document increments its revision for each completed add, nonempty erase, Undo or Redo. A capture copies only the ordered references to immutable strokes. The file contains the revision, next ID (including erased/undone IDs), ordered IDs and original double coordinates, time and unclamped pressure. Draft tag 0 identifies both these records and the current BasicPen replay rule. Reopen rebuilds ink bounds and starts with empty **session history**; the effects of Undo/Redo do survive.

**Why a snapshot?** One local file and one same-directory atomic move suffice to test whole-revision publication without a DB schema, transaction log or new dependency. A save takes the last observed base revision and an immutable capture. The writer validates the current file under a separate lock, streams the capture to a unique stage, closes it, checks its byte count and CRC against the encoded bytes, and atomically replaces the file. Only a successful return acknowledges that revision. A stale base, unsupported atomic move or I/O error is a failure, not “saved”; there is no delete-then-rename fallback. Readers open only `sheet.sf-checkpoint`. An abandoned stage is not promoted or swept on reopen.

The session thread owns the mutable document. Recovery transfers it from the worker once; a failed read never installs a blank sheet. The active Activity holds a revocable attachment, not the writer. A completed edit posts one capture for **after** input returns. While a write is active, later edits only change the live document: its current revision stands for the one pending request. On receipt, the session schedules another capture only if the current revision still needs saving. This handoff shares the immutable samples; there is no FIFO of snapshots or timer. Failure stops automatic writes until Retry; the last receipt and live edits stay separate.

The [session check](EditorSessionTest.kt) parks revision 1 before rename, accepts a burst through revision 70 including erase, Undo and Redo, and sees just two saves: 1 then 70. Reopen checks every ID and sample and the next allocated ID. Other cases cover a failed write and deliberate retry, blocked reads, no-op gestures and a late receipt after a newer attachment edits.

## What survived

The [seeded histories](RecoveryHistory.kt) each start with three saved dots. Four trials × 128 randomized actions give **443 completed edits and 69 canceled erases**. A separate history of ordered strokes predicts each add, erase, Undo, Redo and new branch, including the next ID. Every four actions, if dirty, the test advances the session's deferred capture, write and receipt. Across the trials, 16 writes throw after a real 53-byte prefix (simulated low space); 16 silently write short. Each failure leaves the previous file byte-for-byte intact and the receipt unchanged. After further actions, 32 deliberate retries save the latest state. Retry and the fixed setup, child and resume edits are not counted in the 512 actions.

At the end of each history the [kill check](CheckpointCrashTest.kt) starts one child JVM. It adds a line and erases two of the original dots in one sweep. The parent waits for a signal at the specified fence, reads the published file, force-kills the writer, reopens, adds another dot and saves again. The checks compare whole revisions, IDs in painter order, original coordinates, times and pressures, and the next ID. The four kills per run are separate from the 32 injected failures. Rerun the command above for the same seed, action step and fence.

| Seed | Kill fence | Last acknowledgement | Recovered revision |
| ---: | --- | ---: | ---: |
| 31 | Only 53 bytes of the stage written | 109 | 109 |
| 32 | Complete, verified stage; rename not yet called | 120 | 120 |
| 33 | Rename returned; save has not returned | 117 | 119 |
| 34 | Caller received successful save return | 111 | 111 |

A successful rename is the publication boundary. Death between rename and acknowledgement can leave recovery **ahead** of the caller’s last receipt, not behind it. Before rename, even a complete orphan stage cannot displace the prior file. This is process death on a local filesystem with atomic replacement, **not** loss of power or storage hardware. The fixture does not fsync the file or directory.

The [fault check](CheckpointFailureTest.kt) injects an IOException after a partial write, silently shortens a write, and removes its own closed stage to make the **real move** fail. The prior bytes and acknowledgement stay unchanged; retrying the same capture succeeds. It also attempts stale saves and tries both read and save over files with unsupported tags, truncation, bad checksums or invalid records. No case resets the file to an empty sheet. These are deterministic failures, not a full-disk or 100-random-kill trial.

## Cost of a full replacement

To repeat only the cost check, select `--tests '*CheckpointWorkloadTest'` instead. Its test-result XML contains the `CHECKPOINT host` measurements.

Historical host results recorded in `9e922e0`: one run per [W1/W2 fixture](../../../tests/fixtures/kotlin/org/sketchfield/fixtures/ReplayScene.kt), in the pinned Linux x86-64 OpenJDK 21.0.6 worker on a Ryzen 9 7900X, using the container’s temp directory. Setup verifies the fixture hash, writes a full checkpoint, then undoes and redoes the last add. The timed replacement includes validation and decoding of the existing file, streaming the identical ink at the new revision, stage close and read-back, atomic move and lock release. Reopen reads that file immediately and rebuilds the real document and bounds. The elapsed clocks exclude fixture generation, capturing stroke references and post-read equality checks.

| Scene (64 samples/stroke) | Checkpoint bytes | Replace to return (ms) | Reopen (ms) |
| --- | ---: | ---: | ---: |
| W1 · 1,000 strokes | 1,804,032 | 21.769 | 7.725 |
| W2 · 10,000 strokes | 18,040,032 | 130.186 | 66.300 |

These are single **host** observations, not percentiles, cold starts, Android I/O measurements or lift-to-saved budgets. A save processes the whole document even for one new dot. Consider incremental transactions if measured replacement work is too large at the intended edit rate.

The limits (20,000 strokes, 1,000,000 total samples), draft tag, record validation and CRC are experiment fences, not product limits or authentication. There is no migration, randomized Android kill trial, actual low-space run or power-loss evidence. Keep real sketches out until the [reliability gate](../../../docs/validation.md#proposed-gates) is met.

## Android lift to Saved and cold reopen

**On this emulator, W2 save acknowledgement improved from 1,395 to 361 ms p95, still above 250 ms.** W1 also missed. Cold W2 reopen to an accepted nib mark took 732 ms p95 after the change, below 2 s. Neither result establishes a BOOX gate.

The [instrumentation](../src/androidTest/java/org/sketchfield/prototype/editor/CheckpointCost.kt) runs the displayed editor with its normal session, deferred UI capture, ordered writer and toolbar, in test-only private storage. The [seed 31 fixtures and hashes](../README.md#measure-finalized-replay) are unchanged: 1,000 / 10,000 strokes × 64 samples, 1,804,032 / 18,040,032 bytes. At the origin, the 720 × 1019 sheet shows the same 100 fixture strokes. Android delivers a nib DOWN/UP at (320, 360) in blank space. That adds one two-sample dot; an acknowledged Undo restores the original 100 strokes in the viewport before the next trial. Its frame need not have committed yet. No accumulating dots or overlapping writes in the timed workload.

**Clocks:** lift starts just before injecting UP. It ends when the toolbar sets **Saved** with the session acknowledging that dot's revision, *after* the file move and writer return. A second endpoint waits for Android's frame-commit callback for a draw with that label, not panel visibility. Main-queue markers on either side of UP's posted capture bound the cost of copying stroke references and handing them to the writer. All elapsed times use `elapsedRealtimeNanos`; UI CPU uses `threadCpuTimeNanos`. Five unscored warm-ups and 20 scored lifts **per size per revision**; nearest-rank p50 / p95 in ms:

| Interval | W1 baseline | W1 batched | W2 baseline | W2 batched |
| --- | ---: | ---: | ---: | ---: |
| UP dispatch in the window (elapsed) | 0.485 / 0.646 | 0.464 / 0.556 | 0.455 / 0.545 | 0.472 / 0.628 |
| UP return → deferred capture bracket starts | 138.2 / 144.2 | 139.6 / 147.2 | 141.1 / 144.3 | 138.3 / 143.0 |
| Capture + handoff bracket (elapsed) | 0.054 / 0.074 | 0.056 / 0.117 | 0.067 / 0.080 | 0.070 / 0.085 |
| Writer: lock, validate old file, create stage¹ | 113.6 / 115.3 | 9.5 / 10.9 | 1133.0 / 1140.4 | 88.9 / 90.3 |
| Writer: write, close and verify stage¹ | 7.6 / 8.0 | 7.4 / 9.4 | 74.9 / 76.5 | 81.7 / 82.5 |
| **Lift → acknowledged Saved label** | **300.5 / 317.0** | **300.1 / 317.5** | **1370.6 / 1394.9** | **349.7 / 361.5** |
| Lift → Saved frame committed | 475.9 / 492.5 | 473.9 / 492.6 | 1537.8 / 1553.2 | 518.6 / 526.9 |

¹ A **separate** Android call to the same writer replaces equal-sized ink, 5 warm-ups + 20 observations. It uses the existing stage-open and before-move hooks; the remaining move through return was ≤1.7 ms p95. Do not add these independent percentiles. Validation of the old file, not writing the candidate, dominated W2 before the change. The decoder now requests batches of complete samples into one 8 KiB scratch buffer instead of four checksummed field reads per sample. It still validates every record, rebuilds bounds, checks the CRC and rejects trailing data. Neither the bytes nor the acknowledgement boundary changed.

**Cold means a new process.** Each of 20 W2 starts per revision force-stops **only the prototype package**, checks it has no PID, and starts instrumentation. Time starts at Android's `Process.getStartElapsedRealtime()` (ms resolution), not at Activity creation. To the first observed recovered label and focused, laid-out sheet: **1381.6 / 1418.1 ms** baseline, **343.7 / 394.0 ms** batched. To the return from the first **accepted nib UP**: **1387.1 / 1422.4 ms** baseline, **713.5 / 731.9 ms** batched. This includes instrumentation startup and event delivery, not host adb launch or a reboot/cache flush. After every cold clock stops, the check waits for that revision's receipt, rereads it, and verifies the full ordered fixture digest and the new dot.

**Dispatch follow-up:** after batching, W2's UP and capture bracket cost **0.447 / 0.605** and **0.066 / 0.076 ms of main-thread CPU**. Waiting for the bracket took 143.0 ms p95 elapsed but only 1.7 ms p95 main CPU. The [trace and matched reset-frame comparison](dispatch.md) identify a draw still in flight from the benchmark's Undo. They distinguish that wait from worker time and receipt dispatch; no editor scheduling or storage change followed. The checkpoint makes no storage calls in UP by inspection; this is not a syscall trace, a rapid-writing trial, a random kill trial or power-loss evidence.

### Repeat on a disposable AVD

Same debug test APK for both runs (SHA-256 `8c4c08a1962e205c4c98b2db4a426d9cdc4a8b09d9c69f40a802881f26a40332`). Baseline `27c2ae6`, editor unchanged from `b15182e`: app `7f19fda351650ae25e9b3658f534f042651974e936fbd13005776fec28d6bcb5`. Batched `5902558`: app `172c98bdcc68fefa84d3a32c88540b427aa0b64e183d1219b18210f84cbec18f`. Same offline KVM AVD, official API 31 default x86_64 r3 (`SE1A.220826.006.A1/10064458`), Emulator 37.3.10, SwiftShader, 2 guest cores / 2048 MiB, 720 × 1280 at 240 dpi, Ryzen 9 7900X host.

From the repo root, at the revision being measured:

```sh
./scripts/lab-build --offline :core:test :prototypes:editor:lintDebug :prototypes:editor:assembleDebug \
  :prototypes:editor:assembleDebugAndroidTest
# With adb inside the environment that owns the named, unlocked emulator:
timeout 6m prototypes/editor/check-emulator "${SERIAL:?}" "${AVD_NAME:?}" checkpoint-cost
```

<details><summary>Exact offline AVD setup for the cached Linux lab image (no host adb or existing AVD)</summary>

After building above, this launches the same profile and runs only the opt-in cost check. It requires an already cached image and usable KVM; it does not install an SDK or fetch an image.

```bash
(
set -eu
image=sha256:e4bd9fca37a38223e023b92bdd3fe8ba6bc0e736e1d8bc31d566d5cdd219ace0
avd=sf-checkpoint-cost-$$
cid=$(docker run --pull=never -d --rm --name "$avd" --network none --userns=host \
  --user "$(id -u):$(id -g)" --device /dev/kvm --cap-drop=ALL --security-opt no-new-privileges --shm-size=512m \
  -e HOME=/tmp/sf-home -e ANDROID_USER_HOME=/tmp/sf-home/.android -e ANDROID_AVD_HOME=/tmp/sf-home/avd \
  -e AVD_NAME="$avd" -v "$PWD:/work:ro" -w /work "$image" bash -euc '
    mkdir -p "$ANDROID_USER_HOME" "$ANDROID_AVD_HOME"
    echo no | avdmanager create avd -n "$AVD_NAME" -k "system-images;android-31;default;x86_64" -d pixel_2
    adb start-server
    exec emulator -avd "$AVD_NAME" -port 5554 -accel on -cores 2 -memory 2048 -partition-size 1536 \
      -skin 720x1280 -gpu swiftshader_indirect -no-window -no-audio -no-boot-anim -no-snapshot -no-metrics')
trap 'docker stop "$cid" >/dev/null' EXIT
docker exec "$cid" timeout 90 bash -c \
  'until [[ $(adb -s emulator-5554 shell getprop sys.boot_completed 2>/dev/null | tr -d "\r") == 1 ]]; do sleep 1; done'
docker exec "$cid" bash -euc '
  d=(adb -s emulator-5554)
  [[ $("${d[@]}" emu avd name | tr -d "\r" | head -1) == "$AVD_NAME" ]]
  "${d[@]}" shell wm density 240
  "${d[@]}" shell input keyevent KEYCODE_WAKEUP
  "${d[@]}" shell wm dismiss-keyguard
  timeout 6m prototypes/editor/check-emulator emulator-5554 "$AVD_NAME" checkpoint-cost'
)
```
</details>
