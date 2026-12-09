# Temporary stroke editor

The normal editor below has no vendor dependency. The private [direct BOOX pen build](direct-pen.md) uses the same Sketchbook package and named editor; no menu switch is needed. The optional [BOOX editor lab](boox-preview.md) tests a firmware-owned preview with this same editable page; it is a separate app, not an update.

### Two-minute pen test

To install without a terminal, copy the editor debug APK to the tablet and open it in the file manager. If Android refuses an update, stop rather than uninstalling or clearing the existing editor.

Open **Sketchfield** (the black ink S on white), not **Sketchfield Probe** or **Sketchfield Pen Lab**. This is the prototype editor. **Use test marks only, not real notes.**

1. In **Sketchbook**, tap **New**, enter a name, then tap **Create**. The top bar says **Use nib**. Draw two separate lines with the pen. A finger should leave no ink.
2. Sweep across one line with the pen eraser, or hold the pen’s primary button **before contact** and sweep with the nib. If the pen reports neither signal, tap the dedicated **Eraser** button, then tap a brush after the sweep. The whole line should be gone at lift. Use **Undo** (curved arrow) to restore it.
3. Pan away or pinch with two fingers. Choose **⋯ → Overview** to fit the marks.
4. Wait for **Saved**, press Back to return to Sketchbook, then tap the sketch's title to reopen it. The lines should still be there; choose **⋯ → Overview** if they're out of view. If saving fails, tap **Save failed / Retry** and wait for **Saved** before leaving.

### Sketchbook: named test sketches

A cold launch of the generic app opens Sketchbook with the ink mark and a **+** button for **New sketch**. **Import backup…** is in the top **⋯** menu. The editor shows the title and **Test only** in its existing control strip. Use Back or **More actions → Return to Sketchbook** after **Saved**. Home leaves the current screen in the Android task; opening the app again can resume it.

To visit an earlier test sheet, choose **More actions → Open original test sheet** from Sketchbook. In the original, **More actions → Open test copy** opens the recovered sheet. Back from the copy returns to the original, then Back returns to Sketchbook. Launching Sketchbook does not open, write, or migrate either test sheet.

#### Correct a sketch name

In Sketchbook, choose **⋯ → Rename** beside a drawing or folder. The dialog starts with the current name. Edit it and tap **Rename**, or tap **Cancel** to keep the old name. Tap the title itself to open the sketch. Rename uses the same title rules as New: a trimmed, nonempty name of up to 32 UTF-16 code units.

Use the sketch row’s **⋯ → Duplicate…** to open an independent copy of the saved drawing and last view in the same folder. **Pin to top** keeps a sketch above unpinned sketches within that folder.

Use Sketchbook’s **⋯ → New folder…** to create a folder at the current location. Open a folder by tapping its name; use the Up arrow or Back to return to its parent. New drawings and restored backups go in the current folder. To move a drawing, use its **⋯ → Move to folder…** and select a destination. Folder names and drawing locations are local to this installation, not part of a portable drawing backup.

Use the folder-panel icon to show or hide the sidebar of top-level folders. On a narrow screen it opens a folder menu instead. Inside a folder, open subfolders in the main list. The **Previews** and **Index** icons sit beside the folder name: Previews shows thumbnails fitted independently of the last editor view, and Index shows names only. Sketchbook remembers both preferences.

Choose **All drawings** to include drawings from every folder. Use its search icon to find drawings by name or folder path. The sort icon offers **Recent edits**, **Name A–Z**, and **Name Z–A**. Recent edits uses the saved ink file’s modification time, not the title or last view. **Group by project** groups by top-level folder and keeps the selected sort within each group. Grouped rows show only the path below that project; ungrouped rows show the full path. Pins stay first in their list or group.

Returning from a drawing keeps it in view, even if a save moves it in **Recent edits**. The **New sketch** dialog shows where the drawing will be saved: the current folder, or Top level from **All drawings**.

