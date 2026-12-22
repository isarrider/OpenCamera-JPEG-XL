package net.sourceforge.opencamera.cameracontroller;

import android.graphics.Bitmap;
import android.media.Image;
import android.os.Build;
import androidx.annotation.RequiresApi;

import java.nio.ByteBuffer;

/** Helper for packing and decoding uncompressed Camera2 YUV_420_888 still captures
 *  so modern encoders (e.g. JPEG XL) can encode directly from ISP output without
 *  going through a lossy JPEG intermediate.
 */
public class YuvImageData {
    // JXL fork: header version 2 ("OCYUV2") added the extra capture metadata fields for EXIF
    // (white balance, flash, exposure mode/bias, zoom, focus distance, 35 mm focal length, lens facing);
    // version 3 ("OCYUV3") added scene mode and the lens' focal length/aperture ranges.
    // Packets only live in RAM between capture and saving, so no compatibility with older versions is needed.
    private static final byte[] MAGIC = new byte[] { 'O', 'C', 'Y', 'U', 'V', '3' };
    // 6 (magic) + 4 (width) + 4 (height) + 4 (rotation)
    // + 4 (iso) + 8 (exposureTimeNs) + 4 (aperture) + 4 (focalLength)
    // + 4 (awbMode) + 4 (flashState) + 4 (aeMode) + 4 (exposureBiasEv) + 4 (zoomRatio)
    // + 4 (focusDistanceDiopters) + 4 (focalLength35mm) + 4 (lensFacing)
    // + 4 (sceneMode) + 4 (minFocalLength) + 4 (maxFocalLength) + 4 (minAperture) + 4 (maxAperture) = 94 bytes
    static final int HEADER_SIZE = 94;

    /** Capture metadata stored in the packet header, used to build EXIF for YUV captures (which,
     *  unlike JPEG captures, come without any EXIF from the camera). Unknown values: -1 for the
     *  int/long fields and the positive-only float fields, Float.NaN for exposureBiasEv.
     *  Values are taken from the Camera2 CaptureResult / CameraCharacteristics in CameraController2.
     */
    public static class Metadata {
        public int iso = -1;
        public long exposureTimeNs = -1L;
        public float aperture = -1.0f;
        public float focalLength = -1.0f; // mm, real (not 35 mm equivalent)
        public int awbMode = -1; // CaptureResult.CONTROL_AWB_MODE
        public int flashState = -1; // CaptureResult.FLASH_STATE
        public int aeMode = -1; // CaptureResult.CONTROL_AE_MODE
        public float exposureBiasEv = Float.NaN; // CONTROL_AE_EXPOSURE_COMPENSATION * CONTROL_AE_COMPENSATION_STEP
        public float zoomRatio = -1.0f; // CaptureResult.CONTROL_ZOOM_RATIO (Android 11+)
        public float focusDistanceDiopters = -1.0f; // CaptureResult.LENS_FOCUS_DISTANCE, 0 = infinity
        public float focalLength35mm = -1.0f; // 35 mm equivalent, from the sensor's physical size
        public int lensFacing = -1; // CameraCharacteristics.LENS_FACING
        public int sceneMode = -1; // CaptureResult.CONTROL_SCENE_MODE if CONTROL_MODE is USE_SCENE_MODE, else CONTROL_SCENE_MODE_DISABLED
        public float minFocalLength = -1.0f; // mm, smallest of LENS_INFO_AVAILABLE_FOCAL_LENGTHS
        public float maxFocalLength = -1.0f; // mm, largest of LENS_INFO_AVAILABLE_FOCAL_LENGTHS
        public float minAperture = -1.0f; // smallest f-number (= widest aperture) of LENS_INFO_AVAILABLE_APERTURES
        public float maxAperture = -1.0f; // largest f-number of LENS_INFO_AVAILABLE_APERTURES
    }

    public static class Header {
        public final int width;
        public final int height;
        public final int rotation;
        public final Metadata meta;

        Header(int width, int height, int rotation, Metadata meta) {
            this.width = width;
            this.height = height;
            this.rotation = rotation;
            this.meta = meta;
        }
    }

    /** Size in bytes of the packet pack() creates for an image of this size. */
    public static long getPacketSize(int width, int height) {
        return HEADER_SIZE + (long)width * height + 2L * ((width + 1) / 2) * ((height + 1) / 2);
    }

