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
 * needs (DQT, DHT, DRI, SOF, SOS + scan data, EOI). Every APPn (EXIF/GPS, XMP, ICC), COM and any
 * other segment is dropped, as is everything after EOI, so the output is lossless.
 */
final class JpegSanitizer {
    record Limits(int maxSide, long maxPixels) {}

    record Result(int width, int height, long bytes) {}

    private static final int SOI = 0xD8, EOI = 0xD9, SOS = 0xDA, DQT = 0xDB, DRI = 0xDD, DHT = 0xC4;
    private static final int SOF0 = 0xC0, SOF1 = 0xC1, SOF2 = 0xC2;

    private final InputStream in;
    private final CountingOutputStream out;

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
                    keep(marker, length, payload);
                }
                // Arithmetic coding (DAC) and every other SOF flavour (lossless, hierarchical, differential).
                case 0xCC, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF ->
                        throw invalid("Unsupported JPEG encoding.");
                case DQT, DHT, DRI -> keep(marker, length, payload);
                case SOS -> {
                    if (!sawFrame) throw invalid("Scan before frame header.");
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
        // Height 0 would mean the real height follows in a DNL segment, which is not supported.
        if (width < 1 || height < 1 || width > limits.maxSide() || height > limits.maxSide()
                || (long) width * height > limits.maxPixels()) {
            throw invalid("Image dimensions are outside the allowed range.");
        }
    }

    private void keep(int marker, int length, byte[] payload) throws IOException {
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
