package net.sourceforge.opencamera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** JXL fork: unit tests for JxlContainer. */
public class JxlContainerTest {
    private static final byte[] EXIF = "Exif\0\0MM\0*some tiff data".getBytes(StandardCharsets.ISO_8859_1);
    private static final byte[] CODESTREAM = new byte[] { (byte)0xFF, 0x0A, 1, 2, 3, 4, 5 };

    private static byte[] segment(int marker, byte[] content) {
        return ByteBuffer.allocate(4 + content.length).put((byte)0xFF).put((byte)marker).putShort((short)(2 + content.length)).put(content).array();
    }

    private static byte[] join(byte[]... parts) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for(byte[] part : parts)
            out.write(part);
        return out.toByteArray();
    }

    private static final byte[] SOI = new byte[] { (byte)0xFF, (byte)0xD8 };

    @Test
    public void testIsJxl() throws Exception {
        byte[] codestream = {(byte)0xff, 0x0a, 1, 2, 3};
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        JxlContainer.write(out, codestream, new byte[]{'E', 'x', 'i', 'f', 0, 0, 'I', 'I', 42, 0});
        byte[] container = out.toByteArray();
        org.junit.Assert.assertTrue(JxlContainer.isJxl(codestream, codestream.length));
        org.junit.Assert.assertTrue(JxlContainer.isJxl(container, container.length));
        org.junit.Assert.assertFalse(JxlContainer.isJxl(container, 11)); // too short to tell
        org.junit.Assert.assertFalse(JxlContainer.isJxl(new byte[]{(byte)0xff, (byte)0xd8, (byte)0xff, (byte)0xe1}, 4)); // JPEG
        org.junit.Assert.assertFalse(JxlContainer.isJxl(new byte[0], 0));
    }

    @Test
    public void findsExifAfterOtherSegments() throws IOException {
        byte[] jfif = segment(0xE0, "JFIF\0".getBytes(StandardCharsets.ISO_8859_1));
        byte[] xmp = segment(0xE1, "http://ns.adobe.com/xap/1.0/\0<x/>".getBytes(StandardCharsets.ISO_8859_1));
        byte[] fill = new byte[] { (byte)0xFF, (byte)0xFF };
        assertArrayEquals(EXIF, JxlContainer.getExifFromJpeg(join(SOI, jfif, xmp, fill, segment(0xE1, EXIF), segment(0xDB, new byte[10]))));
    }

    @Test
    public void damagedOrMissingExifGivesNull() throws IOException {
        assertNull(JxlContainer.getExifFromJpeg(new byte[0]));
        assertNull(JxlContainer.getExifFromJpeg(new byte[] { 1, 2, 3 }));
        assertNull(JxlContainer.getExifFromJpeg(SOI));
        // EXIF after the start of the image data isn't a real segment
        assertNull(JxlContainer.getExifFromJpeg(join(SOI, segment(0xDA, new byte[4]), segment(0xE1, EXIF))));
        // cut off at every possible position: never an exception, never partial EXIF
        byte[] jpeg = join(SOI, segment(0xE1, EXIF));
        for(int length = 0; length < jpeg.length; length++)
            assertNull(JxlContainer.getExifFromJpeg(Arrays.copyOf(jpeg, length)));
    }

    @Test
    public void containerHasValidBoxes() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(JxlContainer.write(out, CODESTREAM, EXIF));
        ByteBuffer file = ByteBuffer.wrap(out.toByteArray());
        // walk through the boxes as a reader would
        assertArrayEquals(new byte[] { 0x0D, 0x0A, (byte)0x87, 0x0A }, readBox(file, "JXL "));
        assertArrayEquals("jxl \0\0\0\0jxl ".getBytes(StandardCharsets.ISO_8859_1), readBox(file, "ftyp"));
        byte[] exif_box = readBox(file, "Exif");
        assertArrayEquals(new byte[4], Arrays.copyOf(exif_box, 4));
        assertArrayEquals(Arrays.copyOfRange(EXIF, 6, EXIF.length), Arrays.copyOfRange(exif_box, 4, exif_box.length));
        assertArrayEquals(CODESTREAM, readBox(file, "jxlc"));
        assertFalse(file.hasRemaining());
    }

    private static byte[] readBox(ByteBuffer file, String expected_type) {
        int size = file.getInt();
        byte[] type = new byte[4];
        file.get(type);
        assertEquals(expected_type, new String(type, StandardCharsets.ISO_8859_1));
        byte[] content = new byte[size - 8];
        file.get(content);
        return content;
    }

    @Test
    public void withoutExifOrAlreadyContainerIsUnchanged() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertFalse(JxlContainer.write(out, CODESTREAM, null));
        assertArrayEquals(CODESTREAM, out.toByteArray());

        ByteArrayOutputStream container = new ByteArrayOutputStream();
        JxlContainer.write(container, CODESTREAM, EXIF);
        out.reset();
        assertFalse(JxlContainer.write(out, container.toByteArray(), EXIF));
        assertArrayEquals(container.toByteArray(), out.toByteArray());
    }
}
