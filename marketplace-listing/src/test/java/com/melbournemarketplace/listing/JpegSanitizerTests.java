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

    static final byte[] GPS = JpegFixtures.exifWithGps();

    @Test
    void metadataAfterTheScanAndBetweenProgressiveScansIsDropped() throws Exception {
        for (boolean progressive : new boolean[] {false, true}) {
            byte[] jpeg = JpegFixtures.jpeg(96, 64, progressive, BufferedImage.TYPE_INT_RGB);
            var ends = JpegFixtures.scanEnds(jpeg);
            if (progressive) assertThat(ends.size()).as("progressive has several scans").isGreaterThan(1);
            byte[] dirty = JpegFixtures.insertAt(jpeg, ends, GPS, JpegFixtures.segment(0xFE, "owner".getBytes()), JpegFixtures.segment(0xE2, "ICC_PROFILE\0".getBytes()));
            assertThat(JpegFixtures.indexOf(dirty, "GPSLatitude".getBytes())).isPositive();
            var stored = sanitise(dirty, IMAGE).bytes();
            assertThat(JpegFixtures.indexOf(stored, "GPSLatitude".getBytes())).isEqualTo(-1);
            assertThat(JpegFixtures.indexOf(stored, "owner".getBytes())).isEqualTo(-1);
            assertThat(ImageIO.read(new ByteArrayInputStream(stored)).getWidth()).isEqualTo(96);
        }
    }

    @Test
    void thumbnailsAreSanitisedToo() throws Exception {
        byte[] dirty = JpegFixtures.withSegmentsAfterSoi(JpegFixtures.jpeg(80, 60), GPS);
        assertThat(JpegFixtures.indexOf(sanitise(dirty, THUMB).bytes(), "GPSLatitude".getBytes())).isEqualTo(-1);
    }

    @Test
    void garbageBetweenSegmentsIsRejected() throws Exception {
        byte[] jpeg = JpegFixtures.jpeg(32, 32);
        assertRejected(JpegFixtures.withSegmentsAfterSoi(jpeg, "xyz".getBytes()), IMAGE);
        int dqt = JpegFixtures.findSegment(jpeg, 0xDB);
        byte[] afterDqt = JpegFixtures.insertAt(jpeg, java.util.List.of(dqt + JpegFixtures.segmentAt(jpeg, dqt).length), "junk".getBytes());
        assertRejected(afterDqt, IMAGE);
    }

    @Test
    void scanBeforeFrameHeaderIsRejected() throws Exception {
        byte[] jpeg = JpegFixtures.jpeg(32, 32);
        int sof = JpegFixtures.findSegment(jpeg, 0xC0);
        int length = JpegFixtures.segmentAt(jpeg, sof).length;
        byte[] withoutFrame = JpegFixtures.concat(Arrays.copyOfRange(jpeg, 0, sof), Arrays.copyOfRange(jpeg, sof + length, jpeg.length));
        assertRejected(withoutFrame, IMAGE);
    }

    @Test
    void aSegmentLengthOfFfffThatRunsOutOfBytesIsTruncated() {
        byte[] bytes = JpegFixtures.concat(new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE1, (byte) 0xFF, (byte) 0xFF}, new byte[100]);
        assertRejected(bytes, IMAGE);
    }

    @Test
    void keptSegmentsMustHaveTheExactStructureOfTheirType() throws Exception {
        byte[] jpeg = JpegFixtures.jpeg(32, 32);
        int dqt = JpegFixtures.findSegment(jpeg, 0xDB), dht = JpegFixtures.findSegment(jpeg, 0xC4), sos = JpegFixtures.findSegment(jpeg, 0xDA);
        int sof = JpegFixtures.findSegment(jpeg, 0xC0);
        byte[] goodDqt = JpegFixtures.segmentAt(jpeg, dqt), goodDht = JpegFixtures.segmentAt(jpeg, dht);
        // A 64 KiB DQT is a free-form container, not a table.
        assertRejected(JpegFixtures.withSegmentsAfterSoi(jpeg, JpegFixtures.segment(0xDB, new byte[65533])), IMAGE);
        // A table with trailing junk, a wrong precision nibble, an empty table list.
        byte[] junkDqt = JpegFixtures.concat(Arrays.copyOfRange(goodDqt, 4, goodDqt.length), new byte[] {1, 2, 3});
        assertRejected(JpegFixtures.withSegmentsAfterSoi(jpeg, JpegFixtures.segment(0xDB, junkDqt)), IMAGE);
        byte[] precision2 = Arrays.copyOfRange(goodDqt, 4, goodDqt.length);
        precision2[0] = 0x20;
        assertRejected(JpegFixtures.withSegmentsAfterSoi(jpeg, JpegFixtures.segment(0xDB, precision2)), IMAGE);
        assertRejected(JpegFixtures.withSegmentsAfterSoi(jpeg, JpegFixtures.segment(0xDB, new byte[0])), IMAGE);
        // DHT: symbols not matching the counts, and a table that is cut short.
        byte[] htPayload = Arrays.copyOfRange(goodDht, 4, goodDht.length);
        assertRejected(JpegFixtures.withSegmentsAfterSoi(jpeg, JpegFixtures.segment(0xC4, JpegFixtures.concat(htPayload, new byte[] {9}))), IMAGE);
        assertRejected(JpegFixtures.withSegmentsAfterSoi(jpeg, JpegFixtures.segment(0xC4, Arrays.copyOf(htPayload, htPayload.length - 1))), IMAGE);
        assertRejected(JpegFixtures.withSegmentsAfterSoi(jpeg, JpegFixtures.segment(0xC4, new byte[40])), IMAGE);
        // DRI is exactly two bytes.
        assertRejected(JpegFixtures.withSegmentsAfterSoi(jpeg, JpegFixtures.segment(0xDD, new byte[] {0, 8, 0})), IMAGE);
        sanitise(JpegFixtures.withSegmentsAfterSoi(jpeg, JpegFixtures.segment(0xDD, new byte[] {0, 0})), IMAGE);
        // SOS: component count, unknown and duplicate component ids, wrong length.
        int sosLength = JpegFixtures.segmentAt(jpeg, sos).length;
        for (int[] edit : new int[][] {{4, 2}, {4, 4}, {5, 77}, {7, 1}}) {       // payload byte index = at + 4 + n
            byte[] bad = jpeg.clone();
            bad[sos + edit[0]] = (byte) edit[1];
            assertRejected(bad, IMAGE);
        }
        assertThat(sosLength).isEqualTo(2 + 12);
        byte[] longSos = JpegFixtures.concat(Arrays.copyOfRange(jpeg, 0, sos), JpegFixtures.segment(0xDA, concatPayload(jpeg, sos, new byte[] {0, 0})), Arrays.copyOfRange(jpeg, sos + sosLength, jpeg.length));
        assertRejected(longSos, IMAGE);
        // Sampling factor 0 and a frame whose components repeat an id.
        byte[] zeroSampling = jpeg.clone();
        zeroSampling[sof + 11] = 0;
        assertRejected(zeroSampling, IMAGE);
        byte[] repeatedId = jpeg.clone();
        repeatedId[sof + 13] = repeatedId[sof + 10];
        assertRejected(repeatedId, IMAGE);
    }

    static byte[] concatPayload(byte[] jpeg, int at, byte[] extra) {
        byte[] segment = JpegFixtures.segmentAt(jpeg, at);
        return JpegFixtures.concat(Arrays.copyOfRange(segment, 4, segment.length), extra);
    }

    @Test
    void thereAreCapsOnSegmentCountAndOnKeptHeaderBytes() throws Exception {
        byte[] jpeg = JpegFixtures.jpeg(32, 32);
        byte[] validDqt = JpegFixtures.segmentAt(jpeg, JpegFixtures.findSegment(jpeg, 0xDB));
        byte[][] manyTables = new byte[200][];
        Arrays.fill(manyTables, validDqt);
        assertRejected(JpegFixtures.withSegmentsAfterSoi(jpeg, manyTables), IMAGE);               // valid tables, too many bytes
        byte[][] manyComments = new byte[300][];
        Arrays.fill(manyComments, JpegFixtures.segment(0xFE, new byte[0]));
        assertRejected(JpegFixtures.withSegmentsAfterSoi(jpeg, manyComments), IMAGE);              // dropped segments are counted too
        sanitise(JpegFixtures.withSegmentsAfterSoi(jpeg, validDqt, validDqt), IMAGE);              // a few redefinitions are fine
    }
}
