# PrintBridge

Android app that prints web pages, documents and pictures to Wi-Fi, Ethernet and USB printers.
Native Kotlin, Android 8.0+ (API 26), no third-party runtime libraries.

## What version 1.0 does

| # | Requirement | How it is delivered |
|---|---|---|
| 1 | Web, document, picture printing | In-app browser with Print; document and picture pipelines; Share / Open-with from other apps |
| 2 | Wi-Fi, Ethernet, USB | IPP, IPPS, RAW 9100 and LPD over the chosen IP link (sockets are bound to Wi-Fi or Ethernet); USB host (OTG) for printer-class devices |
| 3 | Driver from device identifier | Reads USB IEEE 1284 ID / IPP `printer-device-id` / `@PJL INFO ID` / mDNS TXT, matches it against a driver catalog, downloads the pack, verifies SHA-256, binds it to the printer |
| 4 | Document formats | PDF, DOCX, XLSX, PPTX, ODT, ODS, Markdown, TXT and source files, CSV, RTF, HTML, JPG/PNG/GIF/WEBP/BMP/HEIC |
| 5 | Layout editor | Paper, orientation, margins, pages per sheet, scale (fit / fill / actual / %), drag to move, pinch to zoom, auto-rotate, colour, quality, copies, two-sided, page range; limited to what the bound driver supports; saved per printer |
| 6 | Sources | File picker, picture picker, camera, clipboard (text, Markdown, URL, image), Google Drive browser and search |
| 7 | Google account | Printer profiles, layouts, settings and history sync to the account's private Drive app folder and merge across devices |
| 8 | NokoPrint as reference | Same flow: pick source, preview, adjust, print; printer list with discovery and driver setup |

## Screenshots

| Home | Printers | Preview and layout | Account and sync |
|---|---|---|---|
| ![Home](docs/screenshots/home.png) | ![Printers](docs/screenshots/printers.png) | ![Preview](docs/screenshots/preview.png) | ![Account](docs/screenshots/account.png) |

## Build it

1. Install Android Studio (Ladybug or newer) or JDK 17 plus the Android SDK (platform 34).
2. Open this folder in Android Studio, or run:
   ```
   ./gradlew :app:testDebugUnitTest
   ./gradlew :app:assembleDebug
   ```
3. Install `app/build/outputs/apk/debug/app-debug.apk` on a device.
4. Pushing the repository to GitHub also builds the APK: see `.github/workflows/android.yml` (artifact `printbridge-debug-apk`).

## First run

1. **Printers** (top card) lists USB printers and printers found on the network. Tap one to add it. The app reads its identifier, picks a driver and shows what it found.
2. No discovery on your network? Use **Add by IP**. The app probes IPP (631), RAW (9100) and LPD (515).
3. Back on the home screen pick a source. The preview opens with the printer's default layout.
4. Adjust the layout, tap **Print**. Use **Save this layout as the printer's default** to keep it.
5. In a saved printer's menu, **Print test page** checks connection, driver and margins in one go.

## Driver catalog setup

1. Publish the `driver-catalog/` folder over HTTPS (for example push this repository and use the raw URL of `driver-catalog/index.json`).
2. In the app: **Account and sync > Driver catalog**, paste that URL.
3. Add or change packs as described in `driver-catalog/README.md`, then run `python3 tools/build_catalog.py`.

Without a catalog URL the nine generic packs bundled in the app are used.
To ship a default URL, set `Config.DEFAULT_CATALOG_URL` in `App.kt`.

## Google account setup

The app uses the Google account already on the device (Android `AccountManager`), so there is no client secret in the code. Google still requires the app to be registered:

1. Google Cloud Console: create a project and enable the **Google Drive API**.
2. **OAuth consent screen**: add the scopes `drive.appdata` and `drive.readonly`; while in testing mode add your Google account as a test user.
3. **Credentials > Create OAuth client ID > Android**: package `com.printbridge.app`, SHA-1 from `./gradlew signingReport`.
4. In the app: **Account and sync > Sign in with Google**.

`drive.readonly` (needed to browse Drive) is a restricted scope: fine for personal or internal use, needs Google verification before a public Play Store release. Dropping it keeps sync working and leaves Drive files reachable through the system file picker.

## Code map

| Package | Role |
|---|---|
| `core` | Models (printer profile, layout, history) and the JSON store that is synced |
| `driver` | Device identifier parsing, driver packs, catalog matching, download and verification |
| `net` | IPP codec and client (trust-on-first-use TLS for IPPS), RAW, LPD, mDNS discovery, network binding |
| `usb` | USB host: detection, permission, device ID, bulk transfer |
| `doc` | Converters to HTML (Office, OpenDocument, Markdown, CSV, RTF, text), HTML to PDF via WebView, page sources |
| `layout` | Layout geometry (pure Kotlin) and the sheet compositor used by both preview and print |
| `encode` | Printer languages: PWG Raster, Apple Raster, PCL 5 / 5c, ESC/POS, PostScript |
| `print` | Print engine: layout to sheets to printer language to transport, history |
| `cloud` | Google sign-in, Drive REST calls, sync |
| `ui` | Screens: home, printers, preview and layout editor, browser, Drive, history, account |

## Verification status

Checked in the build workspace:

- All Kotlin sources compile against the Android 34 platform API.
- `CoreChecks` (9 checks) pass on a desktop JVM: PWG and Apple Raster round-trip through an independent decoder, PCL and ESC/POS stream structure, ASCII85, IPP encode/decode, layout geometry, driver matching and checksums, every document converter.

Not checked there (the workspace has no Android SDK build tools, device or printer):

- The Gradle build and APK packaging. Run the build steps above or the GitHub workflow.
- Anything that needs hardware: discovery, USB transfer, real printers, the camera, Google sign-in.

Treat the first build on your machine as the acceptance test and expect to tune driver packs per printer model.

## Known limits in 1.0

- Drivers are data packs that configure built-in encoders. Printers that only speak a proprietary host-based language (Canon CAPT, Samsung SPL, HP PCL3GUI, Epson ESC/P-R) are detected but cannot print until an encoder is added.
- Office files are converted for content and structure (text, styles, lists, tables, images, page breaks). Pagination and fonts will differ from desktop Office. PPTX prints slide content as a handout, not as slide pictures. Legacy `.doc/.xls/.ppt` are not supported.
- A PDF is sent untouched only when the printer accepts PDF and the layout is plain with minimum margins; otherwise pages are rendered at the chosen DPI.
- Bluetooth printers, scan, and background print-service integration (printing from other apps' Print menu) are not in this delivery.
- Light theme only.
