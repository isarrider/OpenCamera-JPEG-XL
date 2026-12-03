# Open Camera JXL — Extended Formats Edition

A fork of [OpenCamera](https://sourceforge.net/projects/opencamera/) (forked from `nicolas-raoul/OpenCamera-JPEG-XL`) adding modern image format capture and encoding with EXIF metadata preservation.

- **Application ID:** `io.github.isarrider.opencamera.jxl` (installs cleanly alongside stock OpenCamera)
- **App Name:** `Open Camera JXL`
- **Minimum Android Version:** Android 10 (API 29)

## Supported Modern Formats

- **JPEG XL (JXL) — Fast** (default effort: `Falcon` / level 3)
- **JPEG XL (JXL) — High Compression** (default effort: `Squirrel` / level 7)
- **JPEG XL (JXL) — Lossless** (`JxlCompressionOption.LOSSLESS`, default effort: `Squirrel` / level 7)
- **AVIF** (hardware `AvifWriter` on Android 14+ with EXIF; software `avif-coder` fallback on older devices)
- **HEIC** (hardware `HeifWriter` with EXIF)

### Key Features & Modifications

1. **Direct Camera2 `YUV_420_888` Capture for JXL (`CameraController2.java`, `YuvImageData.java`):**
   - Captures uncompressed `YUV_420_888` frames directly from the Camera2 ISP when saving JXL (Fast, High Compression, or Lossless), eliminating double lossy JPEG→Bitmap→JXL compression.
   - Automatically falls back to JPEG capture when `YUV_420_888` is unavailable (e.g., video snapshots, Camera Extensions, or JPEG-only high-res sensor modes).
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
   - On Android 10+ scoped storage, `.jxl` files are saved via `MediaStore.Files` (under `Download/`) to avoid `MediaStore.Images` rejections on devices without native JXL indexing.

---

## EXIF Metadata Support

| Format | EXIF & GPS | Implementation |
| :--- | :--- | :--- |
| **JPEG XL (JXL)** | ✅ Full | Captures Camera2 metadata (ISO, exposure time, aperture, focal length, timestamp, GPS, orientation normalized) and streams an ISO BMFF `Exif` box alongside `jxlc`. |
| **HEIC** | ✅ Full | Extracts & normalizes EXIF and injects it via `androidx.heifwriter.HeifWriter.addExifData()` with safe cleanup and a 10s stop timeout. |
| **AVIF (Android 14+ w/ HW AV1)** | ✅ Full | Uses `androidx.heifwriter.AvifWriter` with `addExifData()`. |
| **AVIF (Software fallback)** | ❌ Lost | Devices without a hardware AV1 encoder (e.g., Pixel 5) catch `IllegalArgumentException` from `AvifWriter` and fall back to `avif-coder`, which does not yet support EXIF injection. |

---

## Building & Releases

GitHub Actions (`.github/workflows/android-ci.yml`) builds and tests the debug APK on every push/PR to `main`, and automatically publishes a GitHub Release with APKs attached when a `v*` tag is pushed.

```bash
./gradlew assembleDebug
```
