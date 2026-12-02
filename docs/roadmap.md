# Risk-first roadmap

**Current decision: keep the Android control and test a separate BOOX live-ink path.** The control at `e359761` drew and navigated on the Note Air 3 C, but the writer saw the line trail the moving nib; Notes and Boox Draw felt faster. The [40-dot app-clock run](latency.md#what-has-been-verified) measured Android events through the end of the app draw, not when ink appeared. It does not settle the writing-feel question.

**Next decision:** compare one black pen in Notes, the control, SurfaceView with raw ink off, and SurfaceView with raw ink on. Holding the surface constant for the last pair isolates the effect of hardware preview. The candidate must both follow the nib and preserve the mark at lift and after a pan. Build, replay, cancellation and fallback checks can run unattended; none substitute for the physical 0b gates below.

## Risks, in order of impact on the decision

| Risk | Observation that separates causes | Response if it fails |
| --- | --- | --- |
| 1. First mark is late. Android rendering work, input delivery or panel/firmware may dominate. | Compare Notes / A / raw-off / raw-on on the same firmware. Compare software traces to physical contact/trail video; do **not** subtract clocks from different instruments. | Tune the slow measured stage. If Android work is already short, test the live backend/refresh preset, not a new geometry engine. |
| 2. Good live ink becomes a bad final stroke. Pressure, coordinate origin, duplicated sample streams or unlock timing may differ. | Inspect endpoint/list counts, pressure ramp, lift video, post-pan redraw, toolbar exclusions and cancel/resume on two orientations. | Restrict the lab to one matched brush; fix sample ownership and generation guards. Reject raw mode if handoff or unlock cannot be made reliable. |
| 3. The fastest path cannot ship or isn't available after a firmware update. | Obtain exact AAR/SO versions, hashes, ABI/OS matrix and evaluation/distribution grant. Test missing SDK and failed attach. | No vendor dependency in generic builds. Prefer AndroidX or A; no unverified binary mirror or dependency on privileged APIs. |
| 4. Navigation smears, flashes or costs too much RAM. | Compare partial/fast/quality requests with fixed ROI footage; measure PSS and visible/candidate counts for W1/W2. Separate dense fit-to-all from off-screen growth. | Simplify gesture preview, bound cache bytes, cull/segment objects. Add user-triggered cleanup rather than a periodic global flash. |
| 5. A local-first sketch is lost, or editing damages original data. | Random command/undo/redo sequences, kill before/during/after a durable acknowledgement, storage-full failure and portable round trip. | Gate the sketchbook on recovery and migration tests. Keep the prior file untouched on failure. |
| 6. Minimal UI hides essential actions, or a palm navigates while writing. | Observe first-mark, undo, find-my-drawing tasks and both stylus/finger arrival orders; compare left- and right-handed use. | Keep Overview visible; adjust gesture policy before adding more gesture shortcuts or hiding controls. |

## Increments and exit evidence

| Increment | Build / test | Exit decision |
| --- | --- | --- |
| **0a — reproducible control** | Linux build, local JVM tests, small View/Canvas APK; no account, SDK binary or persistent sketch. | Build/test/lint from a clean checkout; control installed on target and first app-clock run captured. Keep this control reproducible. |
| **0b — physical feasibility** | Run N/A on W0; obtain authorized SDK for B if needed. Try C as a separate variable. Then compare the winning path hosted by Views vs Compose if chrome is needed. | Publish sanitized [run records](run-record.md) and an ADR with footage references, firmware, uncertainty and fallback. No Phase 1 until the writing, handoff, navigation and lifecycle gate has a passing path or an explicit scope change. |
| **1a — canvas foundation** | Pure stroke model, deterministic pressure brush, ID-based input, bounded zoom, two-finger pan, visible-object index, fit-to-content escape hatch. Add whole-stroke erase and undo/redo. | Replay fixtures on JVM; verify zoom anchoring, eraser hit tests and undo inverses. Meet W1/W2 time/memory budgets with correct painter order. |
| **1b — dependable local sketch** | Non-destructive partial erase, one writer, autosave, crash recovery, documented portable v1 snapshot with import/export and migration fixtures. | Pass the [randomized kill and low-space tests](validation.md#proposed-gates); no main-thread writes, no lost acknowledged work. Stall the writer and fill its pending queue: signal backpressure without blocking pen input, dropping accepted edits or reporting an uncommitted revision as saved. **Now** invite people to use real sketches. |
| **2 — usable sketchbook** | Persistent pen/pencil/highlighter thickness/color presets, dot/square/lined/isometric grids, single accessible top toolbar, sketch list with thumbnails/create/rename/duplicate/organize. Lasso, move/rotate/resize/duplicate, group/ungroup. Overview/bookmarks; region-bounded SVG/PNG/PDF export. | First-session tasks pass; exported pressure/units, color and bounds match golden examples; UI stays still at idle; compare against Phase 0 on the same firmware. |
| **3 — advanced sketching** | Basic geometric objects, layers, image import/annotation, named spatial regions and precision tools. Add asset size limits and selection/index tests per object type. | Each feature preserves portability, non-destructive undo and large-scene/pen budgets. Add snapping/connectors/rulers only with a demonstrated workflow. |

**Next navigation feature (1a):** After verifying visible, editable low-latency ink on the physical BOOX, add Concepts-style canvas rotation. Rotation is not an exit requirement for the 0b one-pen repair. Pan, pinch to zoom and twist to rotate in one continuous two-finger gesture about the moving midpoint. Only the viewport changes: no rotation of selected objects or the Android screen, and no change to object geometry, saved ink or Undo history. Check: rotate and zoom a crossing, then draw and erase at the displayed crossing. The pen still takes priority; navigation requires fresh finger contact after pen-up.

No schedule estimates until device access and SDK terms are known. Desktop editing, nested canvases, OCR/search, PDF annotation, synchronization and AI interpretation are not release gates. Object IDs, versioned geometry and a portable file are enough preparation; no cloud service or plugin framework now.

## Assumptions and decisions still open

| Assumption / question | Who resolves it and how |
| --- | --- |
| Target has Android 12, suitable stylus, usable test firmware and a measurable native baseline. Which refresh modes are app-specific? | Device tester records exact build, Notes version, preset, app optimizations and camera frame rate. Repeat the winning run after firmware changes. |
| Does BOOX supply complete timestamped pressure points in view coordinates on this model? Does raw mode coexist with transformed viewports, overlays and system sleep? | Android engineer compares event counts, coordinates, pressure and video in 0b; otherwise keep canonical input on a proven path. |
| Are binary evaluation and redistribution allowed, via which authenticated source and on which devices? What license should original Sketchfield code use? | Project owner obtains vendor terms and selects a project license **before** distributing vendor builds or accepting outside code. |
| Which refresh policy, brush width match and highlighter representation are legible on both grayscale and color E Ink? | Designer and device tester compare light/medium/heavy marks, overlapping highlights and ghosting; document the monochrome fallback. Do not derive saved colors from the panel palette. |
| Is API 29 a suitable minimum? Compose shell or Views? Are budget thresholds realistic? | API 29 is a **lab floor**, not a market commitment. Test the same renderer on Android 12 and a conventional Android stylus device; choose the simplest passing backend/shell. Revisit budgets with the native reference, not emulator FPS. |
| What size sketches, zoom range, physical units and undo depth do users need? Does snapshot export need lossless unknown-version editing? | Interview sketchers, replay representative workloads with permission, test far coordinates and file round trips. Reject unsupported major versions until preservation is designed. |
| How much unsaved work is acceptable after process kill vs power loss? | Owner sets the durability promise after writer latency, kill tests and controlled device evidence; “autosaved” must refer to an acknowledged revision. |

For each resolved choice, record: context and alternatives → source or run IDs → decision → limitations and retest trigger. Keep a proposed design separate from an accepted hardware result.
