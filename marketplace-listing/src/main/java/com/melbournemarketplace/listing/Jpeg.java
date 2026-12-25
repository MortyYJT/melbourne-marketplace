package com.melbournemarketplace.listing;

import java.awt.color.CMMException;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;

public record Jpeg(byte[] bytes, int width, int height) {
    public enum Variant {
        IMAGE(512 * 1024, 2048, 4_000_000),
        THUMB(64 * 1024, 512, 262_144);

        private final int maxBytes;
        private final int maxSide;
        private final int maxPixels;

        Variant(int maxBytes, int maxSide, int maxPixels) {
            this.maxBytes = maxBytes;
            this.maxSide = maxSide;
            this.maxPixels = maxPixels;
        }
    }

    public static final class Invalid extends RuntimeException {}

    public static Jpeg sanitize(byte[] input, Variant variant) {
        if (input.length == 0 || input.length > variant.maxBytes) throw new Invalid();
        var reader = ImageIO.getImageReadersByFormatName("JPEG").next();
        try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(input))) {
            // The JPEG reader can recover partial pixels from a truncated file. Require a clean decode.
            reader.addIIOReadWarningListener((source, message) -> { throw new Invalid(); });
            reader.setInput(stream, true, true);
            int width = reader.getWidth(0);
            int height = reader.getHeight(0);
            if (width > variant.maxSide || height > variant.maxSide || (long) width * height > variant.maxPixels) {
                throw new Invalid();
            }
            // Only decoded RGB pixels survive. No source EXIF, comments or color profiles are copied.
            var pixels = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
            var graphics = pixels.createGraphics();
            try {
                graphics.drawImage(reader.read(0), 0, 0, null);
            } finally {
                graphics.dispose();
            }
            return new Jpeg(encode(pixels, variant.maxBytes), width, height);
        } catch (IOException | IllegalArgumentException | CMMException badImage) {
            throw new Invalid();
        } finally {
            reader.dispose();
        }
    }

    private static byte[] encode(BufferedImage pixels, int limit) throws IOException {
        var writer = ImageIO.getImageWritersByFormatName("JPEG").next();
        try {
            var options = writer.getDefaultWriteParam();
            options.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            for (float quality : new float[]{0.85f, 0.65f, 0.4f, 0.2f, 0.05f}) {
                options.setCompressionQuality(quality);
                var buffer = new ByteArrayOutputStream();
                try (var output = new MemoryCacheImageOutputStream(buffer)) {
                    writer.setOutput(output);
                    writer.write(null, new IIOImage(pixels, null, null), options);
                }
                if (buffer.size() <= limit) return buffer.toByteArray();
            }
            throw new Invalid();
        } finally {
            writer.dispose();
        }
    }
}
