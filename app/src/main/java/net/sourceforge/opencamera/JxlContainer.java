package net.sourceforge.opencamera;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;

/** JXL fork: byte-level helpers to embed EXIF into JPEG XL files. Free of Android dependencies, so covered
 *  by unit tests (JxlContainerTest).
 */
class JxlContainer {
    /** Identifier at the start of the EXIF segment of a JPEG; not part of the EXIF (TIFF) data itself. */
    private static final byte[] EXIF_IDENTIFIER = new byte[] { 'E', 'x', 'i', 'f', 0, 0 };

    /** JXL signature box (12 bytes) followed by the file type box (20 bytes), the start of every JXL
     *  container file. */
    private static final byte[] SIGNATURE_AND_FTYP = new byte[] {
        0, 0, 0, 0x0C, 'J', 'X', 'L', ' ', 0x0D, 0x0A, (byte)0x87, 0x0A,
        0, 0, 0, 0x14, 'f', 't', 'y', 'p', 'j', 'x', 'l', ' ', 0, 0, 0, 0, 'j', 'x', 'l', ' '
    };

    private JxlContainer() {
    }

    /** Whether a file starting with this data is a JXL file: either a container or a bare codestream.
     *  @param length Number of valid bytes in data.
     */
    static boolean isJxl(byte[] data, int length) {
        if( length >= 2 && (data[0] & 0xff) == 0xff && data[1] == 0x0a )
            return true; // codestream
        final byte[] signature = {0, 0, 0, 0x0c, 'J', 'X', 'L', ' ', 0x0d, 0x0a, (byte)0x87, 0x0a};
        if( length < signature.length )
            return false;
        for(int i=0;i<signature.length;i++) {
            if( data[i] != signature[i] )
                return false;
        }
        return true;
    }

    /** Returns the content of a JPEG's EXIF (APP1) segment including the "Exif\0\0" identifier, as also
     *  expected by HeifWriter/AvifWriter.addExifData(), or null if there is none or the data is damaged.
     */
    static byte[] getExifFromJpeg(byte[] jpeg) {
        if( jpeg.length < 2 || (jpeg[0] & 0xFF) != 0xFF || (jpeg[1] & 0xFF) != 0xD8 )
            return null; // not a JPEG
        int i = 2;
        while( i < jpeg.length && (jpeg[i] & 0xFF) == 0xFF ) {
            // a marker can be preceded by any number of 0xFF fill bytes
            while( i < jpeg.length && (jpeg[i] & 0xFF) == 0xFF ) {
                i++;
            }
            if( i >= jpeg.length )
                return null;
            int marker = jpeg[i++] & 0xFF;
            if( marker == 0xDA || marker == 0xD9 )
                return null; // start of image data / end of image: no EXIF after this
            if( marker == 0x01 || (marker >= 0xD0 && marker <= 0xD8) )
                continue; // markers without a length field
            if( i + 1 >= jpeg.length )
                return null;
            int length = ((jpeg[i] & 0xFF) << 8) | (jpeg[i + 1] & 0xFF); // includes these 2 bytes
            if( length < 2 || i + length > jpeg.length )
                return null;
            if( marker == 0xE1 && length >= 2 + EXIF_IDENTIFIER.length ) {
                byte[] content = Arrays.copyOfRange(jpeg, i + 2, i + length);
                if( Arrays.equals(Arrays.copyOf(content, EXIF_IDENTIFIER.length), EXIF_IDENTIFIER) )
                    return content;
                // else e.g. XMP, which also uses APP1
            }
            i += length;
        }
        return null;
    }

    /** Writes a JXL codestream as a container file with an Exif box. The codestream is written directly,
     *  without a second copy in memory.
     *  @param exif As returned by getExifFromJpeg().
     *  @return false if the JXL data was written unchanged without EXIF: because exif is null or empty,
     *          or because the encoder already returned a container.
     */
    static boolean write(OutputStream out, byte[] codestream, byte[] exif) throws IOException {
        boolean is_container = codestream.length >= 12 && Arrays.equals(Arrays.copyOf(codestream, 12), Arrays.copyOf(SIGNATURE_AND_FTYP, 12));
        if( exif == null || exif.length <= EXIF_IDENTIFIER.length || is_container ) {
            out.write(codestream);
            return false;
        }
        out.write(SIGNATURE_AND_FTYP);
        // Exif box: 4 bytes offset to the TIFF header (0), then the EXIF data without the JPEG identifier
        int tiff_length = exif.length - EXIF_IDENTIFIER.length;
        writeBoxHeader(out, "Exif", 4 + tiff_length);
        out.write(new byte[4]);
        out.write(exif, EXIF_IDENTIFIER.length, tiff_length);
        // the image itself
        writeBoxHeader(out, "jxlc", codestream.length);
        out.write(codestream);
        return true;
    }

    /** Writes the 8 byte header of a box: total size including the header (big endian), then the type. */
    private static void writeBoxHeader(OutputStream out, String type, int content_length) throws IOException {
        int size = 8 + content_length;
        out.write(new byte[] {
            (byte)(size >>> 24), (byte)(size >>> 16), (byte)(size >>> 8), (byte)size,
            (byte)type.charAt(0), (byte)type.charAt(1), (byte)type.charAt(2), (byte)type.charAt(3)
        });
    }
}
