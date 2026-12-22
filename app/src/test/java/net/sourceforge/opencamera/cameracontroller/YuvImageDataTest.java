package net.sourceforge.opencamera.cameracontroller;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** JXL fork: unit tests for the YUV packet format and the YUV to RGB conversion. */
public class YuvImageDataTest {

    /** Converts a whole packet the way decodeToBitmap() does, without a Bitmap. */
    private static int[] convert(byte[] packet, int width, int height, int step) {
        int uv_width = (width + 1) / 2, uv_height = (height + 1) / 2;
        int out_width = width / step, out_height = height / step;
        int[] out = new int[out_width * out_height];
        for(int y = 0; y < out_height; y++)
            YuvImageData.convertRow(packet, width, uv_width, uv_height, width * height, uv_width * uv_height, step, out_width, y, out, y * out_width);
        return out;
    }

    private static byte[] uniform(int width, int height, int y, int u, int v) {
        byte[] packet = YuvImageData.createPacket(width, height, 0, new YuvImageData.Metadata());
        int y_end = YuvImageData.HEADER_SIZE + width * height;
        int uv_size = ((width + 1) / 2) * ((height + 1) / 2);
        Arrays.fill(packet, YuvImageData.HEADER_SIZE, y_end, (byte)y);
        Arrays.fill(packet, y_end, y_end + uv_size, (byte)u);
        Arrays.fill(packet, y_end + uv_size, y_end + 2 * uv_size, (byte)v);
        return packet;
    }

    private static void assertColor(int r, int g, int b, int argb) {
        String message = "expected " + r + "," + g + "," + b + " but was " + Integer.toHexString(argb);
        assertEquals(message, 0xFF, argb >>> 24);
        assertEquals(message, r, (argb >> 16) & 0xFF, 2);
        assertEquals(message, g, (argb >> 8) & 0xFF, 2);
        assertEquals(message, b, argb & 0xFF, 2);
    }

    @Test
    public void greyStaysExactlyGrey() {
        for(int y = 0; y <= 255; y++)
            assertEquals(0xFF000000 | y * 0x010101, convert(uniform(2, 2, y, 128, 128), 2, 2, 1)[0]);
    }

    @Test
    public void primaryColors() {
        // full-range BT.601 (JPEG) values of pure colours
        assertColor(255, 0, 0, convert(uniform(4, 4, 76, 85, 255), 4, 4, 1)[5]);
        assertColor(0, 255, 0, convert(uniform(4, 4, 150, 44, 21), 4, 4, 1)[5]);
        assertColor(0, 0, 255, convert(uniform(4, 4, 29, 255, 107), 4, 4, 1)[5]);
    }

    @Test
    public void oddSizesAndSubsamplingStayInBounds() {
        for(int width = 1; width <= 5; width++) {
            for(int height = 1; height <= 5; height++) {
                for(int step = 1; step <= Math.min(width, height); step++) {
                    for(int argb : convert(uniform(width, height, 100, 128, 128), width, height, step))
                        assertEquals(0xFF646464, argb);
                }
            }
        }
    }

    @Test
    public void subsamplingPicksTheRightPixels() {
        byte[] packet = uniform(8, 8, 0, 128, 128);
        for(int i = 0; i < 64; i++)
            packet[YuvImageData.HEADER_SIZE + i] = (byte)i;
        int[] out = convert(packet, 8, 8, 4);
        assertArrayEquals(new int[] { 0xFF000000, 0xFF040404, 0xFF202020, 0xFF242424 }, out);
    }

    @Test
    public void copyPlaneRemovesPaddingAndInterleaving() {
        // 3x2 pixels, row stride 8, no padding after the last row (as Camera2 delivers it)
        ByteBuffer planar = ByteBuffer.wrap(new byte[] { 1, 2, 3, 0, 0, 0, 0, 0, 4, 5, 6 });
        byte[] out = new byte[7];
        YuvImageData.copyPlane(planar, 8, 1, 3, 2, out, 1);
        assertArrayEquals(new byte[] { 0, 1, 2, 3, 4, 5, 6 }, out);
        // the same with interleaved chroma (pixel stride 2)
        ByteBuffer interleaved = ByteBuffer.wrap(new byte[] { 1, 9, 2, 9, 3, 9, 0, 0, 4, 9, 5, 9, 6 });
        out = new byte[7];
        YuvImageData.copyPlane(interleaved, 8, 2, 3, 2, out, 1);
        assertArrayEquals(new byte[] { 0, 1, 2, 3, 4, 5, 6 }, out);
    }

    @Test
    public void headerRoundTrip() throws IllegalAccessException {
        // give every metadata field a different value, so mixed up or forgotten fields are noticed
        YuvImageData.Metadata meta = new YuvImageData.Metadata();
        int value = 10;
        for(java.lang.reflect.Field field : YuvImageData.Metadata.class.getFields()) {
            if( field.getType() == int.class )
                field.setInt(meta, value++);
            else if( field.getType() == long.class )
                field.setLong(meta, value++);
            else if( field.getType() == float.class )
                field.setFloat(meta, value++ + 0.5f);
        }
        byte[] packet = YuvImageData.createPacket(4080, 3072, 270, meta);
        assertEquals(YuvImageData.getPacketSize(4080, 3072), packet.length);
        assertTrue(YuvImageData.isYuvPacket(packet));
        YuvImageData.Header header = YuvImageData.parseHeader(packet);
        assertEquals(4080, header.width);
        assertEquals(3072, header.height);
        assertEquals(270, header.rotation);
        for(java.lang.reflect.Field field : YuvImageData.Metadata.class.getFields())
            assertEquals(field.getName(), field.get(meta), field.get(header.meta));
    }

    @Test
    public void jpegIsNotAYuvPacket() {
        byte[] jpeg = new byte[1000];
        jpeg[0] = (byte)0xFF;
        jpeg[1] = (byte)0xD8;
        assertFalse(YuvImageData.isYuvPacket(jpeg));
        assertFalse(YuvImageData.isYuvPacket(null));
        assertFalse(YuvImageData.isYuvPacket(new byte[3]));
    }
}
