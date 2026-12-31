# Sketchfield repository guide

## Phase 0: keep the control reproducible

[`probe/`](probe/) holds the measured Android control and its tests; [`scripts/`](scripts/) holds the build and latency tools. Leave the probe, its `:probe` tasks and `probe/build/` paths, and the current experiments in place. Keep private captures in the ignored `captures/` directory; share only sanitized [run records](docs/run-record.md).

Use the [roadmap](docs/roadmap.md) to choose work for the current decision gate and the [contributor guide](CONTRIBUTING.md) for build and review checks.

Before finishing any brush, rendering, canvas, or UI change, run `./scripts/dev-verify` (runs static invariants, `:core:test`, `:app:lintDebug`, and when a BOOX device is connected, the 6-brush render/overlap/canvas-move parity gate in `scripts/verify-brush-parity` plus installing `booxFast` in-place).

Before adding a vendor wrapper, UI surface, or gesture handler, consult the [pen-path reuse record](docs/research.md#boox-pen-path-baseline-and-reuse), the [E Ink platform rules](docs/eink-platform.md), and the actual upstream implementation or a suitable library. Establish a baseline, prefer the compatible sequence through the existing adapter, and give each intentional difference a reason and a test.

## Target layout: where new work belongs

These are logical homes, not required Gradle projects. **Platform adapters depend on the product core, not the reverse.** Keep the core, including persistence data and contracts, free of Android and vendor dependencies.

| Home | Responsibility |
| --- | --- |
| `app/` | Product entry point, editor UI and wiring. |
| `core/document/` | Document objects and reversible edits. |
| `core/geometry/`, `core/ink/` | Spatial math and hit tests; stroke samples and brush rules. |
| `core/canvas/` | Viewport transforms, scene queries and damage calculations. |
| `core/persistence/` | Portable records, format versions and storage contracts. |
| `platform/android/` | Android input, rendering and storage adapters. |
| `platform/boox/` | Optional BOOX SDK integration. |
| `prototypes/`, `benchmarks/` | New disposable experiments; repeatable measurement workloads and harnesses. |
| `tests/` | Cross-component fixtures and checks as needed. Keep normal unit tests with the code they test. |
| `docs/product.md`, [`docs/architecture.md`](docs/architecture.md) | Product scope and behavior; technical boundaries and design. |
| `docs/research/`, `docs/decisions/` | Research notes (see the [current survey](docs/research.md)); decisions with evidence and alternatives. |
| [`README.md`](README.md), `AGENTS.md` | Project entry point; repository guidance for workers. |

Add a path when there is real code, an experiment, a fixture or a decision to put there. Do not create duplicate trees or `.gitkeep` placeholders, or move existing work wholesale to match this map.
