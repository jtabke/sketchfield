# Sketchfield Desktop Companion Viewer

A single-file, zero-dependency offline viewer for Sketchfield `.sf-backup` (`SFCP` v0–v7) files and full Sketchbook `.zip` archives.

## Usage

Open [`index.html`](index.html) directly in any modern browser on Linux, macOS, or Windows — no build step, server, or internet connection is required:

1. Drag and drop any `.sf-backup` (from your Syncthing sync folder or manual export) or a full Sketchbook `.zip` archive onto the canvas.
2. Pan by dragging, zoom with the scroll wheel, press `0` to Fit All, toggle individual layer visibility in the sidebar, and switch paper tone (`White`, `Cream`, `Dark`).
3. Click **Export PNG** or **Export SVG** to save clean desktop exports directly from the browser.

All decoding (including `SFCP` CRC-32 verification and `.zip` decompression via browser `DecompressionStream`) runs 100% locally.
