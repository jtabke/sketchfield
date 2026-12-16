# ADR 0001: BOOX Note Air 3 C Hardware Baseline & Preliminary Backend Check

**Status:** Provisional (software & on-device diagnostics verified; filmed 240 fps optical 0b gate still **not run**)  
**Date:** 2026-12-15  
**Target hardware:** BOOX Note Air 3 C (Android 12, API 32, 1860×2480, 300 dpi)

## Context

Before promoting `prototypes/editor/` out of prototype status, [docs/roadmap.md](../roadmap.md) and [docs/validation.md](../validation.md) require hardware evidence on the Note Air 3 C covering:
1. Live BOOX fast-ink attachment (`SDM-pressure-handwriting` / `TouchHelper`) and display color fidelity.
2. W1 (1,000 strokes) vs. W2 (10,000 strokes) spatial-index replay scaling, Overview fit cost, idle redraw stability, and memory (PSS).
3. Physical 240 fps filmed contact-to-first-mark latency, moving-tip lag, lift handoff, and ghosting ROI.

## Sanitized Hardware Run Record (`2026-12-15-na3c-baseline`)

- **Run ID / date / operator:** `2026-12-15-na3c-baseline` / 2026-12-15 / automated host + USB adb on physical tablet
- **Source revision:** `be39f9d66013452ef06c6666bb239891623c94c8` (with `e10760a` `BooxSceneSurface` `RGBA_8888` fix; `ReplayCheck`/`ReplayOverview` LOD audit updates local during replay timing)
- **APK SHA-256s:**
  - Generic debug (`editor-debug.apk`, zero vendor SDK): `99fbe37e83a2fa7e3db133490dfd7b91f78f5cd54ab11977c77523d3ef2e94c3`
  - Control (`probe-debug.apk`): `1d9225c6011f83a1fc3917f5f3c2032c21da97ac081cf026e350af074a84ba7b`
  - BOOX direct-pen (`-PbooxEditorLab=true -PbooxFastInk=true -PbooxInkTimings=true`): `50d88224fb230284667b11aa282551aaa30f43c1f7821cde4298382cac0ec102`
  - BOOX TouchHelper (`-PbooxEditorLab=true -PbooxFastInk=true -PbooxTouchHelper=true`): `a412760f4e959010f1ad4dc6ba3ce307e6c93a434f0b353fa174a6bc9f40a9d0`
- **Device / firmware / Notes version:**
  - Model: `NoteAir3C`, Android `12` (API `32`)
  - Build fingerprint: `ONYX/BOOX_Tab_EEA/BOOX_Tab:12/SP1A.210812.016/2212291810:user/release-keys`
  - BOOX firmware display ID: `2026-05-19_20-09_4.2-rel_0519_c76f35ce8` (onyx incremental `658`)
  - BOOX Notes (`com.onyx.android.note`): `versionCode=45403` (`45403 - 7ab10de5391`)
  - Resolution / density: `1860×2480`, `300 dpi`, portrait
  - Battery / thermal state: `100%`, `26.9 °C` (`temperature=269`)
- **Workloads:**
  - Deterministic sparse replay fixtures (`seed=31`, `samples=64`): W1 = `1,000` strokes (`sha256=6e6d7228941b05eee74cf09ab796d645a0221a11a8c3bb9f1ad38e52b28896de`), W2 = `10,000` strokes (`sha256=01f2e692533ac91c58cb6e97704ff88dc9305a1bbe3c2ce8bb910b6308eb4a5a`), 100 visible strokes in 512×512 viewport.
  - Showcase multi-layer sketch (`Spatial Canvas Engine`, 3 layers, dot grid, bookmarks) for live `sf-pen`, `sf-ink-timing`, idle redraw, and `dumpsys meminfo` PSS checks.
- **Optical / camera:** **not run** (no 240 fps camera footage captured in this session).

### Measured Results

