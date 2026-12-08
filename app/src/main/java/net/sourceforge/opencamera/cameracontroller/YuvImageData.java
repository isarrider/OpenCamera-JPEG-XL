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
    private static final byte[] MAGIC = new byte[] { 'O', 'C', 'Y', 'U', 'V', '1' };
    // 6 (magic) + 4 (width) + 4 (height) + 4 (rotation) + 4 (iso) + 8 (exposureTimeNs) + 4 (aperture) + 4 (focalLength) = 38 bytes
    private static final int HEADER_SIZE = 38;

    public static class Header {
        public final int width;
        public final int height;
        public final int rotation;
        public final int iso;
        public final long exposureTimeNs;
        public final float aperture;
        public final float focalLength;

        Header(int width, int height, int rotation, int iso, long exposureTimeNs, float aperture, float focalLength) {
            this.width = width;
            this.height = height;
            this.rotation = rotation;
            this.iso = iso;
            this.exposureTimeNs = exposureTimeNs;
            this.aperture = aperture;
            this.focalLength = focalLength;
        }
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
        ByteBuffer buf = ByteBuffer.wrap(data, MAGIC.length, HEADER_SIZE - MAGIC.length);
        int width = buf.getInt();
        int height = buf.getInt();
        int rotation = buf.getInt();
        int iso = buf.getInt();
        long exposureTimeNs = buf.getLong();
        float aperture = buf.getFloat();
        float focalLength = buf.getFloat();
        return new Header(width, height, rotation, iso, exposureTimeNs, aperture, focalLength);
    }

    /** Packs a Camera2 YUV_420_888 Image into a tightly packed planar YUV420 byte[] packet.
     */
    @RequiresApi(api = Build.VERSION_CODES.LOLLIPOP)
    public static byte[] pack(Image image, int rotation, int iso, long exposureTimeNs, float aperture, float focalLength) {
        int width = image.getWidth();
        int height = image.getHeight();
        int ySize = width * height;
        int uvWidth = (width + 1) / 2;
        int uvHeight = (height + 1) / 2;
        int uvSize = uvWidth * uvHeight;

        byte[] out = new byte[HEADER_SIZE + ySize + uvSize + uvSize];
        System.arraycopy(MAGIC, 0, out, 0, MAGIC.length);
        ByteBuffer headerBuf = ByteBuffer.wrap(out, MAGIC.length, HEADER_SIZE - MAGIC.length);
        headerBuf.putInt(width);
        headerBuf.putInt(height);
        headerBuf.putInt(rotation);
        headerBuf.putInt(iso);
        headerBuf.putLong(exposureTimeNs);
        headerBuf.putFloat(aperture);
        headerBuf.putFloat(focalLength);

        Image.Plane[] planes = image.getPlanes();
        copyPlane(planes[0], width, height, out, HEADER_SIZE);
        copyPlane(planes[1], uvWidth, uvHeight, out, HEADER_SIZE + ySize);
        copyPlane(planes[2], uvWidth, uvHeight, out, HEADER_SIZE + ySize + uvSize);
        return out;
    }

    @RequiresApi(api = Build.VERSION_CODES.LOLLIPOP)
    private static void copyPlane(Image.Plane plane, int planeWidth, int planeHeight, byte[] dst, int dstOffset) {
        ByteBuffer src = plane.getBuffer();
        src.rewind();
        int rowStride = plane.getRowStride();
        int pixelStride = plane.getPixelStride();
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
    private static void convertRow(byte[] data, int width, int uvWidth, int uvHeight, int ySize, int uvSize,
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
