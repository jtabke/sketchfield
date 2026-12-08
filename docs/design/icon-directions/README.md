# Sketchfield icon directions

[Open the comparison board](index.html) from a local checkout. It shows ten original marks and the original brush S as a control, each on the same 64 px launcher tile and as bare, one-color ink about 28 px across. The board is static and works offline. Its inline SVGs are the editable concept artwork; the artwork uses solid fills, and the board uses the editor’s bundled Geist Sans. Nothing here ships in the APK.

## What the original icon did

At `feat/editor-tool-strip` (`5e4d37c`), the app manifest uses `@mipmap/sketchfield` for both launcher icon entries. The [adaptive icon](../../../prototypes/editor/src/main/res/mipmap-anydpi/sketchfield.xml) sets a white background and uses the black brush S for both the foreground and monochrome layers. The [Sketchbook layout](../../../prototypes/editor/src/main/res/layout/sketchbook.xml) uses the same vector bare in a 48 dp view scaled by 1.35. The mark occupies only the middle of its 108-unit viewport, so the visible ink in that header is about 28 × 30 dp, not 48 dp. Its broad middle holds up in the header, but the tapered brush ends don’t add much at that size, and the S doesn’t say much about the drawing space.

## References and takeaways

| Tradition | Source | What informed the study |
| --- | --- | --- |
| Hand-drawn exhibition identity | [Can Yang, *Positioned Realities* (TYPE01)](https://type-01.com/positioned-realities-can-yang-delivers-an-eclectic-and-subversive-visual-identity/) | Yang describes drawing, digitizing and stylizing a physical gesture. **Inkwake** carries the motion in the silhouette; **Blockprint** uses two broad cuts instead of surface texture. |
| Wayfinding pictograms | [Otl Aicher’s Munich Olympics pictograms (Cooper Hewitt)](https://www.cooperhewitt.org/2017/12/29/faster-higher-stronger/) | A small set of angles and proportions can make an object or action readable without text. **Cut Nib**, **Pivot** and **Wireform** test that approach. |
| Geometric cultural identity | [*Museum of Arts and Design* (Pentagram)](https://www.pentagram.com/work/museum-of-arts-and-design) | The identity draws its geometry from the museum and its site. **Plot** uses a grid to suggest the drawing surface; **SF Ligature** tests a shared structure for the initials. Neither uses MAD’s letterforms. |
| Editorial framing | [*Poster House* (Pentagram)](https://www.pentagram.com/work/poster-house) | Cropped letterforms frame the material rather than fill the center. **Open Field** uses only two corners so the stroke can cross the boundary; **Furrow** tests doing without the frame entirely. |
| Monochrome paper tablet | [reMarkable’s paper tablet range](https://remarkable.com/shop) | The black-and-white Paper Pure is a category reference, not a logo template. **Folio** takes the paper association literally; the whole board tests shape without color. |

The ten SVG designs are new Sketchfield drawings. No reference artwork was copied, traced, or embedded. The original S and the small sort/add cues are from the editor, shown only for comparison and context.

## Selected mark: 05 Open Field

**Open Field** replaces the original S in the [shared editor vector](../../../prototypes/editor/src/main/res/drawable/sketchfield_ink.xml). The corners establish a drawing surface, and the heavier sweep crosses it. Together they say more about Sketchfield than a standalone initial or nib, without requiring color or small details.
Device follow-up: check the Sketchbook header and circular and rounded launcher masks, including a themed icon where supported. The static mockups check small-size shape, not Android mask behavior or E Ink panel performance.