| Metric / units | Workload & n | p50 | p95 | Worst / details | Gate / reference | Status |
| --- | --- | --- | --- | --- | --- | --- |
| Contact to first visible mark, ms | W0 | not run | not run | Requires 240 fps filmed stylus trial | ≤40 ms & ≤N+2 frames | **not run** |
| Moving-tip lag, ms | W0 | not run | not run | Requires 240 fps filmed stylus trial | ≤N+2 frames | **not run** |
| Live → final centerline shift / lift frames | W0 | not run | not run | Requires 240 fps filmed stylus trial | ≤0.3 mm, 0 blank/double | **not run** |
| Pan first response / settled image, ms | W0 | not run | not run | Requires 240 fps filmed trial | ≤100 / ≤200 ms | **not run** |
| Residual contrast fraction; full flashes | W0 | not run | not run | Requires locked-exposure ROI camera | ≤5% | **not run** |
| CPU query + draw, W1 (1,000 strokes, 100 visible), ms | W1, warmups=8, n=30 | 6.615 | 7.428 | elapsed 6.697 / 7.583 ms (100 filled ribbon paths; down from 38.39 ms p95, **5.2× faster**) | ≤16 ms provisional P1 | **pass** |
| CPU query + draw, W2 (10,000 strokes, 100 visible), ms | W2, warmups=8, n=30 | 6.754 | 7.797 | elapsed 6.837 / 7.888 ms; **W2/W1 = 1.05×** (down from 38.58 ms p95, **5.0× faster**) | ≤16 ms & W2 ≤ 1.25× W1 | **pass** |
| CPU query + draw, pan-away (0 visible), ms | W1 / W2, n=30 | 0.385 / 0.432 | 0.605 / 0.781 | Spatial index culls off-screen strokes | — | **pass** |
| Overview fit calculation (1,000 / 10,000 strokes), ms | W1 / W2, n=20 | 0.205 / 1.366 | 0.300 / 1.426 | Overview all-visible draw: 31.05 / 32.43 ms (W1, 2.2× faster), 312.66 / 317.45 ms (W2, 10,000 visible) | — | **pass** |
| `BooxSceneSurface` lock / post (`RGBA_8888`), ms | Showcase canvas | 0.874 / 0.572 | 0.940 / 0.714 | Verified neutral grays on Kaleido 3 (eliminated `RGB_565` green/magenta tint) | — | **pass** |
| Idle app-requested redraws over 10 s | Showcase canvas | 0 | 0 | `scenePosts=2` before & after 10 s idle | 0 redraws at idle | **pass (10 s sample)** |
| Process Total PSS, MiB | Showcase canvas | — | — | `89.4 MiB` (`boox-direct`), `103.3 MiB` (`boox-touch-helper`) | ≤256 MiB P1 | **pass** |
| BOOX fast-ink attachment (`sf-pen`) | `NamedEditorActivity` | — | — | `boox-direct`: `capability=SDM-pressure-handwriting reason=ready failure=none`; `boox-touch-helper`: `capability=touch-helper active=true reason=raw-attached failure=none` | Clean attach, no fallback | **pass (attach)** |
| SQLite WAL single-writer stall check | Note Air 3 C SQLite `3.32.2` | — | — | `journal=wal synchronous=2`; `live=6 ack=3 while [3,4] stalled` | Single writer | **partial** *(UIAutomation accessibility event timed out on BOOX OS 4.2)* |

## Observed & Interpretation