    public static boolean isYuvPacket(byte[] data) {
        if( data == null || data.length < HEADER_SIZE ) {
            return false;
        }
        for(int i = 0; i < MAGIC.length; i++) {
            if( data[i] != MAGIC[i] ) {
                return false;
            }
        }
        return true;
    }

    public static Header parseHeader(byte[] data) {
        if( !isYuvPacket(data) ) {
            return null;
        }
        // field order must match pack()
        ByteBuffer buf = ByteBuffer.wrap(data, MAGIC.length, HEADER_SIZE - MAGIC.length);
        int width = buf.getInt();
        int height = buf.getInt();
        int rotation = buf.getInt();
        Metadata meta = new Metadata();
        meta.iso = buf.getInt();
        meta.exposureTimeNs = buf.getLong();
        meta.aperture = buf.getFloat();
        meta.focalLength = buf.getFloat();
        meta.awbMode = buf.getInt();
        meta.flashState = buf.getInt();
        meta.aeMode = buf.getInt();
        meta.exposureBiasEv = buf.getFloat();
        meta.zoomRatio = buf.getFloat();
        meta.focusDistanceDiopters = buf.getFloat();
        meta.focalLength35mm = buf.getFloat();
        meta.lensFacing = buf.getInt();
        meta.sceneMode = buf.getInt();
        meta.minFocalLength = buf.getFloat();
        meta.maxFocalLength = buf.getFloat();
        meta.minAperture = buf.getFloat();
        meta.maxAperture = buf.getFloat();
        return new Header(width, height, rotation, meta);
    }

    /** Packs a Camera2 YUV_420_888 Image into a tightly packed planar YUV420 byte[] packet
     *  (header followed by the Y, U and V planes without row padding).
     */
    @RequiresApi(api = Build.VERSION_CODES.LOLLIPOP)
    public static byte[] pack(Image image, int rotation, Metadata meta) {
        int width = image.getWidth();
        int height = image.getHeight();
        int ySize = width * height;
        int uvWidth = (width + 1) / 2;
        int uvHeight = (height + 1) / 2;
        int uvSize = uvWidth * uvHeight;

        byte[] out = createPacket(width, height, rotation, meta);
        Image.Plane[] planes = image.getPlanes();
        copyPlane(planes[0], width, height, out, HEADER_SIZE);
        copyPlane(planes[1], uvWidth, uvHeight, out, HEADER_SIZE + ySize);
        copyPlane(planes[2], uvWidth, uvHeight, out, HEADER_SIZE + ySize + uvSize);
        return out;
    }

    /** Creates a packet with the header filled in and space for the three planes. */
    static byte[] createPacket(int width, int height, int rotation, Metadata meta) {
        byte[] out = new byte[(int)getPacketSize(width, height)];
        System.arraycopy(MAGIC, 0, out, 0, MAGIC.length);
        // field order must match parseHeader()
        ByteBuffer headerBuf = ByteBuffer.wrap(out, MAGIC.length, HEADER_SIZE - MAGIC.length);
        headerBuf.putInt(width);
        headerBuf.putInt(height);
        headerBuf.putInt(rotation);
        headerBuf.putInt(meta.iso);
        headerBuf.putLong(meta.exposureTimeNs);
        headerBuf.putFloat(meta.aperture);
        headerBuf.putFloat(meta.focalLength);
        headerBuf.putInt(meta.awbMode);
        headerBuf.putInt(meta.flashState);
        headerBuf.putInt(meta.aeMode);
        headerBuf.putFloat(meta.exposureBiasEv);
        headerBuf.putFloat(meta.zoomRatio);
        headerBuf.putFloat(meta.focusDistanceDiopters);
        headerBuf.putFloat(meta.focalLength35mm);
        headerBuf.putInt(meta.lensFacing);
        headerBuf.putInt(meta.sceneMode);
        headerBuf.putFloat(meta.minFocalLength);
        headerBuf.putFloat(meta.maxFocalLength);
        headerBuf.putFloat(meta.minAperture);
        headerBuf.putFloat(meta.maxAperture);
        return out;
    }

