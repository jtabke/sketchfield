# Interaction clippings

[Open the visual board](board.html) from a local checkout. It works offline without JavaScript, a server or web fonts. On a repository host that shows HTML as source, use the clips below. The images are **references**, not a proposed skin or evidence of panel performance.

[Try the first drawing session](editor-workspace.html) for the proposed editor row, one-tap Overview and save recovery. This offline storyboard uses sample ink and mock events; it does not draw, save or test the pen.

**Layout choice:** one compact top toolbar is the editor’s only permanent control surface. Keep the full width below it for drawing. Pen presets and secondary tools open on tap, not in a second row, sidebar or bottom bar.

| Clip | Look here in the source | Sketchfield decision this informs |
| --- | --- | --- |
| <img src="clips/01-notebook.png" width="150" alt="Handwritten labels alongside a branching sketch"> | **First mark.** Darwin's [Notebook B sketch](https://commons.wikimedia.org/wiki/File:Darwins_first_tree.jpg) fits a label beside a branch. In BOOX's [Infinite Notes still](https://cdn.shopify.com/s/files/1/0604/6410/3654/files/04_af4c394e-4881-40a5-8467-6a0758967c7c.jpg?v=1756095930), compare the tools down the left edge with the navigator over the drawing at upper right. | **P0 → P1:** keep a clear writable area. Test the boundary: a pen tap on a control must not leave ink underneath it after a pan. |
| <img src="clips/02-pen-options.png" width="150" alt="The same size dots and color swatches in color and grayscale"> | **Tool choice.** Compare the Xournal++ strip with the stroke sample and numeric width in the [Concepts wheel figure](https://cdn.tophatch.com/cms/uploads/image266_1776182238565.png). The [manual, “The Tool Wheel / Bar”](https://concepts.app/en/android/manual/yourworkspace), shows that presets need not stay in a wheel. | **P2:** borrow the sample and width, not the wheel. Try two labeled presets in the Pen menu; show only the active width on the top toolbar when it closes. A grayscale conversion is not a simulation of Kaleido or its refresh modes. |
| <img src="clips/03-selection.png" width="150" alt="Two separate object bounds inside one selection frame"> | **Object editing.** Inspect the [Inkscape multi-object figure](https://inkscape-manuals.readthedocs.io/en/latest/selector-tool.html#id3), then Excalidraw's [spring 2025 demo](https://www.youtube.com/watch?v=gkGMXY0wekg) and [lasso implementation note](https://github.com/excalidraw/excalidraw/pull/9169). The still is **Inkscape**, not Excalidraw. | **P2:** borrow freehand enclosure and clear membership; skip animated trails and small mouse handles. Test “select two, move, undo” beside a third unselected line. |
| <img src="clips/04-return-view.svg" width="150" alt="Sketchfield study of a bench and a saved hinge close-up"> | **Wayfinding.** Apple's [Scene Navigator still](https://ipcdn-web.apple.com/assets/v2/web/3cb15b27-e4e9-4393-89aa-e1a892f40212) shows named views of one Freeform board ([iPad guide](https://support.apple.com/guide/ipad/ipad9c7aadac/ipados)). BOOX describes anchors under [“Notes Made Easier”](https://shop.boox.com/blogs/news/boox-firmware-v4-1-overview-of-new-features-and-upgrades). | **P1:** Overview fits all marks, including ones left of the origin. **P2:** a bookmark restores one camera position and zoom. Neither requires a constantly refreshing minimap. The bench is our study, not an upstream screen. |

**Use at review:** the probe has a static instruction header, not a toolbar. Put a dot just below it, tap inside the header with the pen, then pan away and back. Only the intended dot should remain. Repeat with the product toolbar and live-ink adapter in both orientations and with each hand. Use the [writing-area and usability checks](../validation.md#proposed-gates) to judge the layout without changing the [Phase 0 exit gate](../roadmap.md#increments-and-exit-evidence).

## Clip credits and reuse

Source review: 2026-12-01. The following terms apply to the individual reference files, not to Sketchfield as a whole.

| Local file | Attribution, rights and changes |
| --- | --- |
| [01-notebook.png](clips/01-notebook.png) | Charles Darwin, 1837, [*Darwins first tree.jpg*](https://commons.wikimedia.org/wiki/File:Darwins_first_tree.jpg), public domain per the Commons file record. Cropped to the branch, labels and marginal note; converted to grayscale PNG. |
| [02-pen-options.png](clips/02-pen-options.png) | Roland Lötscher, [*Note taking example xournal++.png*](https://commons.wikimedia.org/wiki/File:Note_taking_example_xournal%2B%2B.png), [CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/). Cropped the toolbar (no exercise content) and placed a grayscale duplicate below it. This adaptation is also CC BY-SA 4.0. |
| [03-selection.png](clips/03-selection.png) | © Inkscape Documentation Authors, *Inkscape Beginners’ Guide*, [original figure](https://gitlab.com/inkscape/inkscape-docs/manuals/-/blob/67a2710d25a1a25826057c9fc191008c3c34844f/Inkscape-Beginners-Guide/source/images/selector_box_select.png). Removed surrounding margin and mouse illustration; colors unchanged. The [guide's license](https://gitlab.com/inkscape/inkscape-docs/manuals/-/blob/67a2710d25a1a25826057c9fc191008c3c34844f/README.md) and this crop are [CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/). |
| [04-return-view.svg](clips/04-return-view.svg) | Original Sketchfield interaction study. No upstream artwork or product UI was traced. Not an implemented screen. |

BOOX, Concepts, Freeform and Excalidraw product media are **links only**. The board does not hotlink them, and none of these clippings belongs in the APK.

**Adding a clip:** record the task, source URL and figure/section, what is visible, what to borrow or reject on E Ink, and one falsifiable user or device check. Include the creator, asset-specific license, changes and review date. If rights are unclear, link to the original instead of committing pixels.