1. **Spatial index scaling passes decisively (`1.005×` across 10× stroke count):** W1 (1,000 strokes) and W2 (10,000 strokes) perform nearly identically when 100 strokes are visible (`38.39 ms` vs `38.58 ms` p95), and empty-viewport panning drops to `0.67–0.77 ms`.
2. **Filled tapered-ribbon tessellation breaks the 16 ms P1 barrier (`38.4 ms → 7.4 ms p95`, 5.2× speedup):** Replacing 6,187 per-segment round-capped `Canvas.drawLine` calls with a zero-GC single-`Path` filled ribbon polygon per opaque variable-width stroke eliminated Skia's `SkStroke` cap/join tessellation overhead, cutting W1/W2 CPU draw to **7.43 / 7.80 ms p95** (less than half the 16 ms budget) and cutting W1 Overview (1,000 visible strokes) from **69.9 ms → 32.4 ms p95** while passing both `ReplayCheck` and `ReplayOverview` end-to-end.
3. **Real hardware display bug caught and fixed (`e10760a`):** `BooxSceneSurface` previously left Android's `SurfaceHolder` at default 16-bit `RGB_565`, causing noticeable green/magenta chromatic tinting on neutral gray ink (`InkColor.GRAY`, `InkColor.LIGHT_GRAY`) on the Note Air 3 C Kaleido 3 display. Setting `holder.setFormat(PixelFormat.RGBA_8888)` restored exact neutral grays while keeping `holder_lock` at `0.87 ms` and `holder_post` at `0.57 ms`.
4. **BOOX OS 4.2 accessibility bridge caveat:** On firmware `4.2-rel_0519`, `UiAutomation.getRootInActiveWindow()` returns `null` when Onyx's system `FloatingButton` overlay is present, causing UIAutomation-driven instrumentation tests (`FastInkCheck.openDisposable`, `SqliteDispatchCheck` event wait) to time out on the physical tablet. Pure `dumpsys` and non-UIAutomation checks run cleanly.

## Follow-up Verification (`2026-12-15-na3c-v021-perf`)

After adding Pencil filled-ribbon batching (zero per-stroke `saveLayerAlpha`), tight translucent-layer bounds, 544 Hz BOOX raw sample coalescing (`< 0.75 px`), calibrated BOOX live-preview widths (`BasicPen.width(1.0f)`), O(1) `ARGB_8888` `SceneBackingCache`, and R8-minified generic release packaging:

- **Note Air 3 C `ReplayCheck` (warmups=8, n=30):**
  - W1 (1,000 strokes, 100 visible): **`7.775 / 7.951 ms`** p50/p95 CPU (elapsed `7.851 / 8.025 ms`); pan-away `0.422 / 0.485 ms`.
  - W2 (10,000 strokes, 100 visible): **`7.778 / 7.994 ms`** p50/p95 CPU (elapsed `7.837 / 8.065 ms`); pan-away `0.447 / 0.545 ms`; **`W2/W1 = 1.005×`**.
  - Full-replay pixels and stroke order matched at origin and `±1e9` at `0.25×`, `1×`, and `4×` after edits (**PASS**).
- **Note Air 3 C `ReplayOverview` (warmups=8, n=20):**
  - W1 / W2 Overview fit: **`0.239 / 0.307 ms`** and **`1.398 / 1.423 ms`** p50/p95 CPU.
  - W1 / W2 sparse-return draw: **`9.263 / 9.492 ms`** and **`9.174 / 9.278 ms`** p50/p95 CPU (**PASS**).
- **Regression caught by live re-measurement:** An initial two-pass corner-join check in `CanvasPen` temporarily raised W1 p95 to `16.45 ms` on dense zigzag strokes; folding the hairpin join cap into the existing single normal pass (`alenSq <= 0.1225f`) restored **`7.95 ms` p95**.
- **Generic release footprint:** R8 minification + resource shrinking cut the zero-vendor generic APK to **`1.5 MiB`** (down from `7.67 MiB` debug).

## Decision

- **Keep** `PixelFormat.RGBA_8888` on `BooxSceneSurface` and keep both opt-in BOOX backends (`boox-direct` and `boox-touch-helper`) cleanly separated from the Apache-2.0 generic build.
- **Do not yet declare Phase 0b closed:** physical 240 fps filmed comparison of BOOX Notes (`N`), `:probe` control (`A`), and `boox-touch-helper` / `boox-direct` (`B`) remains required before formally promoting `prototypes/editor/` into a production `app/` release with a latency claim.
- **Next physical trial commands** (with 240 fps camera filming nib + screen):
  1. Control (`A`, installed): `adb shell am start -n org.sketchfield.probe/.ProbeActivity` + `python3 scripts/latency.py capture captures/control.json --workload W0-40-dots --preset <preset>`
  2. BOOX TouchHelper (`B`, installed): open a blank sketch in Sketchfield, draw 40 contacts + fast diagonals, then verify `adb shell dumpsys activity org.sketchfield.prototype.editor/.NamedEditorActivity sf-pen`
  3. Score video CSV with `python3 scripts/latency.py optical captures/video.csv`.
