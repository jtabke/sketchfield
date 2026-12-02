# Recover a local checkpoint (host prototype only)

The APK still starts blank. This host fixture commits synthetic ink to a JUnit temporary directory, reopens it as the editor’s `StrokeDocument`, and resumes ID allocation. It is a reliability experiment alongside Phase 0, not a file type for real sketches or portable interchange v1.

From the repository root, in the [pinned environment](../../../CONTRIBUTING.md):

```sh
./scripts/lab-build --offline :core:test --tests 'org.sketchfield.prototype.checkpoint.*' --rerun
grep 'CHECKPOINT host' core/build/test-results/test/TEST-org.sketchfield.prototype.checkpoint.CheckpointWorkloadTest.xml
```

The document increments its revision for each completed add, nonempty erase, Undo or Redo. A capture copies only the ordered references to immutable strokes. The file contains the revision, next ID (including erased/undone IDs), ordered IDs and original double coordinates, time and unclamped pressure. Draft tag 0 identifies both these records and the current BasicPen replay rule. Reopen rebuilds ink bounds and starts with empty **session history**; the effects of Undo/Redo do survive.

**Why a snapshot?** One local file and one same-directory atomic move suffice to test whole-revision publication without a DB schema, transaction log or new dependency. A save takes the last observed base revision and an immutable capture. A single synchronous host writer validates the current file under a separate lock, streams the capture to a unique stage, closes it, checks its byte count and CRC against the encoded bytes, and atomically replaces the file. Only a successful return acknowledges that revision. A stale base, unsupported atomic move or I/O error is a failure, not “saved”; there is no delete-then-rename fallback. Readers open only `sheet.sf-checkpoint`. An abandoned stage is not promoted or swept on reopen.

## What survived

The [kill check](CheckpointCrashTest.kt) starts with acknowledged revision 3 (three dots). A child JVM adds a line and erases two dots with one sweep. Its next capture is revision 5. The parent reads the published file while the child is parked, force-kills the child, opens the file again, checks every ID and sample, then adds and saves another dot.

| Kill fence | Last acknowledgement | Recovered revision |
| --- | ---: | ---: |
| Only 53 bytes of the stage written | 3 | 3 |
| Complete, verified stage; rename not yet called | 3 | 3 |
| Rename returned; save has not returned | 3 | 5 |
| Caller received successful save return | 5 | 5 |

A successful rename is the publication boundary. Death between rename and acknowledgement can leave recovery **ahead** of the caller’s last receipt, not behind it. Before rename, even a complete orphan stage cannot displace the prior file. This is process death on a local filesystem with atomic replacement, **not** loss of power or storage hardware. The fixture does not fsync the file or directory.

The [fault check](CheckpointFailureTest.kt) injects an IOException after a partial write, silently shortens a write, and removes its own closed stage to make the **real move** fail. The prior bytes and acknowledgement stay unchanged; retrying the same capture succeeds. It also attempts stale saves and tries both read and save over files with unsupported tags, truncation, bad checksums or invalid records. No case resets the file to an empty sheet. These are deterministic failures, not a full-disk or 100-random-kill trial.

## Cost of a full replacement

One run per [W1/W2 fixture](../../../tests/fixtures/kotlin/org/sketchfield/fixtures/ReplayScene.kt), in the pinned Linux x86-64 OpenJDK 21.0.6 worker on a Ryzen 9 7900X, using the container’s temp directory. Setup verifies the fixture hash, writes a full checkpoint, then undoes and redoes the last add. The timed replacement includes validation and decoding of the existing file, streaming the identical ink at the new revision, stage close and read-back, atomic move and lock release. Reopen reads that file immediately and rebuilds the real document and bounds. The elapsed clocks exclude fixture generation, capturing stroke references and post-read equality checks.

| Scene (64 samples/stroke) | Checkpoint bytes | Replace to return (ms) | Reopen (ms) |
| --- | ---: | ---: | ---: |
| W1 · 1,000 strokes | 1,804,032 | 21.769 | 7.725 |
| W2 · 10,000 strokes | 18,040,032 | 130.186 | 66.300 |

These are single **host** observations, not percentiles, cold starts, Android I/O measurements or lift-to-saved budgets. A save processes the whole document even for one new dot. Consider incremental transactions if measured replacement work is too large at the intended edit rate.

The limits (20,000 strokes, 1,000,000 total samples), draft tag, record validation and CRC are experiment fences, not product limits or authentication. There is no Android writer, autosave, restore action or migration. The Activity currently owns a mutable document and an eraser bound to it. **Next blocker:** give one editor session ownership of recovery and a single writer that covers add, erase, Undo and Redo. Stall it with a bounded pending handoff and prove pending edits never get a saved indication or block pen callbacks before enabling any on-device save.