    @RequiresApi(api = Build.VERSION_CODES.LOLLIPOP)
    private static void copyPlane(Image.Plane plane, int planeWidth, int planeHeight, byte[] dst, int dstOffset) {
        copyPlane(plane.getBuffer(), plane.getRowStride(), plane.getPixelStride(), planeWidth, planeHeight, dst, dstOffset);
    }

    /** Copies a plane, removing row padding and the gaps of interleaved chroma (pixelStride 2). */
    static void copyPlane(ByteBuffer src, int rowStride, int pixelStride, int planeWidth, int planeHeight, byte[] dst, int dstOffset) {
        src.rewind();
        int limit = src.limit();

        if( pixelStride == 1 && rowStride == planeWidth && limit >= planeWidth * planeHeight ) {
            src.get(dst, dstOffset, planeWidth * planeHeight);
            return;
        }

        byte[] rowBuf = new byte[Math.min(rowStride, limit)];
        int outPos = dstOffset;
        for(int row = 0; row < planeHeight; row++) {
            int rowStart = row * rowStride;
            if( rowStart >= limit ) {
                break;
            }
            int bytesToRead = Math.min(rowBuf.length, limit - rowStart);
            src.position(rowStart);
            src.get(rowBuf, 0, bytesToRead);
            if( pixelStride == 1 ) {
                int cols = Math.min(planeWidth, bytesToRead);
                System.arraycopy(rowBuf, 0, dst, outPos, cols);
                outPos += planeWidth;
            }
            else {
                for(int col = 0; col < planeWidth; col++) {
                    int idx = col * pixelStride;
                    dst[outPos++] = idx < bytesToRead ? rowBuf[idx] : 0;
                }
            }
        }
    }

    /** Number of output rows converted per work item in decodeToBitmap(). Each band gets its own
     *  int[] buffer of outW*BAND_ROWS pixels (e.g. 8160 x 64 x 4 bytes = ~2 MB at 50 MP), which is
     *  small enough to not stress the heap even with one band in flight per core, and large enough
     *  that the per-band overhead (scheduling, one setPixels() call) is negligible.
     */
    private static final int BAND_ROWS = 64;

    /** Decodes a packed YUV420 packet into an ARGB_8888 Bitmap using full-range BT.601 YCbCr->RGB
     *  with bilinear chroma upsampling.
     *
     *  The conversion runs on all CPU cores: the output image is split into horizontal bands of
     *  BAND_ROWS rows, which are converted in parallel (java.util.stream parallel stream, i.e. the
     *  shared ForkJoinPool plus the calling thread). Each band is converted into its own int[]
     *  buffer and then copied into the Bitmap with one setPixels() call. The setPixels() calls are
     *  serialised on the bitmap, as Bitmap isn't documented to be thread-safe; they are cheap
     *  memory copies compared to the per-pixel conversion, so this doesn't limit the speed-up.
     *
     *  @param mutable Kept for API compatibility with BitmapFactory-style callers; the returned
     *                 bitmap is always mutable (Bitmap.createBitmap(w, h, config) creates a mutable one).
     *  @param inSampleSize Subsampling factor (>= 1): only every inSampleSize-th pixel of every
     *                      inSampleSize-th row is converted, e.g. for thumbnails.
     */
    public static Bitmap decodeToBitmap(final byte[] data, boolean mutable, int inSampleSize) {
        Header h = parseHeader(data);
        if( h == null || h.width <= 0 || h.height <= 0 ) {
            return null;
        }
        final int width = h.width;
        final int height = h.height;
        final int ySize = width * height;
        final int uvWidth = (width + 1) / 2;
        final int uvHeight = (height + 1) / 2;
        final int uvSize = uvWidth * uvHeight;
        if( data.length < HEADER_SIZE + ySize + uvSize + uvSize ) {
            return null;
        }

        final int step = Math.max(1, inSampleSize);
        final int outW = Math.max(1, width / step);
        final int outH = Math.max(1, height / step);

        final Bitmap bitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);

        final int nBands = (outH + BAND_ROWS - 1) / BAND_ROWS;
        // For small images (e.g. thumbnails with a large inSampleSize) a single band is converted
        // on the calling thread; parallel() with one element just runs it inline anyway.
        java.util.stream.IntStream.range(0, nBands).parallel().forEach(band -> {
            int oyStart = band * BAND_ROWS;
            int oyEnd = Math.min(oyStart + BAND_ROWS, outH);
            int rows = oyEnd - oyStart;
            int[] bandPixels = new int[outW * rows];
            for(int oy = oyStart; oy < oyEnd; oy++) {
                convertRow(data, width, uvWidth, uvHeight, ySize, uvSize, step, outW, oy, bandPixels, (oy - oyStart) * outW);
            }
            synchronized( bitmap ) {
                bitmap.setPixels(bandPixels, 0, outW, 0, oyStart, outW, rows);
            }
        });

