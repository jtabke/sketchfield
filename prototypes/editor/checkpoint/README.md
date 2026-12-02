# Recover a local checkpoint (host prototype only)

The APK still starts blank. This host fixture commits synthetic ink to a JUnit temporary directory, reopens it as the editor’s `StrokeDocument`, and resumes ID allocation. It is a reliability experiment alongside Phase 0, not a file type for real sketches or portable interchange v1.

From the repository root, in the [pinned environment](../../../CONTRIBUTING.md):

```sh
./scripts/lab-build --offline :core:test --tests 'org.sketchfield.prototype.checkpoint.*' --rerun
```

The document increments its revision for each completed add, nonempty erase, Undo or Redo. A capture copies only the ordered references to immutable strokes. The file contains the revision, next ID (including erased/undone IDs), ordered IDs and original double coordinates, time and unclamped pressure. Draft tag 0 identifies both these records and the current BasicPen replay rule. Reopen rebuilds ink bounds and starts with empty **session history**; the effects of Undo/Redo do survive.

**Why a snapshot?** One local file and one same-directory atomic move suffice to test whole-revision publication without a DB schema, transaction log or new dependency. A save takes the last observed base revision and an immutable capture. A single synchronous host writer validates the current file under a separate lock, streams the capture to a unique stage, closes it, and atomically replaces the file. Only a successful return acknowledges that revision. A stale base, unsupported atomic move or I/O error is a failure, not “saved”; there is no delete-then-rename fallback. Readers open only `sheet.sf-checkpoint`. An abandoned stage is not promoted or swept on reopen.

The limits (20,000 strokes, 1,000,000 total samples), draft tag, record validation and CRC are fences for this experiment, not product limits or authentication. There is no Android writer, autosave, restore action, migration or power-loss guarantee. The Activity currently owns a mutable document and an eraser bound to it. An editor hookup needs a lifecycle owner that recovers before accepting input, tracks **all** edit paths and drains or retries bounded immutable handoffs without waiting on storage in a pen callback.
