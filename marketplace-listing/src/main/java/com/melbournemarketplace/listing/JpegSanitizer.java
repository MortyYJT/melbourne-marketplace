package com.melbournemarketplace.listing;

import com.melbournemarketplace.common.BusinessException;
import com.melbournemarketplace.common.ErrorCode;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Validates a JPEG at marker level and rewrites it without metadata (ADR-013).
 *
 * <p>It never decodes pixels: only headers are read and the entropy-coded data is copied through a
 * small buffer, so memory use does not depend on the image. Kept segments are the ones a decoder
 * needs (DQT, DHT, DRI, SOF, SOS + scan data, EOI), and each one's payload must have exactly the
 * structure the standard gives it, so none can carry free-form bytes; their number and total size
 * are capped too. Every APPn (EXIF/GPS, XMP, ICC), COM and any other segment is dropped, as is
 * everything after EOI, so the output is lossless. The entropy-coded scan data is opaque without
 * decoding, so it is copied as is: it can hold arbitrary bytes, but only inside the image's size cap.
 */
final class JpegSanitizer {
    record Limits(int maxSide, long maxPixels) {}

    record Result(int width, int height, long bytes) {}

    private static final int SOI = 0xD8, EOI = 0xD9, SOS = 0xDA, DQT = 0xDB, DRI = 0xDD, DHT = 0xC4;
    private static final int SOF0 = 0xC0, SOF1 = 0xC1, SOF2 = 0xC2;
    // A real file has a handful of kept headers (a progressive one repeats DHT per scan): well under these.
    private static final int MAX_SEGMENTS = 256, MAX_KEPT_SEGMENTS = 128, MAX_KEPT_BYTES = 16 * 1024;

    private final InputStream in;
    private final CountingOutputStream out;
    private int[] componentIds = new int[0];
    private int segments, keptSegments, keptBytes;

    private JpegSanitizer(InputStream in, OutputStream out) {
        this.in = new BufferedInputStream(in, 8192);
        this.out = new CountingOutputStream(new BufferedOutputStream(out, 8192));
    }

    static Result sanitise(InputStream in, OutputStream out, Limits limits) throws IOException {
        try {
            return new JpegSanitizer(in, out).run(limits);
        } catch (EOFException truncated) {
            throw invalid("JPEG is truncated.");
        }
    }

    private Result run(Limits limits) throws IOException {
        if (read() != 0xFF || read() != SOI) throw invalid("Not a JPEG.");
        out.write(0xFF);
        out.write(SOI);
        int width = 0, height = 0;
        boolean sawFrame = false, sawScan = false;
        int marker = nextMarker();
        while (true) {
            if (marker == EOI) {
                if (!sawScan) throw invalid("JPEG has no image data.");
                out.write(0xFF);
                out.write(EOI);
                out.flush();
                return new Result(width, height, out.count);
            }
            if (marker == SOI || (marker >= 0xD0 && marker <= 0xD7) || marker == 0x01) {
                throw invalid("Unexpected marker.");
            }
            if (++segments > MAX_SEGMENTS) throw invalid("JPEG has too many segments.");
            int length = (read() << 8) | read();
            if (length < 2) throw invalid("Invalid segment length.");
            byte[] payload = in.readNBytes(length - 2);
            if (payload.length != length - 2) throw new EOFException();
            switch (marker) {
                case SOF0, SOF1, SOF2 -> {
                    if (sawFrame) throw invalid("JPEG has more than one frame header.");
                    sawFrame = true;
                    width = frameWidth(payload);
                    height = frameHeight(payload);
                    checkFrame(payload, width, height, limits);
                    componentIds = componentIds(payload);
                    keep(marker, length, payload);
                }
                // Arithmetic coding (DAC) and every other SOF flavour (lossless, hierarchical, differential).
                case 0xCC, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF ->
                        throw invalid("Unsupported JPEG encoding.");
                case DQT -> { checkQuantizationTables(payload); keep(marker, length, payload); }
                case DHT -> { checkHuffmanTables(payload); keep(marker, length, payload); }
                case DRI -> {
                    if (payload.length != 2) throw invalid("Invalid restart interval.");
                    keep(marker, length, payload);
                }
                case SOS -> {
                    if (!sawFrame) throw invalid("Scan before frame header.");
                    checkScanHeader(payload);
                    sawScan = true;
                    keep(marker, length, payload);
                    marker = copyScanData();
                    continue;
                }
                default -> { } // APPn, COM and unknown segments carry metadata only.
            }
            marker = nextMarker();
        }
    }

    private static int frameWidth(byte[] sof) {
        return sof.length < 6 ? 0 : ((sof[3] & 0xFF) << 8) | (sof[4] & 0xFF);
    }

    private static int frameHeight(byte[] sof) {
        return sof.length < 6 ? 0 : ((sof[1] & 0xFF) << 8) | (sof[2] & 0xFF);
    }

