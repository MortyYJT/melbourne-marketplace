package com.melbournemarketplace.listing;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.stream.MemoryCacheImageOutputStream;

/** Builds small real JPEGs (ImageIO is test-only; production code never decodes pixels). */
final class JpegFixtures {
    private JpegFixtures() {}

    static byte[] jpeg(int width, int height, boolean progressive, int imageType) throws IOException {
        var image = new BufferedImage(width, height, imageType);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) image.setRGB(x, y, (x * 7) << 16 | (y * 5) << 8 | ((x + y) & 0xFF));
        }
        var writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        var param = writer.getDefaultWriteParam();
        param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
        param.setCompressionQuality(0.8f);
        if (progressive) param.setProgressiveMode(ImageWriteParam.MODE_DEFAULT);
        var bytes = new ByteArrayOutputStream();
        try (var out = new MemoryCacheImageOutputStream(bytes)) {
            writer.setOutput(out);
            writer.write(null, new IIOImage(image, null, null), param);
        }
        writer.dispose();
        return bytes.toByteArray();
    }

    static byte[] jpeg(int width, int height) throws IOException {
        return jpeg(width, height, false, BufferedImage.TYPE_INT_RGB);
    }

    /** A segment is marker byte + 2-byte length + payload. */
    static byte[] segment(int marker, byte[] payload) {
        var out = new ByteArrayOutputStream();
        out.write(0xFF);
        out.write(marker);
        out.write((payload.length + 2) >> 8);
        out.write((payload.length + 2) & 0xFF);
        out.writeBytes(payload);
        return out.toByteArray();
    }

    /** Inserts segments right after SOI, where EXIF/XMP normally sit. */
    static byte[] withSegmentsAfterSoi(byte[] jpeg, byte[]... segments) {
        var out = new ByteArrayOutputStream();
        out.write(jpeg, 0, 2);
        for (var segment : segments) out.writeBytes(segment);
        out.write(jpeg, 2, jpeg.length - 2);
        return out.toByteArray();
    }

    static byte[] exifWithGps() {
        var payload = new ByteArrayOutputStream();
        payload.writeBytes("Exif\0\0".getBytes(StandardCharsets.US_ASCII));
        payload.writeBytes("GPSLatitude=-37.8136;GPSLongitude=144.9631".getBytes(StandardCharsets.US_ASCII));
        return segment(0xE1, payload.toByteArray());
    }

    static byte[] append(byte[] jpeg, byte[] trailer) {
        var out = new ByteArrayOutputStream();
        out.writeBytes(jpeg);
        out.writeBytes(trailer);
        return out.toByteArray();
    }

    static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) if (haystack[i + j] != needle[j]) continue outer;
            return i;
        }
        return -1;
    }

    /** Index of the first segment with this marker, walking segments (not scanning bytes). */
    static int findSegment(byte[] jpeg, int marker) {
        int i = 2;
        while (i + 3 < jpeg.length) {
            int m = jpeg[i + 1] & 0xFF;
            if (m == marker) return i;
            if (m == 0xDA || m == 0xD9) return -1;
            i += 2 + (((jpeg[i + 2] & 0xFF) << 8) | (jpeg[i + 3] & 0xFF));
        }
        return -1;
    }

    /** Positions of the markers that end each scan's entropy-coded data (the next segment or EOI). */
    static java.util.List<Integer> scanEnds(byte[] jpeg) {
        var ends = new java.util.ArrayList<Integer>();
        int i = 2;
        while (i + 3 < jpeg.length) {
            int marker = jpeg[i + 1] & 0xFF;
            if (marker == 0xD9) break;
            i += 2 + (((jpeg[i + 2] & 0xFF) << 8) | (jpeg[i + 3] & 0xFF));
            if (marker != 0xDA) continue;
            while (!((jpeg[i] & 0xFF) == 0xFF && (jpeg[i + 1] & 0xFF) != 0 && ((jpeg[i + 1] & 0xFF) < 0xD0 || (jpeg[i + 1] & 0xFF) > 0xD7))) i++;
            ends.add(i);
        }
        return ends;
    }

    /** Inserts the segments at every given position (ascending), e.g. after each scan. */
    static byte[] insertAt(byte[] jpeg, java.util.List<Integer> positions, byte[]... segments) {
        var out = new ByteArrayOutputStream();
        int from = 0;
        for (int position : positions) {
            out.write(jpeg, from, position - from);
            for (var segment : segments) out.writeBytes(segment);
            from = position;
        }
        out.write(jpeg, from, jpeg.length - from);
        return out.toByteArray();
    }

    static byte[] concat(byte[]... parts) {
        var out = new ByteArrayOutputStream();
        for (var part : parts) out.writeBytes(part);
        return out.toByteArray();
    }

    /** The segment (marker through end of payload) starting at {@code at}. */
    static byte[] segmentAt(byte[] jpeg, int at) {
        int length = ((jpeg[at + 2] & 0xFF) << 8) | (jpeg[at + 3] & 0xFF);
        return java.util.Arrays.copyOfRange(jpeg, at, at + 2 + length);
    }
}