The UI uses [Geist Sans v1.800](https://github.com/google/fonts/tree/87a44ad3d4535f7b3a5a715a08e8944f144afd06/ofl/geist), bundled with its [SIL Open Font License](src/main/assets/licenses/geist-OFL.txt). The typography uses 400 for names and supporting text, and 600 for folder headings, the active folder, and text controls.

Wait for **Saved** and return from the editor before renaming. If a picker is open, finish or cancel it; if a transfer is still running, wait for it to finish. The sketchbook worker atomically replaces only the title in the same UUID directory. The ink, Saved revision, remembered view and backup bytes do not change. If the title cannot be saved, the old name stays. Reopen Sketchbook and try Rename again.

#### Return to the same part of a sketch

1. Pan away from the origin, pinch to zoom, and draw a test mark. Wait for **Saved**, then press Back or choose **More actions → Return to Sketchbook**.
2. Give a second sketch a different view and return. Restart Sketchfield and reopen both entries from Sketchbook. Each opens at its own last center and zoom, using the current drawing area. Use **Overview** to find ink outside the view.

A deliberate return queues one best-effort update of the world center and scale for that sketch's private UUID. The worker reads it on open, and the editor applies it to the laid-out sheet before enabling drawing. New sketches and restored copies start at 1× at the origin, as do entries with missing or unusable view data. This local view does not change **Saved**, the ink checkpoint, or the editable backup. A fresh visit still starts with no Undo/Redo history.

Pressing Home or leaving for a picker does not record a new view. If the Activity is recreated, it does not preserve changes to the view since the last deliberate return. A process kill before returning, or before the queued write completes, can leave the previous view in place. The original and recovered editors do not remember a view.

#### Erase with an ordinary nib

1. In a named sketch, draw two separate strokes. Tap **Eraser** in the toolbar. Its outline marks it as active, and the Drawing tool menu shows it as checked. **Test only · Eraser** stays visible after the menu closes.
2. Sweep across just one stroke with the nib, without pressing a button. The whole stroke is hidden during the sweep and removed at lift. The other stroke stays. Tap **Undo** once to restore the erased stroke and wait for **Saved**.
3. Tap the eraser icon, choose **Pen**, and draw again. One finger on the sheet makes no edits in either tool.

The choice applies at the next nib contact and does not save anything. Recreation of the current editor keeps the choice as UI state only. A new visit from the list starts in Pen. A flipped eraser tip or a primary button held before contact still erases without a menu change.

#### Lines, shapes and navigation

- Tap **Drawing tool → Line**, then drag between the endpoints. The draft stays straight while you move the nib. Lift to save one ordinary editable ink stroke. The existing pen button or eraser tip still erases.
- For freehand cleanup, choose **Pen** and enable **Recognize shapes on pen hold** in the Drawing tool menu. Draw a line, a closed rectangle, or a closed ellipse. Hold the nib still for about half a second to preview the fit. Lift to accept, or keep moving to return to freehand. An ordinary lift or a low-confidence fit leaves the original ink alone. Undo first restores the exact freehand samples; a second Undo removes them. That extra Undo step is session history, not part of a backup or a reopened sketch.
- Twist two fingers to rotate around their midpoint. You can pan and pinch in the same gesture. Rotation changes the view only, and **Overview** resets the angle as it fits the ink. Returning to Sketchbook remembers the angle with the view center and zoom.
- Tap twice with two fingers to Undo once. Lift both fingers between taps. Dragging, pinching, twisting, and contact with the pen cancel a pending double tap. The toolbar Undo button remains available.

Line and hold recognition use Android preview in this prototype, even on the optional BOOX build. Ordinary Pen with recognition off can still use direct BOOX ink. The `shape-tools` Sketchbook check exercises the real toolbar, composed pixels, rotation, the two-finger shortcut, exact saved freehand Undo/Redo, and rotated erase and reopen on a disposable API 31 emulator.

#### Pen thickness and partial erase

Tap the stroke sample or color swatch beside the brush strip. Drag the width slider to one of its three stops: **Thin ink**, **Medium ink**, or **Thick ink**. The sample beside it updates while you drag and uses the active brush and color at a fixed reference pressure, independent of canvas zoom. This sets the width of future Pen and Line strokes and remembers your choice for the next visit. Earlier strokes keep their widths. All presets use pressure, and Medium keeps the earlier brush widths. The optional BOOX path requests the selected width; confirm that Thin and Thick match Android's final ink on the tablet.

Choose **Partial eraser** to cut only the ink under the sweep. **Eraser** still removes whole strokes. Lift to commit one cut; a cancel restores the preview, and one Undo restores all original marks from that sweep. The two sides of a cut keep their original painter order and reopen with the gap intact.

The `brush-cut` emulator check covers white editor and status bar chrome, dark status icons, a thick pressure stroke, and partial-erase preview, cancel, Undo/Redo and SQLite reopen. It does not measure physical E Ink contrast or BOOX redraw timing.

#### Stroke styles and colors

Tap **Pressure pen**, **Fineliner**, **Highlighter**, or **Pencil (trial)** directly in the brush strip. The brush strip is on the left. The sketch name, other actions, and save status are grouped on the right. At narrow widths the brush strip sits above those controls so touch targets stay 48 dp. The swatch opens the same popover as the width control. When there is room, the slider and horizontal palette sit side by side. Color choices are black, gray, blue, red, green, and yellow. Tap a color to apply it and close the popover, or tap outside to close without drawing. Style, color, and thickness are independent settings. They apply to the next Pen or Line stroke, and changing them does not restyle existing strokes.

Fineliner keeps the selected width at all pressures. Highlighter is translucent: overlapping parts of one pass have the same opacity, but a second stroke can darken the overlap. Pencil uses a fixed width and gets darker with pressure; it has no texture. PNG export uses the same brush rules as the sheet.

Pressure pen and Fineliner use the BOOX fast-ink path in every selected color when eligible. On supported generic Android devices they can instead use the AndroidX front buffer. Highlighter and Pencil use an incremental Android preview: only new marks are added to a bounded transparent draft, so opacity still matches the saved stroke. The `styles-colors` emulator check verifies rendered color, width, overlap, and reopen. The BOOX check verifies the color sent to the SDK and the final Android pixels; it cannot verify the panel's live color, width, or latency.

#### Back up or restore a named sketch

To back up a named sketch as editable test data:

1. Open the sketch, wait for **Saved**, then choose **More actions → Export Saved r…**. In the system picker, choose a new file. Wait for **Verified backup**.
2. Return to Sketchbook and choose **⋯ → Import backup…**. Enter a distinct sketch name, choose **Choose backup…**, then select the file. After **Restored r…** the new title appears in the list. Tap it to edit the copy. The source sketch and backup stay unchanged.

New and Restore use incremental SQLite in a fresh private `no_backup/sketchbook-preview/<UUID>/` slot. The UUID, not the title, selects the slot. The worker first commits and closes `sheet.db`, then atomically publishes the validated display name in `title.sqlite-v1`. That file also identifies the backend. A missing or unreadable database for that entry fails to open; it is not a new blank checkpoint. Older named entries with `title` stay on their checkpoints, as do the original and recovered slots. There is no automatic migration. Rename preserves the publication's backend.

New opens at revision zero with **Use nib**. One ordered sketchbook worker retains the SQLite handle through the named visit. On the actual primary connection it requires rollback journal **DELETE** and `synchronous=EXTRA`; it does not use WAL. A save applies the contiguous pending edits, including Undo and Redo, and updates the revision and allocator in one outer transaction. Only successful commit produces a receipt. The queue includes work awaiting receipts and stops admitting edits at 128 effects or an estimated 32 MiB of changed records, enough for one sweep or Undo across a full Draft 0 sketch when the queue is empty. A refused edit leaves the ink and history unchanged.

One named session stays bound to its slot until it can be released. A blank sketch or settled open failure can return immediately. If an edit is pending, Back stays on the sheet until **Saved**; then press Back again. If saving fails, follow the **Retry** receipt before returning. Release queues the view update and handle close before another open. Rotation or going to the background does not redirect a pending save.

Export retains the ID and selected Saved revision across picker recreation. The sketchbook worker captures an owned snapshot from the published checkpoint or at the exact revision in a SQLite transaction. It ends the transaction before PNG encoding or any provider stream on the transfer worker. Both named exports refuse a stale revision or a sketch above the Draft 0 limits (20,000 strokes, 1,000,000 samples) before accessing the destination. The editable backup uses the [same temporary picker grant, codec and read-back](backup/README.md#which-revision-is-safe-to-use) as the original sheet.

Restore validates and closes the backup on the transfer worker before asking the sketchbook worker to seed and publish an independent SQLite slot. Without its published title it does not appear in the list. The list refreshes on completion or the next visit; the restore never opens an editor by itself.

#### Export the view as a PNG

1. Open a named sketch and wait for **Saved**. Pan and pinch to frame the part you want to share.
2. Choose **More actions → Export view as PNG…** and save to a new `.png` file in Android's Create Document picker. Open or share that file from your file manager. Use **Export Saved r…** instead if you need an editable backup.

The PNG is the drawing area at the moment you choose the action: white paper, visible images and committed ink, clipped to that view. It excludes the toolbar, selection handles, unfinished strokes, and pending erase or image placement previews. It uses the drawing area's pixel size without enlargement; above 2048 pixels on the longest edge it scales down, rounding the aspect ratio to the nearest output pixel. It does not export the entire canvas.

The selection keeps the sketch ID, exact Saved revision, area size and camera through picker recreation. The transfer worker uses only the saved snapshot for that selection and refuses an unusable area before opening provider streams. It checks the destination is empty before opening for write. **PNG written** means encoding and stream close succeeded, not that the app verified read-back or that the provider made the data durable. The emptiness check and write are not an atomic provider operation. A failed write may leave a partial file; retry with a new file. Export does not wait for a submitted frame or imply panel visibility.

**Layers:** Tap the **Layers** button (stacked sheets) in the editor toolbar. The panel drops down from the button without resizing the canvas. Tap outside it or tap Close to dismiss. The top row is the top of the drawing. Tap a name to choose where ink and images go; a dark marker shows the active layer. Use the eye and lock buttons to hide or lock a layer, and the row’s **⋯** to rename, reorder, or delete it. The eraser edits only the active layer. Hidden and locked layers cannot be edited. Layer changes use the same Undo and save workflow as ink. Duplicate and editable backup keep the entire stack; the preview, Overview and PNG export show only visible layers. There is no special reference or image layer.

#### Paste or insert an image and annotate it

1. Choose the destination in **Layers**. Choose **More actions → Paste image** after copying an image in another Android app. If that app only copies text or a link, download or save the image and use **More actions → Insert image…** to select it in Android’s file picker.
2. The image starts selected, centered and fitted in the current view. Drag it to move it or drag its bottom-right handle to resize it without changing its proportions. Each completed drag is one Undo step. You can select it again with **More actions → Edit images**, or remove it with **Delete selected image** while selected.
3. Tap the drawing tool or **More actions → Done editing images** to annotate. Ink on a layer paints over its images. Use a higher layer if you want to hide or lock the image separately from the annotation. A hidden, locked or missing destination is refused; Sketchfield does not switch layers for you.
4. Wait for **Saved**. Duplicate and editable backup include the image and original pen samples. A PNG is a flat export of the current view, not an editable copy.

The prototype embeds at most eight images per sketch. Each imported image is normalized to a PNG of up to 1,024 pixels on either edge and 1 MiB; complex images may be scaled down further. The editor may also ask you to reopen to clear image Undo history after many replacements. Sketchfield does not keep the source URI or need any permission to read it after the image is saved.

Native and front-buffer ink can draw on the top visible layer. Android composites drafts below higher layers, including their images. Image placement uses Android input, and the opt-in retained BOOX underlay stays limited to single visible layers without images. The usual ink path is still available when eligible. The `images` and `images-reopen` checks exercise clipboard, picker, placement, composed pixels and editable copies on a disposable API 31 emulator. No physical BOOX pen-feel, ghosting or latency measurement was made.

**Limits:** use test marks only. The editable backup is a prototype format, not interchange v1. The app still reads and writes Draft 0 for medium-width, uncut black Pressure pen ink. Thickness presets and cut contours alone use Draft 1. Other stroke styles or colors use Draft 2. A non-default layer stack uses Draft 3. Embedded images use Draft 4 in checkpoints and editable backups. Older builds do not understand the new records; don't downgrade sketches that use the new tools. There is no delete or bulk move. Folders can be created and renamed, but not moved. Duplicate titles are possible; use distinct names to tell the rows apart. A process kill can still lose unacknowledged ink. This is not evidence of power-loss survival, a tablet trial, or a change to the [Phase 0b gate](../../docs/roadmap.md#increments-and-exit-evidence). The separate BOOX editor lab has no Sketchbook entry; the direct BOOX pen build does.

#### Repeat the Sketchbook check

From the committed source with the pinned build cache, build both generic APKs in a fresh archive. The flag selects only the [Sketchbook test runner](src/androidTestDebug/java/org/sketchfield/prototype/editor/SketchbookCheck.kt); the ordinary test runner stays the default without it.

```sh
scratch=$(mktemp -d)
git archive HEAD | tar -xf - -C "$scratch"
cd "$scratch"
./scripts/lab-build --offline -PsketchbookCheck=true :core:test :prototypes:editor:lintDebug \
  :prototypes:editor:assembleDebug :prototypes:editor:assembleDebugAndroidTest
```

Use the [offline API 31/KVM setup](checkpoint/README.md#repeat-on-a-disposable-avd) with a **fresh** disposable AVD. In its final `docker exec`, run this instead of the cost check. Use the private adb server inside that container, not host adb. The test uses scratch sketches under the prototype package; do not clear app data to repeat it on another device.

```bash
set -euo pipefail
d=(adb -H 127.0.0.1 -P 5037 -s emulator-5554)
[[ $("${d[@]}" emu avd name | tr -d '\r' | head -1) == "${AVD_NAME:?}" ]]
"${d[@]}" install prototypes/editor/build/outputs/apk/debug/editor-debug.apk
"${d[@]}" install prototypes/editor/build/outputs/apk/androidTest/debug/editor-debug-androidTest.apk
app=org.sketchfield.prototype.editor
for check in named-backup named-backup-reopen; do
  "${d[@]}" shell am force-stop "$app"
  if "${d[@]}" shell pidof "$app"; then echo 'Target process still alive' >&2; exit 1; fi
  if [[ $check == last-view-reopen ]]; then "${d[@]}" shell wm size 660x1120; fi
  result=$(timeout 110 "${d[@]}" shell am instrument -w -e check "$check" "$app.test/$app.SketchbookCheck")
  printf '%s\n' "$result"
  grep -q '^PASS:' <<< "$result"
done
```

The two phases above are one smoke workflow. Both enter through the package's only MAIN/LAUNCHER activity. They check New, erase/Undo/Redo, Home and launcher resume, Back, Rename, both exports, independent Restore as new, and cold reopen. They also check the legacy named layout and the explicit original/recovered route without changing either test checkpoint. Use 720 × 1280 at 240 dpi; keep data between the phases and check that the PASS PIDs differ.

For just Rename, run `rename` then `rename-reopen` in the loop on one fresh disposable AVD. To include the list and named backup regressions, use `draw reopen rename rename-reopen named-backup named-backup-reopen`. Start at 720 × 1280 and 240 dpi. Keep the app data between phases; the two Rename PASS lines should report different PIDs.

For just the remembered-view check, run `last-view` then `last-view-reopen` on the same disposable AVD. Start at 720 × 1280 and 240 dpi. The resize before the cold open checks centering on a different sheet size; the two PASS lines should report different PIDs.

For just the Pen/Eraser check, set the loop to `nib-tools`. It checks the Drawing tool button's accessible current-tool label, the checked menu choice, and stable toolbar and sheet bounds while switching tools, saving and recreating the editor. On the same disposable AVD at 240 dpi, use `"${d[@]}" shell wm size 480x960` and `"${d[@]}" shell settings put system font_scale 2.0` to repeat at 320 dp / 2× text. To check the native tip and switch, build without `-PsketchbookCheck=true` and run the [ordinary `redraw` check](#build-and-repeat-the-check) on the private AVD.

**Observed 2026-12-03, named-list baseline (`8cdab71`):** one offline API 31 x86_64/KVM AVD (`SE1A.220826.006.A1/10064458`, cached image `e4bd9fca37a3`, 720 × 1280, 240 dpi). The check created **Hinge / north** and **Bracket west** via the actual list and name dialog. It drew a line and a separate dot with Android stylus events. On the first lift the test called Back from the **Not saved** notification before the posted capture could run. The editor stayed open and later displayed **Saved**. After return, both sketches showed their own title and mark, not the other mark, in composed screen pixels. The same checks passed after force-stop, with no prototype PID before reopen and a different PID after launch. The original stayed blank while the named sketches changed. The titles, single control strip and list/open/return targets also passed the cold check at 320 dp / 2× text on the same AVD.

The existing original-and-recovered [backup check](backup/README.md#repeat) passed through the real system pickers, including an editable restore and a cold reopen of both slots. Offline host tests and both debug lint tasks passed (zero errors); the cached BOOX APK built but was not installed. Local logs and APK hashes are in ignored `captures/sketchbook-preview-4101789-5GPTDc/` (`tested-avd-*.log`, `tested-cold-pids.log`, `tested-offline-build.log`, `tested-boox-build.log`, `tested-apks.sha256`).

**Drawing tool button, 2026-12-03:** The generic `nib-tools` check passed on the pinned API 31 AVD at 480 dp / 1× and 320 dp / 2× text. The four 48 dp targets, receipt and sheet kept their bounds through both tool choices and recreation. The combined `named-backup` / `named-backup-reopen` smoke passed on a fresh repeat; the first run stopped on an Android document-picker accessibility click before export. In the opt-in BOOX build, `FastInkCheck` opened the real Drawing tool popup during injected direct ink. It verified that the active draft was discarded, no input committed while the popup was open, and a new contact worked after dismissal. This tests Android behavior with a recording SDK edge, not visible ink on a BOOX panel.

**Nib-tools baseline, 2026-12-03 (before the dedicated Drawing tool button):** `nib-tools` passed at 480 dp / 1× and 320 dp / 2× text on one pinned API 31 AVD. The real More menu showed exactly one checked tool. A one-finger sweep made no edit. With Eraser selected, the ordinary stylus preview hid only stroke 1. Cancel brought it back, and a completed sweep removed it at Saved r3. One Undo saved both strokes at r4 with their exact IDs, order and samples. Selecting Pen preserved Redo, the panned viewport, the receipt and checkpoint bytes; the next mark saved at r5. Eraser and its label survived Activity recreation, but a new visit to the same sketch started in Pen. Neither mode nor saving moved the sheet, receipt or three 48 dp targets. The title, including Eraser, wrapped without clipping at large text. The ordinary `redraw` check also passed (native eraser, primary switch, Undo/Redo and pointer routing). Offline host, build and lint checks passed, including a cached BOOX build that was not installed. Logs and hashes are in ignored `captures/sketchbook-nib-tools-b88c121-Us0EeB/`.

**Named backup check, 2026-12-03:** on the same pinned API 31 profile in a new isolated AVD, **Panel / east** and **Tray west** both reached Saved r3 with different ink. The system pickers returned across Activity recreation. The backup and **Panel spare** checkpoint matched precisely the selected r3 of **Panel / east** (visible ID 1, next ID 3), not the other r3 or the source's later r4. Cancel added no entry. A new mark on **Panel spare** used ID 3 without changing the source, the other sketch or the backup. Source and copy reopened in a new process with different ink at r4, next ID 4, including at 320 dp / 2× text. The original/recovered picker and cold reopen checks passed separately. This is one synthetic provider, not a device or format compatibility trial. Local logs and APK hashes are in ignored `captures/sketchbook-backup-8cdab71-Xf4xbp/`.

**PNG check, 2026-12-03:** `view-png` used the real system picker on the same pinned API 31 profile with the test provider. At Saved r5, the check panned and pinched to 2× at world (80, 60), canceled once, then saved through Activity recreation. It decoded a 720 × 1019 opaque PNG via the picker grant. The clipped edge crossing, thin and thick parts of the pressure stroke, round cap and isolated dot were present. The rest of the drawing area was white, with no toolbar, offscreen dot, undone mark or ink from the other r5 sketch. Both checkpoints were byte-identical after export, and the selected sketch's revision and Undo/Redo were unchanged. `named-backup`, `named-backup-reopen`, `backup-roundtrip` and `backup-reopen` passed on the same isolated AVD. To repeat only these export checks, use these five phases in the loop above. Logs and the synthetic PNG are in ignored `captures/sketchbook-png-0c6e8c3-4xQtyC/evidence/`, separate from the staged APKs.

**Last-view check, 2026-12-03:** the pinned API 31 AVD reopened two off-origin Saved r1 marks at their own zooms (2× and 4×). Both appeared at the expected sheet positions after force-stop and resize from a 720 × 1019 drawing area to 660 × 859. The checkpoints were byte-identical, and pan did not change the revision or Undo. The picker backup matched the source bytes; its restored copy started at 1× at the origin, and Overview found the offscreen mark without editing. All phases above passed. Local logs and APK hashes are in ignored `captures/sketchbook-last-view-de3de51-jnPY7e/`.

**Rename check, 2026-12-03:** one offline API 31 x86_64/KVM AVD (`SE1A.220826.006.A1/10064458`, cached image `e4bd9fca37a3`, 720 × 1280, 240 dpi). The two labeled 48 dp targets did not overlap. Cancel kept **Rail / west**. A second visit to the prefilled dialog renamed it to **A / rail** without adding a directory or changing its UUID, Saved r1 checkpoint, or remembered 2× view. After force-stop (PID 3013 → 3104), both sketches showed their distinct marks at their saved views. **Bracket jig** and its files were unchanged; the system picker backup exactly matched **A / rail**'s pre-rename r1. The existing list and named backup/restore checks passed. Pinned offline build, host tests and lint passed with zero lint errors. Logs and APK hashes are in ignored `captures/sketchbook-rename-2186b38-608sGE/evidence/` (`*-final.log`, `tested-apks-final.sha256`). This covers process reopen and the synthetic provider, not power loss or a tablet.

**Integrated SQLite smoke, 2026-12-03:** the normal generic APK ran the two phases above on one isolated API 31 x86_64/KVM AVD (`SE1A.220826.006.A1/10064458`, 720 × 1280 at 240 dpi). The actual primary reported SQLite 3.32.2, `journal=delete`, `synchronous=3` (EXTRA). An ordinary-nib sweep erased two strokes. Undo and Redo saved the expected IDs, painter order, allocator and samples. After Rename, **Panel / east** kept its UUID and exported its exact Saved r6 and a PNG of that view, not the ink in **Tray west** at r6. Restore as new reproduced those r6 bytes in **Panel spare**, with a new UUID and an independent next edit. After force-stop (PID 3952 → 4118), all three SQLite sketches reopened with their recorded ink and allocator; the legacy named checkpoint opened in both phases without changing its title or checkpoint. Offline host tests, lint and packaging passed. The candidate APK, hashes, build, smoke and primary settings logs are in ignored `captures/sketchbook-sqlite-c7ea0f9-qXIvJx/`. This uses the synthetic DocumentsProvider and does not test power loss, hardware writing feel or BOOX firmware.

### Autosave: one private checkpoint per sheet

For the original, recovered and older named checkpoint entries:

- **Open:** editing starts only after the worker checks the app’s private checkpoint (`no_backup/synthetic-sheet/sheet.sf-checkpoint` for the original). No file means a new sheet with the **Use nib** prompt. A valid file restores the marks, painter order and next ID. Activity recreation keeps the same session; a process restart restores the edits’ effects but starts with empty Undo/Redo history. The original and recovered cameras start at the origin at 1×.
- **Edit:** each completed add, nonempty erase, Undo or Redo shows **Not saved**. Only the return from a successful whole-file replacement for the current revision changes it to **Saved**. Saved never includes a pen still down. A preview, cancel, miss, pan, pinch, Overview or idle screen does not request a save.
- **Retry:** **Save failed / Retry** keeps the edited sheet on screen. Keep editing, or tap the failure receipt to save the latest state. If opening fails (including an unknown or truncated file), **Open failed / Retry** leaves editing off. Its Retry reads the file again; it does not reset or overwrite it.
- **Close:** drawing does not wait for storage. Leaving the Activity does not flush it; wait for **Saved** before closing if you need the latest marks on reopen. Process death can lose unacknowledged edits. Autosave is not a power-loss guarantee or a backup. See the [checkpoint tests and limits](checkpoint/README.md).

### Experimental backup: keep the original

From the top-row menu, **Export Saved r…** writes the named revision to a new file through Android’s system picker. **Restore as copy…** fills one empty private recovery slot without switching the sheet under the pen. Use **Open test copy** to draw on it and **Return to original** to get back. Both sketches and the external source remain independent. An occupied slot is never replaced; Undo history is not transferred. See the [backup limits, fixture and emulator check](backup/README.md). This is not public interchange v1.

The sheet recognizes Android `TOOL_TYPE_ERASER` on contact, or `TOOL_TYPE_STYLUS` with `BUTTON_STYLUS_PRIMARY` held at contact. Neither signal needs a menu selection. Pressing or releasing the switch after contact does not change modes. If the pointer's tool type changes before lift, the sheet discards that contact and waits for a new one. Hover, mouse buttons and finger contact never erase. The actual signals from the BOOX pen have not been checked.

This APK (`org.sketchfield.prototype.editor`) depends on [the JVM core](../../core/), not on the control or the BOOX SDK. Navigation moves the camera, not the samples. The default scale is one view pixel per world unit. The world point under the fingers’ old midpoint moves to their new midpoint, even at the 0.125× and 16× zoom limits. Camera position and scale are not edits and do not change ink or its history.

**Overview** centers the current ink in the writable rectangle below the toolbar, after insets and sheet padding. It uses the union of the committed strokes’ existing bounds (including round caps), not just the last viewport. It computes this union only on request; it does not copy samples, change history or write a checkpoint. In named sketches, Undo and Redo sit together on the toolbar; Overview is in **More actions**. The unnamed test sheets retain the control layout with Redo in **More actions**.

Overview leaves at least 5% of the shorter writable side clear at each edge when the zoom range permits. Small drawings, including a single dot, enlarge only up to 16×. If the full extent needs less than 0.125×, Overview centers it at 0.125×: outer marks can stay off-screen, even on both sides of an empty center. Empty sheet, no usable layout, or nib/eraser still down: leave the camera alone. Lift and tap again; there is no queued fit or animated flight.

Exactly two fingers navigate. A third pauses navigation; the two that remain start from their own positions. If the fingers were or are at most one pixel apart, their midpoint can pan without changing scale. Pen or pen-eraser contact freezes the camera. Lift all resting fingers before starting a fresh navigation gesture.

- **Nib:** preview the current samples. At lift, snapshot them once for replay in painter order. Nominal pressure 0–1 gives widths of 2–6 world units; width is clamped, stored pressure is not.
- **Eraser:** sweep a radius of 8 **view pixels** between successive positions. At contact, convert that radius to world units (`8 / scale`) and test against the same ink widths used for drawing. Hide hit strokes immediately, but remove them from the document only at lift. Cancellation brings them back. Neither a canceled gesture nor a miss clears Redo.

## Build and repeat the check

From the repository root, with the [pinned lab environment](../../CONTRIBUTING.md) and its build cache warmed:

```sh
./scripts/lab-build --offline :core:test :prototypes:editor:lintDebug :prototypes:editor:assembleDebug \
  :prototypes:editor:assembleDebugAndroidTest
```

The runnable APK is `prototypes/editor/build/outputs/apk/debug/editor-debug.apk`. The JVM tests cover brush replay, swept geometry, and undo/redo of the original stroke objects in painter order. The default `./scripts/lab-build` still checks the measured control.

For the UI check, **start and unlock your own disposable AVD**. Set `SERIAL` to its exact `emulator-PORT` and `AVD_NAME` to its name. Skip this step if you do not own an available emulator. With host `adb` on PATH:

```sh
prototypes/editor/check-emulator "${SERIAL:?set the disposable emulator serial}" "${AVD_NAME:?set its AVD name}" && \
  adb -s "$SERIAL" shell am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER \
    -f 0x10200000 -p org.sketchfield.prototype.editor
```

The check verifies the AVD name before installing the APKs. It draws, pans, and injects an eraser sweep with just two off-ink contact positions. Screen pixels must show both lines and one dot erased, a nearby dot intact, one-step Undo/Redo, and ordinary nib drawing after erase. It also checks cancellation, a miss at the pre-pan position, and switch-at-contact behavior. An exact mixed-pointer batch delivered to the displayed sheet exercises history and palm suppression. Screenshots stay in memory. Expect `PASS: pen erase, undo/redo, pan and return to nib`.

### Repeat the anchored zoom check

Use the [offline API 31/KVM AVD setup](checkpoint/README.md#repeat-on-a-disposable-avd) with a fresh AVD name. In its final `docker exec`, run these checks **instead of** `checkpoint-cost` inside that isolated container:

```sh
SERIAL=emulator-5554
prototypes/editor/check-emulator "$SERIAL" "${AVD_NAME:?}" zoom || exit 1
# Relevant regressions; omit the opt-in save/cold-start timing loops.
for check in redraw replay checkpoint backup; do
  prototypes/editor/check-emulator "$SERIAL" "$AVD_NAME" "$check" || exit 1
done
```

**Observed at `3a61d3c`, API 31 x86_64/KVM, cached image `e4bd9fca37a3`:** the [zoom check](src/androidTest/java/org/sketchfield/prototype/editor/ZoomUi.kt) moved a marked crossing to a new midpoint at 2×. Composed screen pixels showed new nib ink there, an eraser miss at the old position, and a hit at the new one. One Undo restored the original stroke IDs, order and samples; flipping back to the nib drew again. A resting palm did not move the sheet. Navigation alone kept Redo, the Saved revision, checkpoint and exported bytes unchanged.

The [JVM transform tests](../../core/src/test/kotlin/org/sketchfield/core/canvas/TwoFingerNavigationTest.kt) check both clamps, pointer changes, tiny spans and cancellation. At origins ±10⁹ the anchor stayed within 0.01 view pixel over 1,024 pinch/return cycles. These are geometry and emulator checks, not measurements of physical pen latency or E Ink refresh.

### Repeat the Overview check

Build both APKs as above. In the [named, offline API 31 AVD](checkpoint/README.md#repeat-on-a-disposable-avd), replace the cost run with:

```sh
prototypes/editor/check-emulator emulator-5554 "${AVD_NAME:?}" overview
```

The [screen check](src/androidTest/java/org/sketchfield/prototype/editor/OverviewUi.kt) draws a thick dot left of the origin and two lines, then pinches and pans to a pixel-checked blank sheet. It taps the button by its accessibility bounds and locates all three marks from the composed pixels, including their margins with asymmetric test padding. It erases the dot there and checks that Undo restores its original ID, samples and painter position. Overview during pen/eraser contact, retained Redo, the Saved revision, checkpoint bytes and exported bytes are checked separately. The [JVM cases](../../core/src/test/kotlin/org/sketchfield/core/canvas/OverviewTest.kt) cover empty/invalid layout, dots, off-origin caps at ±10⁹, erased/undone ink and both scale limits.

### Compact toolbar: measured Android layout

**Test only** and **Test copy** stay visible. An ink sample alone cannot identify a recovered copy or tell whether a pen is attached. **Use nib** is the prompt for a new editable sheet, not a hardware indicator. The BOOX lab appends its existing backend label without replacing the sheet identity. In a narrow window at large text sizes, the identity moves above the single strip of icons so the receipt has room for the error and Retry. Both cells reserve their largest label at that width and font size. Longer labels can wrap; the row grows instead of reducing type size. There is no second row of controls.

Same disposable Android 12 API 31 x86_64 AVD, portrait, 240 dpi (1.5 px/dp). Bounds are from the real Views after pre-draw; the sheet starts at the row's bottom. Baseline: `22d04e8`.

| Window width / system text scale | Toolbar before | Toolbar after | More writable height |
| --- | ---: | ---: | ---: |
| 480 dp / 1× | 72 px (48 dp) | 72 px (48 dp) | 0 |
| 320 dp / 1× | 72 px (48 dp) | 72 px (48 dp) | 0 |
| 320 dp / 2× | 163 px (108.7 dp) | 129 px (86 dp) | 34 px (22.7 dp) |

All three icon targets measured 72 × 72 px (48 × 48 dp). At 320 dp / 2× the Retry receipt measured 224 × 106 px (149.3 × 70.7 dp). The checkpoint and Overview checks passed at all three profiles, with no clipped toolbar text or change to action/sheet bounds across open, save, Retry and recovered states. The checkpoint check also passed at a 2.5× emulator override, which forced the receipt to wrap and the row to grow to 205 px; this was not a translation test. To repeat 320 dp / 2× **inside that disposable container only**, set `adb -s emulator-5554 shell wm size 480x960` at 240 dpi and `adb -s emulator-5554 shell settings put system font_scale 2.0`.

The fit icon has a name and tooltip, but neither proves a first-time pen user will recognize it. Test find-my-drawing unprompted before deciding whether it needs a visible **Fit** label. The framework More popup still ellipsizes sufficiently long transfer notices. Keyboard focus and accessibility nodes were checked on the emulator, not TalkBack speech, physical pen exclusion, or E Ink refresh. The optional BOOX lab is 48 dp high at 480 dp / 1× but 178 px (118.7 dp) at 320 dp / 2× to keep the pen-backend label readable alongside the correct test-sheet identity. The canvas gain above is for the generic editor, not that narrow lab layout.

#### Stroke limit receipt

The [host stroke-fence check](checkpoint/README.md#draft-0-stroke-fence-host) establishes when Retry can save. The toolbar shows **Stroke limit** and **Undo or erase, then Retry** when there is room. The narrow line reads **Undo. Retry** to keep the same height at large type. Only **Retry** is underlined; the outlined button only retries. Its accessibility name is “Stroke limit reached. Undo or erase strokes, then retry saving.”

On one offline API 31 x86_64 AVD at 240 dpi, the existing compact APKs at `a0d59ca` and the new generic build gave these pre-draw bounds:

| Width / text scale | Toolbar height, before → after | Sheet top, before → after | Retry target, before → after |
| --- | ---: | ---: | ---: |
| 480 dp / 1× | 72 → 72 px (48 dp) | 135 → 135 px | 117 × 72 → 246 × 72 px |
| 320 dp / 2× | 129 → 129 px (86 dp) | 192 → 192 px | 224 × 106 → 228 × 106 px |

At both sizes, all four checkpoint phases passed. The draw phase also puts a synthetic limit receipt in the real toolbar. It checks the visible copy, polite button name and role, one direct Retry callback, and stable bounds with no clipping. The three icons stayed 48 × 48 dp and Undo stayed available. This step does not hit the storage fence on Android or check spoken TalkBack. The cached BOOX variant compiled the shared UI but was not installed. Local build, display and preservation logs are in ignored `captures/stroke-limit-feedback-6feb8c0/`.

### Checkpoint regression

For the checkpoint UI check, run `prototypes/editor/check-emulator "${SERIAL:?}" "${AVD_NAME:?}" checkpoint`. Four launches use the real editor in fresh processes with a **test-only** private directory. The check records the toolbar, status, controls and writable sheet bounds before and after status changes. Holding the writer lock forces a failed save: the sheet must stay editable, the previous file unchanged, and Retry must be visible in the row. One tap saves the latest edits. The retried edits and Undo must survive a cold reopen. A separate corrupt test copy must block edits; its Retry reads without replacing the checkpoint. More must return keyboard focus on Back and dismiss on a verified outside nib tap without writing a mark. No manual sketch is cleared.

The opt-in [save acknowledgement and cold reopen check](checkpoint/README.md#android-lift-to-saved-and-cold-reopen) measures real nib lifts on W1/W2 and first accepted input over 20 W2 process starts. It is not part of a default build.

## Measure finalized replay

Build both APKs as above. On your **own disposable emulator**, run:

```sh
prototypes/editor/check-emulator "${SERIAL:?}" "${AVD_NAME:?}" replay
```

The [test APK](src/androidTest/java/org/sketchfield/prototype/editor/ReplayCheck.kt) generates the [W1/W2 workload](../../docs/validation.md#proposed-gates) in memory (generator v1, Java `Random` seed 31). W1 has 1,000 immutable strokes and W2 extends the same scene to 10,000. Each has 64 distinct timestamped pressure samples per stroke. At 1 unit/px, both home views show only IDs 1, 11, …, 991 in that order. Two-finger events pan the 512 × 512 sheet from world origin (0, 0) to (256, 0), where it shows none, then back to (0, 0).

| Fixture | SHA-256 of the stroke IDs and sample records |
| --- | --- |
| W1 | `6e6d7228941b05eee74cf09ab796d645a0221a11a8c3bb9f1ad38e52b28896de` |
| W2 | `01f2e692533ac91c58cb6e97704ff88dc9305a1bbe3c2ce8bb910b6308eb4a5a` |

A separate counting Canvas identifies each submitted stroke by its first dot and counts actual `drawLine` calls. For timing, the UI thread draws the real, detached `EditorSheet` into a reusable 512 × 512 bitmap Canvas at each stop. The clock covers `sheet.draw(canvas)`: the document walk, camera subtraction, brush replay, Canvas calls **and synchronous software rasterization**. Fixture setup, audits, touch dispatch and bitmap allocation are outside the clock. After 8 warm-up pan/return loops, the check reports nearest-rank p50/p95 UI-thread CPU and elapsed ms for 30 **return** draws per scene, alternating which scene goes first. It reports the empty stop separately.

Why a bitmap? On the API 31 x86_64 emulator, an initial `RenderNode` recording trial (`489f925`) submitted 10,000 dots and 630,000 segments even at the empty stop. Its repeated baseline did not finish in 33 minutes; there is no recording percentile from that trial. Bitmap draws exercise the same editor traversal through actual Android draw calls with bounded output memory. They do **not** measure HWUI display-list cost, GPU completion, panel latency, or PSS. There is no CI time threshold. Neither emulator check selects a shipping renderer or tests the physical [Phase 0b gate](../../docs/roadmap.md).

### Emulator results: same 100 strokes after return

Full replay (`bdf726f`) vs per-stroke bounds, on the same disposable AVD. Debug APK, Android 12 API 31 x86_64 (`SE1A.220826.006.A1`), Emulator 37.3.10, KVM, two guest cores, Ryzen 9 7900X host. Times are **one app bitmap draw in ms, p50 / p95**, not a frame budget. Each draw still reads every document entry once; the separate Canvas audit counts the dots and segments replayed.

| Replay / scene | Document entries visited | Dots / line segments submitted | UI-thread CPU | Elapsed |
| --- | ---: | ---: | ---: | ---: |
| Full / W1 | 1,000 | 1,000 / 63,000 | 12.203 / 12.472 | 12.215 / 12.488 |
| Full / W2 | 10,000 | 10,000 / 630,000 | 57.234 / 58.859 | 57.281 / 58.920 |
| Bounds / W1 | 1,000 | 100 / 6,300 | 7.624 / 7.697 | 7.624 / 7.712 |
| Bounds / W2 | 10,000 | 100 / 6,300 | 7.715 / 7.805 | 7.715 / 7.814 |

Full replay submitted every ID in order, even at the empty stop (CPU p50/p95 W1 5.063/5.221 ms; W2 50.182/52.087 ms). Now it submits only the same 100 IDs after return and none at the empty stop (W1 0.037/0.038 ms; W2 0.114/0.119 ms). Return-draw CPU p95 went from 4.72× W1 to 1.01× W1. Scanning 10,000 bounds costs little here relative to drawing the visible ink; this result does not justify a grid.

The editor stores each finalized stroke’s world bounds once, padded by the pen’s maximum radius (3 units). It skips disjoint bounds before replay, leaving one extra view pixel for antialiasing. Intersecting bounds can still submit a whole stroke. This replay change did not copy a scene per frame, add an index or change the live pen or eraser path. Erase work is measured separately below. The [clipping check](src/androidTest/java/org/sketchfield/prototype/editor/ReplayClipping.kt) compares pixels against full replay and checks submission order at the origin and at ±10⁹ at 0.25×, 1× and 4×, including edge caps, dots, the one-view-pixel antialias fringe and edits.

**Next measurement:** on the target tablet, trace query and hardware draw submission at the empty and returned stops; record peak PSS and growth after 10 settled pan/returns with one scene loaded at a time. If the empty stop grows costly there, isolate the bounds scan before adding an index. Dense all-visible work and physical pen/panel behavior are separate tests.

### Overview: all-visible replay

Build both APKs as above. In the [isolated cached API 31 AVD](checkpoint/README.md#repeat-on-a-disposable-avd) setup, replace the final `checkpoint-cost` invocation with:

```sh
timeout 3m prototypes/editor/check-emulator emulator-5554 "${AVD_NAME:?}" replay-overview
```

The [check](src/androidTest/java/org/sketchfield/prototype/editor/ReplayOverview.kt) uses the same hashed v1 W1/W2 scenes above (seed 31, 64 samples per stroke). At 512 × 512 px without padding, both unions are 3,017.75 world units wide, so the 25.6 px margin gives an unclamped fit of **0.1526965454 px/unit**. The production Overview camera matched it, and every submitted mark including its round caps fit: the command bounds were (25.60, 233.40)–(486.40, 278.60) on W1 and (25.60, 134.45)–(486.40, 377.55) on W2. A separate counting Canvas checked first-dot IDs in painter order and each segment's endpoints and width. The IDs were 1–1,000 and 1–10,000 at Overview, versus the same 100 home IDs at 1×. Navigation preserved revision, allocator, original sample hash and Undo/Redo, including a redo-only outlier excluded from the fit.

Each fit sample starts at twice the fitted scale; the check verifies that Overview restored the audited camera. **Fit** times `sheet.overview()`: union of cached stroke bounds, camera placement and synchronous navigation cancel/invalidate. **Draw** then times `sheet.draw(canvas)`: View background, bounds scan, brush replay, Canvas calls and synchronous software rasterization. The matched sparse control pans and returns at 1× on a second detached sheet with the same document and bitmap. Touch dispatch, fixture setup, audits, bitmap allocation and reporting are outside both clocks. There is no Activity, storage, accessibility or ADB round trip in the timed path. Per scene: 8 warm-up pairs and 20 scored pairs, alternating Overview-first and sparse-first. Values are nearest-rank p50 / p95 in ms (`Debug.threadCpuTimeNanos` on the UI thread; `System.nanoTime` for elapsed).

**2026-12-02 UTC:** Editor source `a0d59ca` unchanged, pinned offline debug build. One Android 12 API 31 default x86_64 AVD (`SE1A.220826.006.A1/10064458`), Emulator 37.3.10, KVM, SwiftShader, two guest cores / 2,048 MiB on a Ryzen 9 7900X host. App/test APK SHA-256: `8e4910015112958cb4f30b75134c1210afcd78e17a093a2c83fb67e33931e03c` / `92cbe7899a9281cdfcf9f23c2e5e744a3e5926fcae4b8c9cdc686fae952b784d`.

| Scene / phase | Visible / submitted strokes | Dots / segments | UI-thread CPU | Elapsed |
| --- | ---: | ---: | ---: | ---: |
| W1 Overview fit | — | — | 0.016 / 0.019 | 0.017 / 0.020 |
| W1 Overview draw | 1,000 / 1,000 | 1,000 / 63,000 | 26.617 / 26.717 | 26.690 / 27.471 |
| W1 sparse return draw | 100 / 100 | 100 / 6,300 | 7.809 / 7.881 | 7.830 / 7.910 |
| W2 Overview fit | — | — | 0.197 / 0.367 | 0.198 / 0.398 |
| W2 Overview draw | 10,000 / 10,000 | 10,000 / 630,000 | 267.333 / 271.909 | 268.108 / 293.939 |
| W2 sparse return draw | 100 / 100 | 100 / 6,300 | 8.137 / 8.512 | 8.163 / 8.554 |

The fit stayed below 0.4 ms p95 elapsed here. At the same fitted scale, 10× the visible strokes took about 10× the draw CPU; the matched 100-stroke control changed little. The extra work is in the draw, which includes replay and software rasterization, not in fitting the camera. An index cannot skip this visible ink. This is not a timing assertion or a measurement of HWUI, hardware compose/display, PSS or panel response.

#### Fresh command recording: W1 measured, W2 timed out

**2026-12-02 UTC, `80221da` plus a test-only scratch extension:** same pinned offline build and cached API 31 AVD profile. The app APK was byte-identical to the reference above (2,500,612 bytes); the scratch test APK was 243,568 bytes, SHA-256 `535f3efb6ed9aacad81efdcf4a812642eeb61e255db31125cfa2e50c5d47c601`. The extension and run log are kept locally in ignored `build/replay-recording-KT3yyMPn/`. No new CI or default instrumentation loop.

The extension used the same checked fixture hashes, 512 × 512 viewport and audited Overview and 1× return cameras. The separate Canvas audit checked painter order and ink commands; it did not inspect the recording. Both targets ran the same detached `EditorSheet.draw`. The recording clock included `RenderNode.beginRecording`, the draw and `endRecording`. Setup verified the returned `RecordingCanvas` was hardware accelerated. Each measured recording started without a display list and ended with a new one. The test reused one unattached node per scene and discarded each list outside the clock. Node and bitmap creation, camera changes and audits were outside the clocks.

W1 finished 8 warm-up and 20 scored rounds, balancing camera and target order. Nearest-rank p50 / p95 in ms, using `Debug.threadCpuTimeNanos` for UI CPU and `System.nanoTime` for elapsed:

| W1 stop / target | Audited dots / segments | UI-thread CPU | Elapsed |
| --- | ---: | ---: | ---: |
| Overview / bitmap | 1,000 / 63,000 | 26.684 / 27.399 | 26.699 / 27.400 |
| Overview / fresh recording | 1,000 / 63,000 | 1262.020 / 1276.325 | 1263.112 / 1276.362 |
| Sparse return / bitmap | 100 / 6,300 | 7.760 / 7.858 | 7.761 / 7.858 |
| Sparse return / fresh recording | 100 / 6,300 | 10.889 / 14.041 | 10.929 / 14.050 |

W2 passed the same audit (10,000 dots and 630,000 segments at Overview; 100 and 6,300 at return) and recording-target check. The 120 s cap on the whole instrumentation run expired before W2 reported any percentiles. That is not a per-draw time bound. Even without bitmap rasterization, fresh W1 Overview recording cost substantial UI CPU on this emulator. The bitmap result does not bound that cost. This does not isolate traversal from the recording API's work, measure the attached View's display-list lifecycle or frame submission, or predict GPU time, memory use or panel response. It does not select a renderer change.

#### Attached Activity cross-check: W1 only

**2026-12-02 UTC, `cb341a9`:** same cached API 31/KVM/SwiftShader setup and byte-identical generic APK (`8e491001…e39c` above). A scratch test APK restored the checked W1 checkpoint into the real editor Activity and used the real Overview button (`performClick`, not a timed touch). The display override was 512 × 692 at 240 dpi. The attached hardware-accelerated sheet, with no layer override, occupied (0, 135)–(512, 566): **512 × 431 writable pixels**, no padding. Overview changed the home camera from 1× at (0, 0) to **0.1553806644 px/unit** at world origin (−133.69165, −1233.91645). A separate command audit of the sheet verified the ordered 1,000 dots / 63,000 segments at that fit and 100 / 6,300 at the 1× return. The viewport and fit differ from the detached 512 × 512 run; this is not a paired timing comparison.

The empty setup frame committed before each sparse return. The test checked the changed camera and dirty sheet at pre-draw, joined the window's draw to `FrameMetrics.VSYNC_TIMESTAMP` using the Choreographer frame timestamp, and armed the commit callback in that traversal. It did not take the next reported frame as the result. **UI draw** is window `DRAW_DURATION` (elapsed display-list work). **Main CPU** uses `Debug.threadCpuTimeNanos` from the View tree's `OnDraw` notification (before hardware drawing) to a front-of-queue handler after traversal. It is not sheet-only or RenderThread CPU. **Window total** is `TOTAL_DURATION` from intended vsync to Android's frame-completion marker. **Action → commit callback** is elapsed through submission to the swap chain and callback delivery. Neither is time to visible pixels.

One warm-up pair, then three observations per stop (ms in run order, not percentiles):

| W1 stop | UI draw elapsed | Main CPU | Window total | Action → commit callback |
| --- | ---: | ---: | ---: | ---: |
| Sparse return | 0.48 / 0.56 / 0.67 | 0.52 / 0.60 / 0.72 | 166.72 / 156.35 / 148.54 | 171.38 / 171.56 / 163.62 |
| Overview | 1230.04 / 4.27 / 4.19 | 1223.66 / 4.18 / 4.22 | 2646.31 / 1418.20 / 1399.67 | 2661.48 / 1432.85 / 1415.06 |

The second-scale main CPU cost **did occur on an attached Overview frame** (1.30 s in warm-up and 1.22 s in the first scored frame), but did not recur in the last two draws at the same camera. Both still took about 1.4 s to reach the commit callback. These clocks do not explain the change in UI cost or partition the rest of the frame among renderer stages. W2 was not run. Whether the generic renderer suffices for dense Overview on BOOX remains unverified; this does not select a renderer change or measure pen/panel latency. Scratch test patch, runner, APK hashes and log are in ignored `build/replay-attached-JwMkUw/`.

## Measure pen eraser work without a redraw

Drawing and erasing take different paths. The sheet sends each historical and current pen-eraser position in world coordinates to `StrokeEraser.moveTo`. The [JVM check](../../core/src/test/kotlin/org/sketchfield/core/document/EraserWorkloadTest.kt) calls that method on the [same W1/W2 generator](../../tests/fixtures/kotlin/org/sketchfield/fixtures/ReplayScene.kt), with the hashes above checked during setup. Neither the fixture nor its audit is packaged in the editor APK. Run from the repository root:

```sh
./scripts/lab-build --offline :core:test --tests org.sketchfield.core.document.EraserWorkloadTest --rerun
grep 'MOVE' core/build/test-results/test/TEST-org.sketchfield.core.document.EraserWorkloadTest.xml
```

Each pass starts at `(x, 320)` and moves straight to `(x, 24)` in the 512 × 512 home view. Both positions are clear of ink. Only the sweep **between** them can select anything. The check compares preview IDs in painter order with a full exact sweep, then verifies the committed removal and one-step Undo. A separate case checks dots, tangencies, a thick arriving cap and a long crossing at 0 and ±10⁹ units.

Exact **dot / segment tests per MOVE**, full sweep (`9505486`) vs bounds rejection:

| Sparse MOVE | Full W1 | Full W2 | Bounds (W1 and W2) | Selected IDs in painter order (all runs) |
| --- | ---: | ---: | ---: | --- |
| Crossing, x=202 | 1,000 / 62,558 | 10,000 / 629,558 | 9 / 125 | 191, 291, 391, 491, 591, 691, 791, 891, 991 |
| Near miss, x=214.75 | 1,000 / 63,000 | 10,000 / 630,000 | 9 / 567 | none |
| Off ink, x=384 | 1,000 / 63,000 | 10,000 / 630,000 | 0 / 0 | none |

These are calls to the exact swept-segment predicate, not estimates from counting bounds. Each stroke starts with one dot test; replay stops at its first hit. Each full MOVE tested **56,700 off-screen segments on W1 and 623,700 on W2; now it tests zero**. The initial DOWN, audited separately, went from all dots and segments to none in each pass. The counting observer is inlined away on the normal input path.

The eraser checks each stroke's existing immutable ink bounds against the box around **both eraser positions**, expanded by the eraser radius. The box allows a few units in the last place at the combined reach: padding two separate intervals can otherwise reject a tangent that the exact test accepts after rounding. Only disjoint bounds are rejected. In the near miss, nine bounds reach the sweep, but none of the pressure-dependent ink caps do. The exact test still decides selection, not the bounds or the viewport.

| MOVE only, host elapsed ms (p50 / p95) | Full W1 | Full W2 | Bounds W1 | Bounds W2 |
| --- | ---: | ---: | ---: | ---: |
| Crossing | 0.437 / 0.561 | 5.364 / 5.710 | 0.009 / 0.010 | 0.080 / 0.087 |
| Near miss | 0.389 / 0.508 | 5.350 / 5.725 | 0.013 / 0.013 | 0.125 / 0.139 |
| Off ink | 0.401 / 0.756 | 5.803 / 9.030 | 0.001 / 0.002 | 0.020 / 0.021 |

Timing uses the normal, uncounted `moveTo` in a separate run through each pass. The pinned Linux x86-64 OpenJDK 21.0.6 test worker on a Ryzen 9 7900X measures elapsed time with `System.nanoTime` (12 warm-ups, 30 samples per pass and size, alternating W1/W2, nearest ranks). It excludes fixture generation, DOWN, auditing, commit/cancel, Android dispatch and all drawing. Times describe this host; they are not CI thresholds. The per-position scan still visits 1,000 or 10,000 document entries, and long overlapping bounds can still admit a whole stroke. No spatial index was added. Physical erase-to-visible latency and BOOX process memory remain unmeasured.
