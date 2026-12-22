# Open Camera JXL — Extended Formats Edition

A fork of [OpenCamera](https://sourceforge.net/projects/opencamera/) (forked from `nicolas-raoul/OpenCamera-JPEG-XL`) adding modern image format capture and encoding with EXIF metadata preservation.

- **Application ID:** `io.github.isarrider.opencamera.jxl` (installs cleanly alongside stock OpenCamera)
- **App Name:** `Open Camera JXL`
- **Minimum Android Version:** Android 10 (API 29) (upstream Open Camera itself supports Android 6+, but the fork's JXL saving needs API 29)
- **Based on:** Open Camera **1.57** (upstream tag `v1.57`, mirrored here as `opencamera-v1.57`) — see [Syncing with Upstream Open Camera](#syncing-with-upstream-open-camera)
- **Version scheme:** `<Open Camera version>-jxl.<n>` (e.g. `1.57-jxl.1`), versionCode always above the upstream one

## Supported Modern Formats

- **JPEG XL (JXL) — Fast** (default effort: `Falcon` / level 3)
- **JPEG XL (JXL) — High Compression** (default effort: `Squirrel` / level 7)
- **JPEG XL (JXL) — Lossless** (`JxlCompressionOption.LOSSLESS`, default effort: `Squirrel` / level 7)
- **AVIF** (hardware `AvifWriter` on Android 14+ with EXIF; software `avif-coder` fallback, also with EXIF, on older devices)
- **HEIC** (hardware `HeifWriter` with EXIF)

### Key Features & Modifications

1. **Direct Camera2 `YUV_420_888` Capture for JXL, HEIC, AVIF and PNG (`CameraController2.java`, `YuvImageData.java`):**
   - Captures uncompressed `YUV_420_888` frames directly from the Camera2 ISP when saving JXL (Fast, High Compression, or Lossless), HEIC, AVIF or PNG, avoiding the additional lossy JPEG step. Only in *Standard* photo mode; WebP is still converted from a quality 100 JPEG.
   - Automatically falls back to JPEG capture when `YUV_420_888` is unavailable (e.g., video snapshots, Camera Extensions, or JPEG-only high-res sensor modes).
   - Also works together with RAW (*Standard and DNG (RAW)*), if the camera can deliver YUV and RAW at the same time. Camera2 guarantees that only for hardware level `LEVEL_3`, so the app asks the camera (`isSessionConfigurationSupported()`), and otherwise captures JPEG + RAW as before. Phones with a short save queue (little memory) and *DNG (RAW) only* also keep using JPEG.
   - The YUV→RGB conversion (full-range BT.601, bilinear chroma upsampling) runs on all CPU cores, in parallel bands of 64 rows.

> **Saving status:** while photos are still being processed in the background, a line `⏳ <photos left> · RAM <app RAM>` is shown below the free storage display (Settings → On screen GUI → *Show saving status*, on by default). RAM is the used Java heap plus the allocated native heap, so it includes queued photos, the bitmap being encoded and the encoders' buffers. Free storage is the existing Open Camera *Show free memory* display. See *Background saving* below for what happens when the screen is locked or the app is closed.


> **File names:** every photo and video gets milliseconds in its name by default: `IMG_20261208_221818_123.jxl`, `IMG_20261208_221818_456.jxl`, … so several photos within one second have unique names that sort in capture order (Settings → More camera controls → *Use milliseconds in filename*; upstream Open Camera has this off and uses `.123`, which looks like a double extension). If two files would still get the same name (same millisecond, or milliseconds turned off), a 3-digit index is added: `_001`, `_002`, … (also for videos, and for folders chosen via the Storage Access Framework, except on cloud storage). Upstream Open Camera leaves such clashes to MediaStore, which produces `IMG_x (1).jpg`, and for JXL even `IMG_x.jxl (1)`. With the setting off, the first photo of a second has no index, so it sorts after the indexed ones in some apps.

> **Full sensor resolution (debug):** Settings → About shows a *Full sensor resolution* section per camera (including the physical cameras behind a logical multi-camera): pixel array size, whether `ULTRA_HIGH_RESOLUTION_SENSOR` is advertised, the largest default JPEG and YUV sizes (YUV is what JXL, HEIC, AVIF and PNG photos are encoded from) and the sizes of the maximum-resolution stream map. Open Camera only uses the default map, so binning sensors (e.g. Pixel 8 Pro: 50 MP sensor, 12.5 MP output) don't offer their full resolution; this section shows whether a phone would allow adding it.
>
> | Device (Android) | Result |
> | :--- | :--- |
> | Pixel 8 Pro (API 37) | 🔴 Not possible for third-party apps. The sensors report a 50.1 MP (main), 48.0 MP (ultrawide) and 48.8 MP (tele) max-res pixel array, but `ULTRA_HIGH_RESOLUTION_SENSOR` is **no** on every logical and physical camera, and the max-res stream map contains no JPEG or RAW sizes and YUV only up to 1920x1080. Full resolution is only available to Google's own Pixel Camera app. Photos stay at 12.5 MP (main) |

> **Memory limit:** a raw YUV frame (18.8 MB at 12.5 MP) is several times larger than the ~5 MB JPEG upstream's save queue is designed for, so it takes 4 queue slots instead of 1. A continuous burst (holding the shutter button) in JXL, HEIC, AVIF or PNG therefore slows down to the saving speed once about 8 photos are waiting, instead of running out of memory. Single photos keep upstream's limit of 5 waiting at once.

> **Background saving:** queued photos only live in RAM, so the app must not be killed before they are saved. While at least one photo is pending, `ImageSavingService` runs as a **foreground service** with a "Saving n photos…" notification (Settings → Photo settings → *Keep saving in background*, on by default):
>
> | Situation | Behaviour |
> | :--- | :--- |
> | Screen locked / app in background | 🟢 Process kept alive; a partial wake lock keeps the CPU running so encoding continues with the screen off |
> | App swiped away in Recent apps | 🟢 Process kept alive by the running foreground service until the queue is empty |
> | App reopened while still saving | 🟢 The service counts photos per saver, so it keeps running until the old and the new activity's photos are all saved |
> | Leaving with Back | 🟢 The app closes immediately; while the service is running, the remaining photos are saved in the background (upstream Open Camera blocks in `onDestroy()` until all photos are saved, which with slow JXL encodes can freeze the app). Without the service (setting off), upstream behaviour |
> | Notification permission declined (Android 13+) | 🟡 Service still runs, notification hidden (asked only once) |
> | Android 15+ media processing limit (6 h / 24 h) reached | 🟡 Service stops, saving continues unprotected |
>
> Service type: `mediaProcessing` on Android 15+, `dataSync` on Android 10–14. On Android 12+ the system shows the notification only if saving takes longer than ~10 s, so quick JPEG saves don't flash a notification.

> **Multi-core overview:** photos are saved one after another by Open Camera's single saver thread, but each encode uses all cores: libjxl (`jxl-coder`) runs with its default thread pool (one worker per core), the `avif-coder` software AV1 encoder uses one thread per core, and HEIC/hardware AVIF run on the phone's hardware encoder.
2. **Configurable JXL Encoder Effort:**
   - Added a **JPEG XL encoder effort** preference in Photo Settings (`Auto`, or explicit levels `1 - Lightning` through `9 - Tortoise`).
   - Encodes opaque camera photos using `JxlChannelsConfiguration.RGB` (no wasted alpha channel).
3. **Low-Memory Streaming JXL Container Writer (`ImageSaver.java`):**
   - Streams the ISO BMFF `JXL `, `ftyp`, `Exif`, and `jxlc` box headers directly to the output stream followed by the JXL codestream, avoiding duplicate heap allocations on high-megapixel sensors.
4. **EXIF Orientation Normalization:**
   - Resets `ExifInterface.TAG_ORIENTATION` to `ORIENTATION_NORMAL` (and updates EXIF pixel dimensions) whenever pixel data comes from an already-rotated `Bitmap`, preventing double-rotation on portrait photos across JXL, HEIC, and hardware AVIF.
5. **Dependencies (`app/build.gradle`):**
   - `io.github.awxkee:jxl-coder:2.6.1` for JPEG XL encoding.
   - `io.github.awxkee:avif-coder:3.0.0` as software fallback for AVIF encoding.
   - `androidx.heifwriter:heifwriter:1.2.0-alpha01` for native HEIC and hardware-accelerated AVIF encoding.
6. **Storage Utilities (`StorageUtils.java`):**
   - Registered `image/jxl`, `image/avif`, and `image/heic` MIME types.
   - `.jxl` files are saved like all other photos (`DCIM/OpenCamera` by default) and indexed as images, if Android knows the `image/jxl` type. Older Android versions reject it, so there they are saved via `MediaStore.Files` as generic files under `Download/` instead. Settings → About shows which applies (*JXL saved as image (DCIM)?*). Photos saved by earlier versions stay in `Download/`.
   - Being indexed doesn't mean that every gallery can show them: Android has no JXL decoder of its own (as of December 2026), so the gallery app has to bring one, like Fossify Gallery. Google Photos doesn't.
   - The gallery button in the app also finds JXL, HEIC and AVIF photos after a restart. Android can't read the EXIF of a JXL, so the media database has no capture date for them; the button goes by the time the file was saved, and the app decodes the JXL thumbnail itself.

---

## EXIF Metadata Support

| Format | EXIF & GPS | Implementation |
| :--- | :--- | :--- |
| **JPEG XL (JXL) from JPEG capture** | ✅ Full | The camera JPEG's EXIF (incl. maker notes; XMP isn't copied, as in upstream Open Camera) copied via `ExifHandler.setExifFromData()` (respects *Remove device EXIF*), orientation normalized, streamed as an ISO BMFF `Exif` box alongside `jxlc`. |
| **JXL, HEIC and AVIF from YUV capture** | ✅ Rebuilt | Raw YUV frames carry no EXIF, so it is rebuilt from the photo's own Camera2 capture result (matched by timestamp) and the camera characteristics, matching what a camera JPEG has: date/time with milliseconds (`SubSecTime*`) and time zone (`OffsetTime*`), make/model, software (`Open Camera JXL <version>`), ISO, exposure time, aperture, APEX shutter speed/aperture/brightness/max aperture values, exposure mode/program, exposure bias, flash (fired + mode on/off/auto + red-eye), white balance (+ light source for preset modes), focal length + 35 mm equivalent, lens specification, subject (focus) distance + distance range, lens make/model of the lens that actually took the photo (e.g. `Pixel 8 Pro back camera 6.9mm f/1.68`, or the ultrawide/tele when zooming switches to it), sensing method, scene type, scene capture type (from scene mode), colour space (sRGB), EXIF version 2.32, plus GPS/direction/custom tags via `ExifHandler.updateExif()`. Not available: metering mode (no Camera2 equivalent), digital zoom ratio (with a logical multi-camera the zoom ratio includes switching lenses, so it would be misleading; the framing is in the 35 mm equivalent), vendor maker notes/XMP and a unique image ID. *Remove device EXIF* behaves like for JPEG captures: *On* removes date/time and all capture/device tags, *keep date/time* keeps only the date/time tags. |
| **HEIC from JPEG capture** | ✅ Full | Extracts & normalizes EXIF and injects it via `androidx.heifwriter.HeifWriter.addExifData()` with safe cleanup and a 10s stop timeout. |
| **AVIF from JPEG capture (Android 14+ w/ HW AV1)** | ✅ Full | Uses `androidx.heifwriter.AvifWriter` with `addExifData()`. |
| **PNG from YUV capture** | ✅ Rebuilt | The same rebuilt EXIF as above, written by `ExifInterface` after saving. A 1x1 JPEG with these tags takes the place of the camera's JPEG in `ExifHandler.setExifFromData()`. |
| **AVIF (Software fallback)** | ✅ Full | Devices without a hardware AV1 encoder (e.g., Pixel 5) catch `IllegalArgumentException` from `AvifWriter` and fall back to `avif-coder`, which gets the same EXIF data as the other formats and embeds it itself. |

---

## Building & Releases

GitHub Actions (`.github/workflows/android-ci.yml`) builds and tests the debug APK on every push/PR to `main` (and on manual dispatch for any branch), and publishes a GitHub Release when a `v*` tag is pushed.

### Releases

| Step | Details |
| :--- | :--- |
| Signing secrets | `KEYSTORE_BASE64` (base64 of the keystore file), `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD` under *Settings → Secrets and variables → Actions*. The release job **fails** if any is missing — it never publishes a debug-signed APK, since users of such a build couldn't update in place to properly signed releases. |
| Tag | `v<Open Camera version>-jxl.<n>`, e.g. `git tag v1.57-jxl.1 && git push origin v1.57-jxl.1` |
| Assets | `OpenCamera-JXL-<tag>.apk` (release-signed, for ARM devices, 64 and 32 bit; not for x86 emulators or Chromebooks) and `SHA256SUMS.txt`; the stable name pattern works with Obtainium |
| Release notes | Written by CI: "What's new" with the commit titles since the previous `v*-jxl.*` tag (one `- title` line each, no merge commits), followed by GitHub's compare link. The app's update check shows the first lines. A release published from a draft in the browser also works: CI fills in APK and notes |
| Version | Bump `versionName` (`<Open Camera version>-jxl.<n>`) and `versionCode` in `AndroidManifest.xml` before tagging — the update check compares the tag's version with the installed `versionName` |
| Failed release | Fix the secrets, then delete and re-push the tag |

Release APKs are signed with this certificate (verify e.g. with AppVerifier, or `apksigner verify --print-certs`):

```
SHA-256: 8B:B9:F6:20:39:19:5A:8A:96:98:05:ED:4E:40:B0:E1:1E:A6:01:7C:34:B1:4F:01:63:89:83:12:9C:0B:60:28
```

```bash
./gradlew assembleDebug
```

### Updates

The app checks the [Releases page](https://github.com/isarrider/OpenCamera-JPEG-XL/releases) for a newer release on app start, at most every 6 hours, without interrupting. If there is one, a **green dot** appears on the Settings button on the camera screen and on **"Check for updates"** at the top of Settings, which then names the version ("Version 1.57-jxl.2 available"). The dot also shows after a restart without network, as the found release is remembered.

Tapping "Check for updates" opens a dialog with the version, date and "What's new" (the release notes' commit titles). Without a dot, it checks right away and shows the dialog, or "You have the newest version (1.57-jxl.1)".

| Button | Effect |
| :--- | :--- |
| **Download** | Opens the APK's link in the browser, which downloads it; tapping the download installs it over the app (same signing key). The dot stays until it's installed |
| **Later** | Closes the dialog, the dot stays |
| **Skip this version** | Removes the dot until a newer release is published; "Check for updates" still offers it |

How it works (ported from the [isarrider/gpstest](https://github.com/isarrider/gpstest) fork's update check, adapted to tagged releases): the app asks GitHub's public REST API for the newest releases (no sign-in, one request, far below GitHub's limit of 60 per hour) and compares the version in the tag (`v1.57-jxl.2`) with the installed `versionName` — Open Camera version first, then the `-jxl.<n>` number. Drafts, pre-releases and releases without their APK are ignored. Nothing is downloaded or installed without a tap. Failures (no network) are silent on app start and shown as a short message from Settings. Code: `app/…/update/` (`UpdateReleases` for the rules, with unit tests in `UpdateReleasesTest`; `UpdateChecker` for the request and dialog).

> **Network:** for this, the fork adds the `INTERNET` permission, which upstream Open Camera deliberately doesn't have. It is used only for this one request to `api.github.com` (sends nothing but the app version as User-Agent); the camera, photos and location are never sent anywhere. There is no setting to turn it off.

The first release with the update check is installed by hand; `v1.57-jxl.1` doesn't have it yet.

---

## Syncing with Upstream Open Camera

### Sync history

| Date | Upstream | Fork version | Notes |
| :--- | :--- | :--- | :--- |
| 2026-04 | Open Camera 1.55 | — | Base of `nicolas-raoul/OpenCamera-JPEG-XL` |
| 2026-12-08 | Open Camera 1.57 | `1.57-jxl.1` | Merged 226 upstream commits (1.56–1.57). Upstream split `ImageSaver` into `ImageUtils`, `ExifHandler`, `PostProcessing` etc.: YUV decoding/rotation now lives in `ImageUtils`, JXL/AVIF/HEIC encoding in `ImageSaver.saveJxl/saveAvif/saveHeic`. Upstream's new post-save EXIF step (now also for WebP/PNG) is skipped for JXL/AVIF/HEIC, which embed their own EXIF |

### How it works

This fork is based on Mark Harman's [Open Camera](https://opencamera.org.uk/), whose official git repository lives on SourceForge (`https://git.code.sf.net/p/opencamera/code`), not GitHub. The intermediate fork [`nicolas-raoul/OpenCamera-JPEG-XL`](https://github.com/nicolas-raoul/OpenCamera-JPEG-XL) is fully merged and not tracked any more; all further syncing happens directly against Open Camera.

The **Mirror Open Camera upstream** workflow (`.github/workflows/opencamera-upstream-mirror.yml`) copies upstream into this repository, weekly (Monday 05:17 UTC) and on manual dispatch:

| Upstream (SourceForge) | Mirrored here as | Notes |
| :--- | :--- | :--- |
| branch `master` | branch `opencamera-upstream` | Fast-forward only; the job fails if upstream ever rewrites history |
| tag `<name>` | tag `opencamera-<name>` | Prefixed so it never clashes with this fork's own `v*` release tags (which trigger a GitHub Release) |

To merge a new Open Camera release (always on its own branch, merged into `main` afterwards; never rebase already-pushed commits):

```bash
git fetch origin opencamera-upstream --tags
git log --oneline main..origin/opencamera-upstream   # what's new upstream
git checkout -b merge-opencamera-<version> main
git merge opencamera-<release tag>                   # resolve conflicts as new commits
```
