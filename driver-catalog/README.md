# Driver catalog

This folder is what the app downloads drivers from. Host it anywhere that serves static files over
HTTPS (a GitHub repository's raw URL works), then enter the address of `index.json` in the app under
**Account and sync > Driver catalog**.

## How a driver is chosen

1. The app reads the printer's device identifier (USB IEEE 1284 ID, IPP `printer-device-id`,
   `@PJL INFO ID`, or mDNS TXT records), for example `MFG:Brother;MDL:HL-L2350DW series;CMD:PJL,PCL,URF;`.
2. Every entry in `index.json` is scored against it. All rules in `match` must hold:
   `mdl` (model regex, strongest), `mfg` (maker regex), `cmd` (regex tested against each command-set token).
   `priority` breaks ties.
3. The winning pack is downloaded, its SHA-256 is compared with the index, and it is stored on the device.
4. With no catalog, or no match, the app falls back to the generic packs bundled inside it.

## Adding a driver

1. Copy a file in `packs/` and rename it to `<id>.json` (the `id` field must equal the file name).
2. Edit the fields:

| Field | Meaning |
|---|---|
| `language` | Encoder to use: `PDF`, `PWG`, `URF`, `PCL5`, `PCL5C`, `POSTSCRIPT`, `ESCPOS`, `ESCP2`, `JPEG` |
| `color` | Printer can print colour |
| `dpis`, `defaultDpi` | Resolutions offered in the layout editor |
| `papers` | `A4`, `LETTER`, `LEGAL`, `A3`, `A5`, `A6`, `PHOTO_4X6`, `PHOTO_5X7`, `ROLL58`, `ROLL80` |
| `minMarginMm` | Unprintable border: left, top, right, bottom. The layout editor will not go below it |
| `duplex`, `pjl`, `cut` | Two-sided support, wrap job in PJL, send paper-cut command (receipt printers) |
| `rollDots` | Print head width in dots for roll printers (384 for 58 mm, 576 for 80 mm) |
| `initHex`, `finishHex` | Raw bytes (hex) sent before and after the job, for printer-specific setup |
| `match`, `priority` | Which device identifiers this pack is for |

3. Run `python3 tools/build_catalog.py`. It rebuilds `index.json` with fresh checksums and refreshes the
   packs bundled in the app (ids starting with `generic-`).
4. Publish the folder. Bump `version` whenever you change a pack so installed copies are replaced.

A driver pack is data, not code: it selects and configures one of the app's built-in encoders. A printer
whose only language is a proprietary host-based one (for example Canon CAPT, Samsung SPL, HP PCL3GUI)
needs a new encoder in the app before a pack can target it.

The four model packs here (`hp-laserjet-pcl5`, `brother-laser-pcl5`, `epson-tm-80`, `pos-58-thermal`) are
starting points written from the printers' published command sets. Confirm them on your own hardware.
