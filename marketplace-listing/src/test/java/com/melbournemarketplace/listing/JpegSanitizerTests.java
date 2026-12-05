package com.melbournemarketplace.listing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.melbournemarketplace.common.BusinessException;
import com.melbournemarketplace.common.ErrorCode;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;

class JpegSanitizerTests {
    static final JpegSanitizer.Limits IMAGE = new JpegSanitizer.Limits(2048, 4_000_000);
    static final JpegSanitizer.Limits THUMB = new JpegSanitizer.Limits(512, 512 * 512);

    record Output(JpegSanitizer.Result result, byte[] bytes) {}

    static Output sanitise(byte[] input, JpegSanitizer.Limits limits) throws IOException {
        var out = new ByteArrayOutputStream();
        var result = JpegSanitizer.sanitise(new ByteArrayInputStream(input), out, limits);
        return new Output(result, out.toByteArray());
    }

    static void assertRejected(byte[] input, JpegSanitizer.Limits limits) {
        assertThatThrownBy(() -> sanitise(input, limits)).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.UNPROCESSABLE_CONTENT));
    }

    @Test
    void cleanJpegIsKeptByteForByteAndReportsDimensions() throws Exception {
        byte[] jpeg = JpegFixtures.jpeg(64, 48);
        var output = sanitise(jpeg, IMAGE);
        assertThat(output.result().width()).isEqualTo(64);
        assertThat(output.result().height()).isEqualTo(48);
        assertThat(output.result().bytes()).isEqualTo(output.bytes().length);
        // ImageIO writes a JFIF APP0, which is metadata too, so compare the pixels instead of the bytes.
        assertThat(JpegFixtures.findSegment(output.bytes(), 0xE0)).isEqualTo(-1);
        var before = ImageIO.read(new ByteArrayInputStream(jpeg));
        var after = ImageIO.read(new ByteArrayInputStream(output.bytes()));
        for (int y = 0; y < 48; y++) for (int x = 0; x < 64; x++) assertThat(after.getRGB(x, y)).isEqualTo(before.getRGB(x, y));
    }

    @Test
    void exifGpsXmpIccAndCommentSegmentsAreDropped() throws Exception {
        byte[] jpeg = JpegFixtures.withSegmentsAfterSoi(JpegFixtures.jpeg(32, 32),
                JpegFixtures.exifWithGps(), JpegFixtures.segment(0xE1, "http://ns.adobe.com/xap/1.0/\0secret-xmp".getBytes()),
                JpegFixtures.segment(0xE2, "ICC_PROFILE\0".getBytes()), JpegFixtures.segment(0xED, "Photoshop 3.0\0".getBytes()),
                JpegFixtures.segment(0xFE, "owner: someone".getBytes()));
        var stored = sanitise(jpeg, IMAGE).bytes();
        for (String needle : new String[] {"Exif", "GPSLatitude", "xap", "secret-xmp", "ICC_PROFILE", "Photoshop", "owner:"}) {
            assertThat(JpegFixtures.indexOf(stored, needle.getBytes())).as(needle).isEqualTo(-1);
        }
        for (int marker : new int[] {0xE0, 0xE1, 0xE2, 0xED, 0xFE}) assertThat(JpegFixtures.findSegment(stored, marker)).isEqualTo(-1);
        assertThat(ImageIO.read(new ByteArrayInputStream(stored))).isNotNull();
    }

    @Test
    void bytesAfterEoiAreDropped() throws Exception {
        byte[] jpeg = JpegFixtures.jpeg(16, 16);
        byte[] polyglot = JpegFixtures.append(jpeg, "PK\u0003\u0004<script>alert(1)</script>".getBytes());
        var stored = sanitise(polyglot, IMAGE).bytes();
        assertThat(JpegFixtures.indexOf(stored, "<script>".getBytes())).isEqualTo(-1);
        assertThat(stored[stored.length - 2]).isEqualTo((byte) 0xFF);
        assertThat(stored[stored.length - 1]).isEqualTo((byte) 0xD9);
    }

    @Test
    void progressiveAndGrayscaleAreAccepted() throws Exception {
        var progressive = sanitise(JpegFixtures.jpeg(80, 60, true, BufferedImage.TYPE_INT_RGB), IMAGE);
        assertThat(JpegFixtures.findSegment(progressive.bytes(), 0xC2)).isPositive();
        assertThat(ImageIO.read(new ByteArrayInputStream(progressive.bytes())).getWidth()).isEqualTo(80);
        var gray = sanitise(JpegFixtures.jpeg(40, 40, false, BufferedImage.TYPE_BYTE_GRAY), IMAGE);
        assertThat(gray.result().width()).isEqualTo(40);
    }

    @Test
    void restartMarkersAndByteStuffingInsideScanDataSurvive() throws Exception {
        // Noise forces FF00 stuffing; the sanitiser must not mistake it for a marker.
        var noise = new BufferedImage(120, 120, BufferedImage.TYPE_INT_RGB);
        var random = new java.util.Random(7);
        for (int y = 0; y < 120; y++) for (int x = 0; x < 120; x++) noise.setRGB(x, y, random.nextInt(1 << 24));
        var raw = new ByteArrayOutputStream();
        ImageIO.write(noise, "jpeg", raw);
        var stored = sanitise(raw.toByteArray(), IMAGE).bytes();
        var before = ImageIO.read(new ByteArrayInputStream(raw.toByteArray()));
        var after = ImageIO.read(new ByteArrayInputStream(stored));
        for (int y = 0; y < 120; y++) for (int x = 0; x < 120; x++) assertThat(after.getRGB(x, y)).isEqualTo(before.getRGB(x, y));
    }

    @Test
    void notAJpegIsRejected() {
        assertRejected("GIF89a....".getBytes(), IMAGE);
        assertRejected(new byte[0], IMAGE);
        assertRejected(new byte[] {(byte) 0x89, 'P', 'N', 'G'}, IMAGE);
        assertRejected("<html>".getBytes(), IMAGE);
    }

    @Test
    void truncatedJpegIsRejectedAtEveryCutPoint() throws Exception {
        byte[] jpeg = JpegFixtures.jpeg(24, 24);
        for (int cut : new int[] {1, 2, 3, 5, 20, jpeg.length / 2, jpeg.length - 3, jpeg.length - 1}) {
            assertRejected(Arrays.copyOf(jpeg, cut), IMAGE);
        }
    }

    @Test
    void jpegWithoutScanIsRejected() {
        assertRejected(new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xD9}, IMAGE);
    }

    @Test
    void dimensionLimitsApplyPerSideAndInTotalPixels() throws Exception {
        assertRejected(JpegFixtures.jpeg(2049, 8), IMAGE);
        assertRejected(JpegFixtures.jpeg(8, 2049), IMAGE);
        assertRejected(JpegFixtures.jpeg(2048, 2048), IMAGE); // 4.19 MP > 4 MP
        sanitise(JpegFixtures.jpeg(2000, 2000), IMAGE); // exactly 4 MP is allowed
        assertRejected(JpegFixtures.jpeg(513, 10), THUMB);
        sanitise(JpegFixtures.jpeg(512, 300), THUMB);
    }

    @Test
    void unsupportedEncodingsAreRejected() throws Exception {
        byte[] jpeg = JpegFixtures.jpeg(16, 16);
        int sof = JpegFixtures.findSegment(jpeg, 0xC0);
        byte[] arithmetic = jpeg.clone();
        arithmetic[sof + 1] = (byte) 0xC9; // SOF9: arithmetic coding
        assertRejected(arithmetic, IMAGE);
        byte[] lossless = jpeg.clone();
        lossless[sof + 1] = (byte) 0xC3;
        assertRejected(lossless, IMAGE);
        byte[] twelveBit = jpeg.clone();
        twelveBit[sof + 4] = 12; // precision
        assertRejected(twelveBit, IMAGE);
        byte[] fourComponents = jpeg.clone();
        fourComponents[sof + 9] = 4; // component count (CMYK)
        assertRejected(fourComponents, IMAGE);
        byte[] zeroHeight = jpeg.clone();
        zeroHeight[sof + 5] = 0;
        zeroHeight[sof + 6] = 0;
        assertRejected(zeroHeight, IMAGE);
    }

    @Test
    void secondFrameHeaderIsRejected() throws Exception {
        byte[] jpeg = JpegFixtures.jpeg(16, 16);
        int sof = JpegFixtures.findSegment(jpeg, 0xC0);
        int length = ((jpeg[sof + 2] & 0xFF) << 8 | (jpeg[sof + 3] & 0xFF)) + 2;
        byte[] duplicated = JpegFixtures.withSegmentsAfterSoi(jpeg, Arrays.copyOfRange(jpeg, sof, sof + length));
        assertRejected(duplicated, IMAGE);
    }

    @Test
    void segmentLengthBelowTwoIsRejected() {
        assertRejected(new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE1, 0, 1, 0, 0}, IMAGE);
    }
}