        return bitmap;
    }

    /** Converts one output row oy of decodeToBitmap() into ARGB pixels, written to
     *  out[outOffset .. outOffset+outW-1]. Pure function of its inputs, so it is safe to call
     *  from several threads at once for different rows.
     */
    static void convertRow(byte[] data, int width, int uvWidth, int uvHeight, int ySize, int uvSize,
                                   int step, int outW, int oy, int[] out, int outOffset) {
        final int yBase = HEADER_SIZE;
        final int uBase = HEADER_SIZE + ySize;
        final int vBase = uBase + uvSize;
        final int maxUvX = uvWidth - 1;
        final int maxUvY = uvHeight - 1;

        int sy = oy * step;
        int yRow = yBase + sy * width;

        // chroma is subsampled 2x2: even source rows sit on a chroma row, odd rows are averaged
        // between the chroma rows above and below (bilinear upsampling with weights 1/2)
        int uvY0 = sy >> 1;
        int uvY1 = Math.min(uvY0 + 1, maxUvY);
        int wy = ((sy & 1) == 0) ? 0 : 1; // 0 for even row, 1 for odd row
        int uvRow0 = uvY0 * uvWidth;
        int uvRow1 = uvY1 * uvWidth;

        for(int ox = 0; ox < outW; ox++) {
            int sx = ox * step;
            int yVal = data[yRow + sx] & 0xFF;

            int uvX0 = sx >> 1;
            int uvX1 = Math.min(uvX0 + 1, maxUvX);
            int wx = ((sx & 1) == 0) ? 0 : 1;

            int idx00 = uvRow0 + uvX0;
            int idx10 = uvRow0 + uvX1;
            int idx01 = uvRow1 + uvX0;
            int idx11 = uvRow1 + uvX1;

            int uRaw, vRaw;
            if( wx == 0 && wy == 0 ) {
                uRaw = data[uBase + idx00] & 0xFF;
                vRaw = data[vBase + idx00] & 0xFF;
            }
            else if( wy == 0 ) {
                uRaw = ((data[uBase + idx00] & 0xFF) + (data[uBase + idx10] & 0xFF) + 1) >> 1;
                vRaw = ((data[vBase + idx00] & 0xFF) + (data[vBase + idx10] & 0xFF) + 1) >> 1;
            }
            else if( wx == 0 ) {
                uRaw = ((data[uBase + idx00] & 0xFF) + (data[uBase + idx01] & 0xFF) + 1) >> 1;
                vRaw = ((data[vBase + idx00] & 0xFF) + (data[vBase + idx01] & 0xFF) + 1) >> 1;
            }
            else {
                uRaw = ((data[uBase + idx00] & 0xFF) + (data[uBase + idx10] & 0xFF)
                        + (data[uBase + idx01] & 0xFF) + (data[uBase + idx11] & 0xFF) + 2) >> 2;
                vRaw = ((data[vBase + idx00] & 0xFF) + (data[vBase + idx10] & 0xFF)
                        + (data[vBase + idx01] & 0xFF) + (data[vBase + idx11] & 0xFF) + 2) >> 2;
            }

            int uVal = uRaw - 128;
            int vVal = vRaw - 128;

            // full-range BT.601 in 10-bit fixed point: 1.402, 0.344/0.714, 1.772 (x1024)
            int r = yVal + ((1436 * vVal) >> 10);
            int g = yVal - ((352 * uVal + 731 * vVal) >> 10);
            int b = yVal + ((1815 * uVal) >> 10);

            if( r < 0 ) r = 0; else if( r > 255 ) r = 255;
            if( g < 0 ) g = 0; else if( g > 255 ) g = 255;
            if( b < 0 ) b = 0; else if( b > 255 ) b = 255;

            out[outOffset + ox] = 0xFF000000 | (r << 16) | (g << 8) | b;
        }
    }
}
