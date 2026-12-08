# One synthetic sketch, one local checkpoint

The [temporary editor](../README.md) and these host tests use the same [file implementation](shared/PrototypeCheckpoint.kt) and [session](shared/EditorSession.kt). Each sheet has one fixed app-private directory; each host test uses a temporary directory. The [experimental backup](../backup/README.md) uses the same draft-0 records and publishes a restore only to a separate, empty slot. This is a Phase 0 reliability experiment, not a file type for real notes or portable interchange v1.

Repeat the host recovery checks from the repository root in the [pinned environment](../../../CONTRIBUTING.md). No device or workload benchmark is needed:

```sh
./scripts/lab-build --offline :core:test --tests '*CheckpointCrashTest' --tests '*CheckpointFailureTest' \
  --tests '*CheckpointRoundTripTest' --tests '*EditorSessionTest' --tests '*CheckpointStrokeFenceTest' --rerun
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

## Writing through autosave and a full filesystem (host)

**All 100 new marks survived a W2 writing burst; one Undo removed only the last mark.** The opt-in [writing check](CheckpointWritingTest.kt) starts from the Saved seed-31 sketch (10,000 strokes × 64 samples). It sends alternating dots and three-point lines to the editor's real `RawContact`, with synthetic SDK coordinates, timestamps and pressures. At END it connects the nib samples to `Attachment.edit { it.addStroke(samples) }` as the sheet does. The input thread dispatches available session posts between contacts without waiting for a receipt. Recovery and replacement use the real checkpoint on a different thread.

- **Deliberately stalled:** after the first lift, the worker waited before rename. All 99 further lifts committed while it waited. No further worker job or capture was queued. On release, revision **10001** reopened with just the first new dot. Delivering that receipt left the live revision **10100 Unsaved**. One more capture and write sufficed; only delivery of the matching receipt made it **Saved**.
- **Unstalled:** without holding the worker or pacing the input, 99/100 lifts overlapped the writer call in the observed run. The writer again saved 10001 and 10100. Two writes are an observation here, **not** a bound on writes for a slower input stream. The check enforces at most one submitted job awaiting its receipt, not a FIFO of snapshots.

After each burst the test reopens the file, checks the original fixture digest and compares all new IDs in painter order, coordinates, times and pressures with the offered contacts. The complete file's SHA-256 is `912195e808aa2532f69a42ae24f3e62fbf8e54c57f98ff8a4653ba75193a36f1`. Undo in the live session saved revision 10101 with the first 99 marks, next ID 10101, and SHA-256 `682a76c9bca858c9e7a051ac22acf99449a86904f5a0b163c5d2ac0ac539e19f`. This checks input, coalescing and receipts on the host JVM, not Android event/Handler delivery, the toolbar, native reader, physical writing latency or pigment response. No MOVE clocks or speed threshold.

**Actual ENOSPC:** on a fresh, private 4 MiB Docker `/dev/shm`, W1's Saved file was 1,804,032 bytes long. Reserving a fixed 1 MiB left 1,339,392 bytes free. The unmodified writer failed to replace the file after the next dot: `java.io.IOException: No space left on device`. The prior bytes reopened unchanged and the receipt stayed at 1000. The session stayed **Save failed** while accepting a further line. Deleting only the test reservation and selecting Retry saved both marks at revision 1002. There was no abandoned stage in this fresh slot, and the failed writer removed its own stage. Stages left by a killed process could reduce headroom; no sweep was needed or tested. This is a Linux tmpfs result, not Android flash or power-loss evidence.

<details><summary>Repeat only these three checks in the cached, pinned Linux build environment</summary>

From the committed revision at the repo root. Use a **new container with private IPC** as below, not a host or shared mount. The test has no configurable filler path; it checks for Docker and a completely empty `shm` tmpfs of exactly 4 MiB before creating its directory. The source archive keeps prior build and audit outputs out of the run. No device, installation or downloads.

```bash
(
set -euo pipefail
image=ghcr.io/cirruslabs/android-sdk@sha256:54e4ef10f19c211052851736dfb783ee26935a089b06bb1f9019a311cdc38af0
cache=${XDG_CACHE_HOME:-$HOME/.cache}/sketchfield-lab
git archive HEAD | docker run --rm -i --pull=never --platform linux/amd64 --network none \
  --ipc=private --shm-size=4m --userns=host --user "$(id -u):$(id -g)" --cap-drop=ALL --security-opt=no-new-privileges \
  --mount "type=bind,src=$cache,dst=/cache" -e HOME=/cache -e JAVA_TOOL_OPTIONS=-Duser.home=/cache \
  -e GRADLE_USER_HOME=/cache/gradle -e ANDROID_USER_HOME=/cache/android -e LC_ALL=C \
  -e SKETCHFIELD_W2_BURST=1 -e SKETCHFIELD_PRIVATE_4M_SHM=1 "$image" bash -euc '
    cd "$(mktemp -d)"; tar -xf -
    echo "498495120a03b9a6ab5d155f5de3c8f0d986a449153702fb80fc80e134484f17  gradle/wrapper/gradle-wrapper.jar" | sha256sum -c -
    ./gradlew --offline --no-daemon :core:test --tests "*CheckpointWritingTest" --rerun
    grep "CHECKPOINT " core/build/test-results/test/*CheckpointWritingTest.xml'
)
```
</details>

## Draft-0 stroke fence (host)

**Undo then Retry recovered; Retry alone did not.** At `9fcb742` in the pinned offline JVM, add 20,000 one-sample dots to an empty document, save it to a fresh private directory, and open it in the real session. Add dot 20,001 through `Attachment.edit`, then dispatch the deferred capture, real write and receipt as in the [host session check](EditorSessionTest.kt). The live revision reached 20001, but `Draft0` threw `IOException: Prototype stroke limit exceeded`. One unchanged Retry with free space failed the same way. Both failures kept acknowledgement at 20000, left its 800,032-byte file byte-identical, and left no stage.

Undo removed only the extra dot and left the session in `SAVE_FAILED`. Retry published revision 20002, but the session stayed `UNSAVED` until it received the matching receipt. Reopen matched every original ID and sample in painter order and preserved `nextId` 20002. Local repeat from the repo root: `bash captures/checkpoint-stroke-fence-9fcb742/run.sh` (ignored test and log; the runner uses a disposable archive of the measured commit).

**Feedback follow-up:** the [JVM regression](CheckpointStrokeFenceTest.kt) reuses those dots and the real writer. It passed in the pinned offline build. Both failures now deliver `STROKE_LIMIT` via a typed write exception, after preserving the prior bytes and acknowledgement and removing the attempted stage. Undo still leaves the last failure visible. Retry after Undo still gives `UNSAVED` until the matching receipt; reopen matches all 20,000 original dots in order, including the unclamped pressures, and keeps the next ID at 20002.

Only this write fence maps to the [Stroke limit receipt](../README.md#stroke-limit-receipt). Ordinary save failures and failed reads keep their existing feedback. The total-sample fence keeps ordinary save feedback and was not exercised here. Nothing about edit admission, draft bytes, or Saved-only backup eligibility changed.

## Cost of a full replacement

To repeat only the cost check, select `--tests '*CheckpointWorkloadTest'` instead. Its test-result XML contains the `CHECKPOINT host` measurements.

Historical host results recorded in `9e922e0`: one run per [W1/W2 fixture](../../../tests/fixtures/kotlin/org/sketchfield/fixtures/ReplayScene.kt), in the pinned Linux x86-64 OpenJDK 21.0.6 worker on a Ryzen 9 7900X, using the container’s temp directory. Setup verifies the fixture hash, writes a full checkpoint, then undoes and redoes the last add. The timed replacement includes validation and decoding of the existing file, streaming the identical ink at the new revision, stage close and read-back, atomic move and lock release. Reopen reads that file immediately and rebuilds the real document and bounds. The elapsed clocks exclude fixture generation, capturing stroke references and post-read equality checks.

| Scene (64 samples/stroke) | Checkpoint bytes | Replace to return (ms) | Reopen (ms) |
| --- | ---: | ---: | ---: |
| W1 · 1,000 strokes | 1,804,032 | 21.769 | 7.725 |
| W2 · 10,000 strokes | 18,040,032 | 130.186 | 66.300 |

These are single **host** observations, not percentiles, cold starts, Android I/O measurements or lift-to-saved budgets. A save processes the whole document even for one new dot. Consider incremental transactions if measured replacement work is too large at the intended edit rate.

The limits (20,000 strokes, 1,000,000 total samples), draft tag, record validation and CRC are experiment fences, not product limits or authentication. There is no migration, randomized Android kill trial, Android low-space run or power-loss evidence. Keep real sketches out until the [reliability gate](../../../docs/validation.md#proposed-gates) is met.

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

## Matched Android writer check: checkpoint vs SQLite

**On the API 31 AVD, W2's one-dot write took 174.926 ms p95 with the checkpoint and 0.992 ms with SQLite.** This is evidence to try an Activity delta writer, not to migrate the editor or pass the lift-to-Saved gate.

The [opt-in test](../src/androidTest/java/org/sketchfield/prototype/editor/StorageWriteCheck.kt) runs both stores on one ordered worker, in private temporary files on the same `/data` ext4 filesystem. The [SQLite adapter](../src/main/java/org/sketchfield/prototype/editor/SqliteStrokeStore.kt) follows [tldraw's changed-record transaction](https://github.com/tldraw/tldraw/blob/16dc977d8c88f294a1769c60e9343817d15730c9/packages/editor/src/lib/utils/sync/LocalIndexedDb.ts#L203-L247), not its browser sync or failure behavior. One transaction checks the committed base, inserts or deletes the touched stroke rows, and updates the revision and allocator. Each stroke has an explicit painter-order key and one binary sample blob. The worker returns a receipt only after `endTransaction()` succeeds.

**Matched workload:** hash-checked seed-31 W1/W2 (1,000 / 10,000 strokes × 64 samples; same 100 home strokes in 512 × 512). Both stores commit the same two-sample dot at (320, 360). A real Undo commits to both stores before the next pair, removing the dot without reusing its ID. Revisions advance by two per pair. Four unscored warm-up pairs and 20 scored add pairs per size; alternate which writer goes first, starting with checkpoint for W1 and SQLite for W2.

**Clocks:** writer-only starts with a prepared capture or delta. It includes the real `PrototypeCheckpoint.save` (including its own old-file decode/validation, write, verify, rename and lock release) or a real SQLite transaction (including sample encoding and commit). The separate prep clock measures `snapshot()` for checkpoint or construction of the touched-record delta for SQLite, on the test worker. Sum is calculated per trial before ranking. Seed/setup, old-state equality checks, edits and Undo reset, reopen and exact comparison are outside both clocks. There is no Activity, input injection, camera change or drawing in this check. Elapsed uses `elapsedRealtimeNanos`; CPU uses `threadCpuTimeNanos`. Nearest-rank p50 / p95 in ms:

| Span | W1 checkpoint | W1 SQLite | W2 checkpoint | W2 SQLite |
| --- | ---: | ---: | ---: | ---: |
| **Writer elapsed** | **16.385 / 18.257** | **0.407 / 0.620** | **173.019 / 174.926** | **0.459 / 0.992** |
| Writer CPU | 16.330 / 18.134 | 0.164 / 0.259 | 172.583 / 174.478 | 0.183 / 0.308 |
| Prep elapsed | 0.004 / 0.008 | 0.004 / 0.008 | 0.018 / 0.025 | 0.007 / 0.008 |
| Prep CPU | 0.004 / 0.007 | 0.003 / 0.005 | 0.016 / 0.023 | 0.007 / 0.008 |
| Prep + writer elapsed | 16.389 / 18.261 | 0.411 / 0.624 | 173.044 / 174.942 | 0.465 / 0.999 |
| Prep + writer CPU | 16.333 / 18.138 | 0.167 / 0.265 | 172.601 / 174.493 | 0.190 / 0.314 |

**Work touched:** each SQLite add inserts one stroke and updates one metadata row: 56 sample bytes, 88 logical value bytes including ID, order, revision and next ID (four 64-bit values). The actual published checkpoints were 1,804,100 / 18,040,100 bytes. Each unscored Undo deletes one stroke and updates one metadata row (16 new logical value bytes, no sample encoding) or rewrites 1,804,032 / 18,040,032 checkpoint bytes. Logical payload, file sizes and row counts do not measure OS writes, SQLite pages, indexes or journal I/O.

**Exact reopen:** both stores matched the seeded data, last add, and final Undo, including all original sample bits, IDs in painter order, revision and next ID (1048 / 1025, 10048 / 10025 after Undo). The small SQLite stream closes and reopens after real add/Undo/Redo and after erasing two nonadjacent strokes, Undo and Redo. Its ID order is not sorted. A stale base and an injected exception after applying the add and its metadata but before commit left the old records, allocator and last receipt intact; retry committed the same add.

**Settings and limits:** observed SQLite **3.32.2**, journal **WAL**, `synchronous=2` (**FULL**) on the writer. No change to automatic checkpoint policy; any work before transaction return is timed, later WAL maintenance and connection close are not. The checkpoint is unchanged and does not fsync. These timings do not compare equivalent durability, measure sustained WAL behavior or establish power-loss safety. The injected rollback is neither ENOSPC nor process death. Next gate: actual Activity delta dispatch and receipt timing under writes, SQLite ENOSPC and kill before/after receipt, and reopen/WAL maintenance under a longer stream. No GPU, pen or panel timings.

### Repeat the matched write check

The run used the same [cached API 31 profile](#repeat-on-a-disposable-avd) as the cost check: official default x86_64 r3 (`SE1A.220826.006.A1/10064458`), Emulator 37.3.10, KVM / SwiftShader, 2 guest cores, 2048 MiB, 720 × 1280 at 240 dpi, Ryzen 9 7900X host. App source is unchanged from `046ec21`. Pinned offline app/test APK SHA-256: `04b12c094d917d3f92f599dd025ef601be407253e542cd0d060d76273e394d98` / `a5fcbaf2495dcd09b8dfe8123458bf9e1a517a5f4a4b80382c6d0960dcfa90af`.

Build in a scratch archive so existing APKs stay intact. Use only the cached build image and dependencies:

```sh
scratch=$(mktemp -d)
git archive HEAD | tar -x -C "$scratch"
(cd "$scratch" && ./scripts/lab-build --offline :prototypes:editor:assembleDebug :prototypes:editor:assembleDebugAndroidTest)
```

From `$scratch`, use the [same offline Docker AVD recipe](#repeat-on-a-disposable-avd) with `storage-write` in place of the final `checkpoint-cost` argument. It prints the sample counts, fixture hashes, writer settings, times and exact audit result. No host adb, no default timing loop and no absolute time assertion.

## Opt-in SQLite Activity dispatch

**Passed one bounded API 31 Activity scenario: the writer stall, held receipt and rollback did not lose accepted edits or report them as Saved early.** The normal and BOOX launch paths still use `PrototypeCheckpoint` and the same backup menus and slots. Only `UiCheckApplication`, in the opt-in [SQLite dispatch check](../src/androidTest/java/org/sketchfield/prototype/editor/SqliteDispatchCheck.kt), selects the SQLite session. It opens its own fresh test directory and omits backup actions. No existing file is migrated or exported from this session.

The owner records an applied delta at each accepted revision: base, end, allocator and touched strokes. Seed keys are in painter order, not ID order. Appending uses the edit's base revision as a key; Undo and Redo use the original keys. The owner posts a bounded prefix, not a snapshot or a net diff. The lab limit is **4 edits and 8,192 logical encoded bytes** (metadata and touched rows, counting retained samples even for deletions). This includes in-flight edits until the matching owner receipt. Admission happens before ink, history or allocator changes. A refusal shows **Edit not accepted: save queue limit** without changing the save receipt. The limit is not a product capacity choice or a heap/SQLite page bound.

The single worker applies the contiguous prefix in one outer transaction, validates the stored base and updates the metadata with the rows. The receipt follows successful `endTransaction()`. Failure leaves the base and pending prefix intact and stops automatic writes; Retry tries the full interval. The reader refuses unreadable data and uses a non-destructive Android corruption handler. The observed adapter settings were SQLite **3.32.2**, **WAL**, **`synchronous=2`** (FULL), with no change to automatic WAL checkpointing. Opens, writes and test audits were sequential on one worker.

In the displayed Activity, the test injected stylus `DOWN`/`UP` through Android for one two-point stroke, three dots, a refused dot and eraser miss/hit. It tapped the actual Undo and Retry controls and used More → Redo via accessibility. The transaction and receipt holds were test seams, and the stale action was a direct call to the old Activity's callback. No physical pen or panel was involved.

- At seed r3, IDs were `[3, 1, 2]`. The writer stopped just before commit of `[3,4]`. Two more nib lifts brought live to r6, still acknowledging r3, without another writer job.
- The worker committed r4 and returned; its receipt was held off the owner. A replacement Activity accepted one more dot, not actions from the old one. The fifth pending lift was refused, including the held r4 in the count. The test saw the refusal text and live r7 still acknowledged only r3.
- Delivering the receipt acknowledged r4, not r7. One injected exception after applying `[4,7]` but before commit rolled it all back to r4. A whole-stroke erase reached r8 without an automatic retry. The toolbar Retry committed `[4,8]` (three inserts and two deletions). Undo at r9 restored the two nonadjacent keys; Redo at r10 removed them again.
- A new session in a real Activity reopened exactly r10, next ID 8, IDs `[1, 4, 5, 6, 7]`, all sample bits and empty session history. Separate worker assertions preserved r10 on a stale base and left an unreadable private copy unchanged. Host tests reuse the session queue and independent sketch oracle to check the byte fence, revocation, bad receipt, canceled/no-op, high-water ID and branching.

**Repeat:** archive the committed sources into a fresh build directory as above. Build the generic app and test APK with the pinned offline toolchain, and use the [cached isolated AVD recipe](#repeat-on-a-disposable-avd) with `sqlite-dispatch` in place of `checkpoint-cost`. No other workload or write loop is enabled. For the host seam only:

```sh
./scripts/lab-build --offline :core:test --tests '*StrokeDeltaTest' --tests '*DeltaDispatchTest' --tests '*EditorSessionTest'
```

The successful run used the same cached API 31 build (`SE1A.220826.006.A1/10064458`), Emulator 37.3.10, KVM / SwiftShader, 720 × 1280 at 240 dpi. Staged app SHA-256 `9868c4f2cc4505daa2403fe59176df9d462679a31a649800b546c57bbe235cd5` is **not** the prior checkpoint APK's bytes: it contains the opt-in seam but no SQLite adapter. The instrumentation APK (with adapter) was `ea5e15ad8128a6d544fc256ec34d06596e2b02c1dfd6cf9b59107ae67f8470af`. Local APKs, patch, build/run logs and prior-artifact hash check are in ignored `captures/sqlite-dispatch-81905d5-UgQfHy/`.

This checks dispatch and acknowledgement, not lift-to-Saved timing, rapid-input capacity, SQLite ENOSPC, process death, long-stream WAL maintenance, power-loss safety or BOOX support. The process-recovery gate below is a separate run.

## SQLite Activity process recovery

**Three SIGKILLs on one disposable API 31 AVD recovered the complete baseline, complete edit, and complete edit, respectively.** The [opt-in check](../src/androidTest/java/org/sketchfield/prototype/editor/SqliteRecoveryCheck.kt) uses the same experimental Activity and applied-delta worker. Each fence starts from its own fresh app-private `files/sqlite-recovery-<fence>/sheet.db`. The `erase-v1` fixture at r7 has painter IDs `[3, 5, 2, 1]` and next ID 7. One real Android eraser sweep removes ID 3/key 0 and ID 2/key 2, leaving `[5, 1]` at r8. The revision and stroke rows change in the same outer transaction.

| Fence | Live / acknowledged at kill | Killed → fresh PID | Expected and recovered | Next Saved |
| --- | --- | --- | --- | --- |
| `pre-commit`: same writer reads both deletions and updated metadata, before `setTransactionSuccessful()` | r8 / r7 · Unsaved | 2133 → 2183 | r7 · `[3, 5, 2, 1]` | r8 |
| `post-commit`: outer `endTransaction()` returned, actual owner receipt held | r8 / r7 · Unsaved | 2231 → 2284 | r8 · `[5, 1]` | r9 |
| `after-saved`: that matching receipt ran and the attached Activity showed Saved; no later write | r8 / r8 · Saved | 2330 → 2380 | r8 · `[5, 1]` | r9 |

The worker kept its SQLite handle open through the kill. After commit the test only checked the receipt and file lengths; it neither closed nor checkpointed the DB nor audited it through another connection. The runner required the crash result, disappearance of the exact PID and no active instrumentation. The fresh process required Android's SIGKILL exit record and opened the same slot without seeding or repair. Before open, DB and SHM lengths still matched the fence (24,576 / 32,768 bytes); WAL length was 0 before commit and 12,392 bytes at both committed fences. These are file lengths, not a measurement of WAL frames, automatic checkpoint work or storage flushes.

The writer observed SQLite **3.32.2**, **WAL**, **`synchronous=2`** (FULL) before the edit and on recovery. The recovered Activity matched original sample bits, IDs and painter order, revision, allocator and empty session history. A nib edit then allocated ID 7 and saved from the recovered base; the worker verified exact ink and next ID 8. This is bounded **process recovery**, not SQLite ENOSPC, power-loss safety, latency or sustained WAL maintenance. No default checkpoint, backup, renderer or BOOX path changed.

**Repeat:** build the generic app and instrumentation APK in a scratch archive as for [SQLite dispatch](#opt-in-sqlite-activity-dispatch). Use the [cached networkless Docker AVD recipe](#repeat-on-a-disposable-avd) with `sqlite-recovery` in place of `checkpoint-cost`, on a new AVD with its own ADB server. The check refuses existing fixture slots and stops at the first missing fence, PID, signal or reopen assertion. The run used API 31 default x86_64 r3 (`SE1A.220826.006.A1/10064458`) and Emulator 37.3.10. App SHA-256 is unchanged from the dispatch run (`9868c4f2cc4505daa2403fe59176df9d462679a31a649800b546c57bbe235cd5`); test APK SHA-256 is `5dd1915f0376864aadd38db165e817051745c744568c2200ffd6960dcecc94b0`. Logs and separately staged APKs are in the ignored `captures/sqlite-recovery-3c5c1d4-w23LQh/`.

### SQLite recovery with styled and partially erased ink

Run `prototypes/editor/check-emulator emulator-5554 "${AVD_NAME:?}" sqlite-recovery-ink` in the same isolated API 31 AVD setup. This uses separate private slots and leaves the legacy `sqlite-recovery` fixture unchanged. A stylus sweep in Partial Eraser mode replaces one yellow Highlighter stroke with two contours at the same painter key and removes a red Fineliner dot. A blue Pencil stroke with a preexisting break and a legacy black stroke remain untouched.

Restarting after a pre-commit kill restores the uncut baseline. Restarting after the SQLite commit, with or without the Activity's **Saved** acknowledgment, restores the complete cut. Each reopen checks revision, next stroke ID, painter keys, contour breaks, style, size, color and raw sample values. The check then saves a green Pencil stroke and round-trips the acknowledged document into a separate SQLite copy via the portable format; the source remains unchanged. This is a process-kill test, not a power-loss test or evidence from the tablet.

### Seeded SQLite edit histories

In the isolated AVD, run `prototypes/editor/check-emulator emulator-5554 "${AVD_NAME:?}" sqlite-history`. Seeds 31, 421 and 8191 exercise mixed-color and mixed-size adds, partial and whole erasures, canceled cuts, Undo/Redo and new edits after Undo. The test feeds the canonical document's ordered edit deltas to the real SQLite WAL/FULL writer. After each batch it checks the database against the live snapshot and independently checks the painter keys assigned when strokes were added.

The fault hook throws before transaction success, after all changes and metadata have been written. The test checks the preceding revision after rollback, resubmits the same batch, and closes and reopens at selected boundaries. On API 31, 594 applied edits, 48 injected rollbacks with retry and 60 explicit close/reopens passed. This is headless persistence stress: it does not exercise the Activity's Retry button (covered by the page-quota check), randomly kill Android processes, or simulate power loss. Use the separate process-kill checks for actual death at transaction and receipt boundaries.

## Settled Activity timing: checkpoint vs SQLite

**Both stores met 250 ms p95 lift → matching Saved on settled W1 and W2 here.** SQLite reduced W2 from **236.452 to 20.236 ms** p95. SQLite's Saved-frame callback also came within 250 ms for both sizes; the W2 checkpoint callback narrowly missed at **250.460 ms** (3 of 20 above 250 ms). The label and the callback are separate endpoints.

The [opt-in comparison](../src/androidTest/java/org/sketchfield/prototype/editor/ActivitySaveCost.kt) uses the real Activity and session in both arms through the existing instrumentation seam. One installed APK pair, separate fresh app-private slots on `/data` (ext4), W1 checkpoint first and W2 SQLite first. The seed-31 [fixture digests](../../../tests/fixtures/kotlin/org/sketchfield/fixtures/ReplayScene.kt) matched on recovery: 1,000 / 10,000 strokes × 64 samples, with the same 100 visible strokes. The camera stayed at (0, 0), 1×, in a 720 × 1019 sheet at screen (0, 135). Android stylus DOWN/UP at sheet (320, 360) added one two-sample dot. Each toolbar Undo reached its own matching Saved **and** the callback for a draw of that reset revision before the next DOWN. All four arms completed **5 warm-ups + 20 scored lifts**, and joined all 25 Undo frames.

One ordered worker per arm ran recovery, saves and out-of-clock audits. Checkpoint used the unmodified save, including old-file validation, stage write/read-back, atomic move and lock release. SQLite held one handle from recovery through the last audit; its true write return was after `endTransaction()`. Observed **SQLite 3.32.2, WAL, synchronous=2 (FULL)**. No holds, extra maintenance, settings changes or close in the clocks. The checkpoint does not fsync; this is not a comparison at equal durability.

**Audit:** before warm-up, the actual attached document was the recovered store object, with the exact fixture digest, revision, allocator and empty history. Between trials the check used only per-revision receipt and acceptance checks, including the two offered samples' coordinates, pressure and event times. After the last scored add and the final Undo, the attached document and each arm's recovery reader matched the original ordered records, sample bits, last dot where applicable, revision and allocator. SQLite used the same open handle for those reads. Final revisions were 1050 / 10050 and next IDs 1026 / 10026. No refused edits, retries or fallback.

**Clocks:** `elapsedRealtimeNanos` from immediately before UP injection. The [existing meter](../src/androidTest/java/org/sketchfield/prototype/editor/CheckpointCost.kt) watches the selected session's revision, toolbar text and corresponding frame callback. Test-only executor wrappers stamp the actual capture or prefix runnable, submission, worker, write return, and receipt post and dispatch without adding marker posts. Capture → submit ends *before* the worker; the capture runnable itself returned after the worker entered in 10/0 W1 and 0/1 W2 scored lifts (checkpoint/SQLite). Do not add that overlapping tail to worker time. Nearest-rank p50 / p95 in ms, computed on each trial's intervals before ranking:

| Interval | W1 checkpoint | W1 SQLite | W2 checkpoint | W2 SQLite |
| --- | ---: | ---: | ---: | ---: |
| Pre-UP injection → window UP entry | 0.153 / 0.240 | 0.156 / 0.216 | 0.148 / 0.187 | 0.148 / 0.249 |
| Window UP entry → return | 0.671 / 0.808 | 0.669 / 0.809 | 0.459 / 0.549 | 0.657 / 0.776 |
| UP return → capture or prefix starts | 23.882 / 24.837 | 15.893 / 16.407 | 16.321 / 17.909 | 17.864 / 18.258 |
| Capture or prefix starts → worker submit | 0.016 / 0.020 | 0.023 / 0.036 | 0.025 / 0.048 | 0.020 / 0.025 |
| Submit → worker entry | 0.031 / 0.042 | 0.036 / 0.048 | 0.026 / 0.037 | 0.032 / 0.047 |
| **Worker entry → true write return** | **19.108 / 27.367** | **0.657 / 0.791** | **209.032 / 217.112** | **0.610 / 0.888** |
| Write return → receipt post | 0.010 / 0.013 | 0.010 / 0.014 | 0.012 / 0.021 | 0.010 / 0.018 |
| Receipt post → owner dispatch | 0.022 / 0.028 | 0.018 / 0.027 | 0.040 / 0.061 | 0.020 / 0.029 |
| Owner dispatch → matching Saved | 0.454 / 0.521 | 0.319 / 0.475 | 0.565 / 0.722 | 0.335 / 0.477 |
| **Lift → matching Saved** | **45.501 / 52.835** | **17.812 / 18.487** | **226.848 / 236.452** | **19.719 / 20.236** |
| Matching Saved → frame callback | 138.255 / 155.124 | 165.122 / 165.889 | 7.630 / 15.399 | 163.320 / 164.159 |
| **Lift → Saved frame callback** | **183.345 / 199.982** | **183.019 / 183.462** | **233.836 / 250.460** | **183.195 / 183.621** |

**Where the time remained:** in SQLite, most of the wait to the *label* was before the capture runnable, not in the write or receipt dispatch. The shorter W1 label time gave almost the same median callback time. The W2 SQLite trial at rank 19 for the callback showed Saved at 19.462 ms and then waited 164.159 ms for the callback (183.621 ms total). The W2 checkpoint trial at the same rank spent 221.903 ms in the worker, showed Saved at 239.514 ms, and waited 10.945 ms for the callback. These are paired observations, not differences of independent percentiles. The stamps locate the waits but do not identify their Android or host causes. This is one settled emulator run, not rapid writing, panel visibility, renderer performance or a BOOX gate.

**Repeat:** build the generic app/test APKs in a fresh source archive with the pinned cached toolchain, then use the [offline Docker AVD recipe](#repeat-on-a-disposable-avd) with `sqlite-activity-cost` instead of `checkpoint-cost`. The runner checks one named API 31 emulator on a private ADB server, equal viewports, and success in each arm. Use a fresh AVD; the test refuses existing slots. This run used API 31 default x86_64 r3 (`SE1A.220826.006.A1/10064458`), Emulator 37.3.10, KVM / SwiftShader, 2 guest cores / 2048 MiB, 720 × 1280 at 240 dpi, Ryzen 9 7900X. All arms took 48 s including install after boot. App/test APK SHA-256: `9868c4f2cc4505daa2403fe59176df9d462679a31a649800b546c57bbe235cd5` / `c74dfc6b440e6ad4aab9b7a29e594a23c762791e6834479055e66b8f3d5b7ef5`. The app hash is unchanged. Per-lift edges, profile, offline build/test logs, staged APKs and prior hash checks (including `89a326d3`) are in ignored `captures/sqlite-activity-cost-e46114a-ZOF9UT/`. No default backend, format, backup or renderer changes.

## SQLite page quota and Retry (Android)

**A real SQLite page quota rejected r8. The stored revision and last Activity receipt stayed at r7, and one Retry later saved both pending edits as r9.** The [opt-in check](../src/androidTest/java/org/sketchfield/prototype/editor/SqliteQuotaCheck.kt) uses a fresh `files/sqlite-quota/sheet.db`, the displayed editor and Android stylus events. The first two-sample lift saved r7 before the quota was set. One retained SQLite handle and one ordered worker (PID 2008, writer TID 2024 in this run) used SQLite **3.32.2**, **WAL**, **`synchronous=2` (FULL)**.

- **Enforced cap:** on the primary writer connection, the test saved `PRAGMA main.max_page_count` (1,073,741,823), then set and read back 6. The failing `[7,8]` transaction itself read `page_count=6` and `max_page_count=6` with 4,096-byte pages. An uncapped twin in the same private slot replayed the exact r6→r7 and r7→r8 deltas; the latter grew it from 6 to 8 pages. The slot's filesystem had **5,924,241,408 bytes available** after failure (`StatFs` on `/data`, ext4). No filesystem filler was used. This is SQLite quota, **not filesystem ENOSPC**.
- **Two errors:** `insertOrThrow` produced `SQLiteFullException` (13 `SQLITE_FULL`), before the pre-commit hook. Separately, Android's `endTransaction()` got `SQLiteException` (1 `SQLITE_ERROR`, “cannot rollback - no transaction is active”). The rollback found no active SQL transaction, consistent with SQLite already rolling back on FULL. The test adapter preserves the insert error and suppresses the cleanup error on it; otherwise the `finally` would hide the original. This is not a failure of `COMMIT`.
- **Retry:** the Activity showed **Save failed / Retry**, the last receipt was still r7, and r7's exact stored records and allocator were unchanged. A further lift reached r9 within the queue budget without submitting a write. Restoring the original cap on the same worker and tapping the actual Retry committed exactly `[7,9]`: two inserts, no deletes, 112 sample bytes, one r9 receipt. While that receipt was held, the Activity still showed **Unsaved** and acknowledged only r7. Delivering the matching receipt showed **Saved** and emptied the queue. No close, reseed, repair or forced checkpoint was needed for Retry.
- **Reopen:** only after Saved, the check closed the handle and opened the same slot in a new session and Activity in the same process. It verified r9, next ID 10, painter IDs `[5, 1, 7, 8, 9]` with keys `[0, 1, 6, 7, 8]`, every raw sample and empty session history.

**Repeat:** build the generic app and test APKs offline in a fresh source archive, as for [SQLite dispatch](#opt-in-sqlite-activity-dispatch). Inside the [cached, networkless API 31 AVD](#repeat-on-a-disposable-avd), replace `checkpoint-cost` with:

```sh
prototypes/editor/check-emulator emulator-5554 "${AVD_NAME:?}" sqlite-quota
```

Use a fresh AVD and its private ADB server; the check refuses a reused slot. One run on API 31 x86_64 r3 (`SE1A.220826.006.A1/10064458`), Emulator 37.3.10 with KVM/SwiftShader, produced the above instrumentation PASS. The final runner checks its exact text marker. App SHA-256 stayed `9868c4f2cc4505daa2403fe59176df9d462679a31a649800b546c57bbe235cd5`; test APK SHA-256 was `2ebf6c058d072b8e567479adc121cb1ef2e73ee466b47a69b955633f65be75b1`. Logs, staged APKs and prior-artifact hash checks are in ignored `captures/sqlite-quota-e879051-XDey8B/`.

This covers one failing insert and one Retry after cap restoration. It does not cover FULL midway through a multi-edit batch, commit I/O failure, Retry with the cap still in place, filesystem ENOSPC, process death, power loss, concurrent readers or sustained WAL maintenance. The Android gate did not measure timing or rendering, and did not exercise or change the default checkpoint or BOOX paths. The corrected shell wrapper later passed end to end on the [same AVD as the writer stream below](#sustained-sqlite-writer-stream).

## Sustained SQLite writer stream

**WAL/FULL reused its log 30 times at the system's 100-frame threshold.** In the same API 31 guest, DELETE/EXTRA also recovered the exact final W2 state. Its publish p95 was **0.852 ms** vs **0.228 ms** for WAL/FULL. This is a writer-only comparison, not lift-to-Saved.

The [opt-in check](../src/androidTest/java/org/sketchfield/prototype/editor/SqliteMaintenanceCheck.kt) runs **1,025 commits per arm** (60 s in-app deadline, 120 s shell timeout), WAL first, on one writer lane with no Activity or concurrent reader. Two fresh app-private `/data` ext4 slots start from the same W2 seed: 10,000 strokes × 64 samples, SHA-256 `01f2e692533ac91c58cb6e97704ff88dc9305a1bbe3c2ce8bb910b6308eb4a5a`. The same prepared `StrokeDelta` list makes 256 repetitions of add two-sample dot → erase that dot → Undo erase → Redo erase, then one final add. Each publish changes one stroke row and the revision/allocator row. After each of the first four operations, an indexed check verifies the affected row and its painter key or confirms its absence, and checks metadata. No full-table audit runs in the stream. Before close and after reopen, both arms match all painter keys, ordered IDs and raw samples, with r11025, final dot ID 10257/key 11024 and next ID 10258. The reopened document allocates that next ID in memory.

**Verified on the primary writer:** system SQLite **3.32.2**, page size **4,096**, `journal_mode=wal`, `synchronous=2` (FULL), or `journal_mode=delete`, `synchronous=3` (EXTRA). Both report `wal_autocheckpoint=100`; the setting does not apply in DELETE mode. The test explicitly requests each journal/sync combination and aborts on a mismatch. It doesn't set the threshold or call a checkpoint. A separate handle seeds and closes each store before the timed handle opens; the timed handle stays open through the whole stream.

**Clocks:** elapsed real time and writer-thread CPU cover `publish` with a prepared, single-delta batch through return from `endTransaction()`, including any automatic checkpoint work in that call. All 1,025 commits count, with no discarded warm-ups. Post-commit sidecar observations and assertions are outside both clocks. Nearest-rank p50 / p95 / p99 / max, milliseconds:

| Publish clock | WAL/FULL | DELETE/EXTRA |
| --- | ---: | ---: |
| Elapsed | 0.130 / 0.228 / 0.397 / 19.484 | 0.579 / 0.852 / 2.876 / 17.568 |
| CPU | 0.097 / 0.127 / 0.152 / 0.665 | 0.202 / 0.268 / 0.361 / 1.033 |

| Separate lifecycle clocks, elapsed / CPU ms (one observation each) | WAL/FULL | DELETE/EXTRA |
| --- | ---: | ---: |
| Create, seed and close | 183.673 / 175.873 | 137.699 / 131.513 |
| Open for stream | 0.504 / 0.505 | 0.315 / 0.315 |
| Close after stream | 0.504 / 0.332 | 0.180 / 0.181 |
| Reopen | 0.465 / 0.466 | 0.333 / 0.334 |
| Read and rebuild W2 after reopen | 119.041 / 118.541 | 122.426 / 121.739 |

Reopen is in the same process after a normal close, with no cache flush. Exact comparisons are outside the lifecycle clocks.

**Maintenance evidence:** after commit 34, frame slot 100 matched the WAL header salts. After commit 35, the sequence and first salt had incremented, frame 1 matched the new salts and slot 100 no longer matched; file length stayed **420,272 bytes**. That was the post-commit high-water. The same threshold → reuse sequence recurred after every 34 commits, for **30 verified cycles** before close; WAL length was zero or absent after close. The [SQLite 3.32.2 WAL format and restart code](https://github.com/sqlite/sqlite/blob/version-3.32.2/src/wal.c) distinguish backfilled log reuse from a retained file length, and the [automatic hook](https://github.com/sqlite/sqlite/blob/version-3.32.2/src/main.c) checkpoints at or above the configured frame count. The probe reads only WAL and frame headers, not checksums or OS writes. The 30 crossing publishes took **0.200–0.392 ms** elapsed, and the 30 next publishes that reused the log took **0.151–0.212 ms**. The **19.484 ms** WAL maximum was commit 724, neither a crossing nor a reuse; its cause was not measured.

**Decision:** DELETE/EXTRA is a measured system-SQLite option if BOOX WAL patch provenance stays unavailable. It cost more per short publish here; this single guest run doesn't select a backend or verify a BOOX patch. It does not compare equivalent power durability, test parallel WAL safety or filesystem ENOSPC, or measure input, Activity receipts, optical/panel latency or BOOX hardware. No product setting, schema or format changed.

**Repeat:** build the generic app/test APKs in a fresh archive using the pinned cached build image (`--offline`, Docker `--network none --pull=never`). Use the [cached isolated AVD recipe](#repeat-on-a-disposable-avd) with `sqlite-maintenance` instead of `checkpoint-cost`. To repeat the wrapper follow-up, run `sqlite-quota` immediately afterward on the same AVD. Both wrappers exited 0 in this run on default x86_64 API 31 r3 (`SE1A.220826.006.A1/10064458`), Emulator 37.3.10, KVM/SwiftShader, 2 guest cores / 2048 MiB, 720 × 1280 at 240 dpi. The app APK stayed `9868c4f2cc4505daa2403fe59176df9d462679a31a649800b546c57bbe235cd5`; test APK `b5ae860f0023b2b093af14b263a157944bc6d3bc026885b1e07da99630efc85b`. Per-commit samples, header transitions, runner exits, offline build logs, staged APKs and prior APK hash checks are in ignored `captures/sqlite-maintenance-55255ef-hpsQnm/`.

## SQLite Saved revision backup (test only)

Backup preflight counts samples from each stroke BLOB's length and fixed header before opening the payload decoder. It subtracts the space used by brush metadata and contour-break indices, so the sample limit applies to mixed legacy, sized and styled strokes. `sqlite-backup` checks the exact boundary and one sample over it; refusal must not enter the stroke decoder or touch the destination.

The [opt-in check](../src/androidTest/java/org/sketchfield/prototype/editor/SqliteBackupCheck.kt) binds a test-only selection to the displayed SQLite session and its **Saved** revision. It does not enable the backup menu or invoke a picker. On the same ordered worker and retained WAL/FULL handle, one transaction reads metadata, counts at most 20,001 stroke rows, and sums sample BLOB lengths only if the stroke count fits. It reads sample rows in painter order only after both limits pass. The transaction ends before the separate encoder opens a fresh private file. Only one capture can be in flight; an edit submitted during capture must wait for that worker. The check does not measure that wait.

- **Commit first:** select Saved r7, then erase on the displayed sheet. The r8 SQLite commit returned but its owner receipt was held; the Activity was Unsaved and still acknowledged r7. Delivering the r7 request rejected it as stale, with zero sample-row reads and zero destination open attempts. The same handle still held exact r8.
- **Capture first:** after delivery of the r8 receipt, capture Saved r8 and hold encoding after the transaction ends. A later stylus edit reached matching Saved r9 before any destination open. The verified backup restored r8 with painter IDs `[5, 1]`, next ID 7, exact sample bits and timestamps, and empty history. Draft 0 preserves order, not the SQLite keys `[1, 3]`. The test launched the real recovered Activity directly, drew a different mark with ID 7, and reopened the copy's r9 checkpoint. The source still held its own exact r9. A repeat write to the backup and restore to the occupied copy both refused; neither file was overwritten.

Separate headless sessions used real SQLite edit receipts on two synthetic stores. Both exact caps encoded, verified and decoded with every record intact. Adding one dot in each store passed SQLite save, but the next backup was refused before the sample-row query or either destination open. The **Saved** receipt and exact database state did not change.

| Fence | At the cap: strokes / samples | Refused after one more dot |
| --- | --- | --- |
| Strokes | 20,000 / 20,000 | 20,001 strokes / 20,001 samples |
| Total samples | 1,001 / 1,000,000 | 1,002 strokes / 1,000,001 samples |

**Repeat:** stage the generic APK pair in a fresh archive using the pinned cached toolchain (`--offline`, Docker `--network none --pull=never`). In the [isolated API 31 AVD recipe](#repeat-on-a-disposable-avd), replace `checkpoint-cost` with:

```sh
prototypes/editor/check-emulator emulator-5554 "${AVD_NAME:?}" sqlite-backup
```

The runner passed on API 31 default x86_64 r3 (`SE1A.220826.006.A1/10064458`), Emulator 37.3.10, KVM/SwiftShader, 2 guest cores / 2048 MiB, 720 × 1280 at 240 dpi, SQLite 3.32.2 WAL with `synchronous=2`. Offline JVM, Python, lint and build checks passed, as did `backup`, `checkpoint` and `redraw` on the same AVD. The app APK stayed `9868c4f2cc4505daa2403fe59176df9d462679a31a649800b546c57bbe235cd5`; test APK `4ca06b6aec024a16e9ff41f9799b7eb3f8016229726ec5951ee475d590b4a93c`. Logs and prior-artifact checks, including `89a326d3`, are in ignored `captures/sqlite-backup-50addf8-0GDrW2/`.

This is a private-file round trip, not SQLite backup through SAF, a migration, a new cap, corrupt-DB handling, a durability or performance claim, or a BOOX result. No production source changed.