    private static void checkFrame(byte[] sof, int width, int height, Limits limits) {
        if (sof.length < 6) throw invalid("Invalid frame header.");
        int components = sof[5] & 0xFF;
        if ((sof[0] & 0xFF) != 8 || (components != 1 && components != 3) || sof.length != 6 + 3 * components) {
            throw invalid("Unsupported JPEG encoding.");
        }
        for (int i = 0; i < components; i++) {
            int sampling = sof[7 + 3 * i] & 0xFF, tableId = sof[8 + 3 * i] & 0xFF;
            if ((sampling >> 4) < 1 || (sampling >> 4) > 4 || (sampling & 15) < 1 || (sampling & 15) > 4 || tableId > 3) {
                throw invalid("Invalid component description.");
            }
            for (int j = 0; j < i; j++) if (sof[6 + 3 * j] == sof[6 + 3 * i]) throw invalid("Duplicate component id.");
        }
        // Height 0 would mean the real height follows in a DNL segment, which is not supported.
        if (width < 1 || height < 1 || width > limits.maxSide() || height > limits.maxSide()
                || (long) width * height > limits.maxPixels()) {
            throw invalid("Image dimensions are outside the allowed range.");
        }
    }

    private static int[] componentIds(byte[] sof) {
        int[] ids = new int[sof[5] & 0xFF];
        for (int i = 0; i < ids.length; i++) ids[i] = sof[6 + 3 * i] & 0xFF;
        return ids;
    }

    /** DQT: one or more tables of (precision/id byte, 64 values of 1 or 2 bytes), exactly filling the segment. */
    private static void checkQuantizationTables(byte[] payload) {
        int at = 0;
        while (at < payload.length) {
            int info = payload[at++] & 0xFF, precision = info >> 4;
            if (precision > 1 || (info & 15) > 3) throw invalid("Invalid quantization table.");
            at += 64 * (precision + 1);
        }
        if (at != payload.length || payload.length == 0) throw invalid("Invalid quantization table.");
    }

    /** DHT: one or more tables of (class/id byte, 16 code counts, that many symbols), exactly filling the segment. */
    private static void checkHuffmanTables(byte[] payload) {
        int at = 0;
        while (at < payload.length) {
            if (at + 17 > payload.length) throw invalid("Invalid Huffman table.");
            int info = payload[at] & 0xFF, symbols = 0;
            if ((info >> 4) > 1 || (info & 15) > 3) throw invalid("Invalid Huffman table.");
            for (int i = 1; i <= 16; i++) symbols += payload[at + i] & 0xFF;
            if (symbols > 256) throw invalid("Invalid Huffman table.");
            at += 17 + symbols;
        }
        if (at != payload.length || payload.length == 0) throw invalid("Invalid Huffman table.");
    }

    /** SOS: component count, (id, table) per component, then three spectral bytes; ids must belong to the frame. */
    private void checkScanHeader(byte[] payload) {
        int count = payload.length == 0 ? 0 : payload[0] & 0xFF;
        if (count < 1 || count > componentIds.length || payload.length != 4 + 2 * count) throw invalid("Invalid scan header.");
        for (int i = 0; i < count; i++) {
            int id = payload[1 + 2 * i] & 0xFF;
            boolean known = false;
            for (int frameId : componentIds) known |= frameId == id;
            for (int j = 0; j < i; j++) if ((payload[1 + 2 * j] & 0xFF) == id) known = false;
            if (!known || (payload[2 + 2 * i] >> 4 & 15) > 3 || (payload[2 + 2 * i] & 15) > 3) throw invalid("Invalid scan header.");
        }
    }

    private void keep(int marker, int length, byte[] payload) throws IOException {
        if (++keptSegments > MAX_KEPT_SEGMENTS) throw invalid("JPEG has too many segments.");
        if (marker != SOS) {
            keptBytes += length;
            if (keptBytes > MAX_KEPT_BYTES) throw invalid("JPEG headers are too large.");
        }
        out.write(0xFF);
        out.write(marker);
        out.write(length >> 8);
        out.write(length & 0xFF);
        out.write(payload);
    }

    /** Copies entropy-coded data, including RSTn and stuffed FF00, and returns the marker that ends it. */
    private int copyScanData() throws IOException {
        while (true) {
            int b = read();
            if (b != 0xFF) {
                out.write(b);
                continue;
            }
            int next = read();
            while (next == 0xFF) next = read(); // fill bytes
            if (next == 0x00 || (next >= 0xD0 && next <= 0xD7)) {
                out.write(0xFF);
                out.write(next);
            } else {
                return next;
            }
        }
    }

    /** Reads the next marker code, skipping optional 0xFF fill bytes. */
    private int nextMarker() throws IOException {
        if (read() != 0xFF) throw invalid("Invalid JPEG structure.");
        int marker = read();
        while (marker == 0xFF) marker = read();
        if (marker == 0x00) throw invalid("Invalid JPEG structure.");
        return marker;
    }

    private int read() throws IOException {
        int b = in.read();
        if (b < 0) throw new EOFException();
        return b;
    }

    private static BusinessException invalid(String message) {
        return new BusinessException(ErrorCode.UNPROCESSABLE_CONTENT, message);
    }

    private static final class CountingOutputStream extends OutputStream {
        private final OutputStream target;
        long count;

        CountingOutputStream(OutputStream target) { this.target = target; }

        @Override public void write(int b) throws IOException { target.write(b); count++; }

        @Override public void write(byte[] b, int off, int len) throws IOException { target.write(b, off, len); count += len; }

        @Override public void flush() throws IOException { target.flush(); }
    }
}
