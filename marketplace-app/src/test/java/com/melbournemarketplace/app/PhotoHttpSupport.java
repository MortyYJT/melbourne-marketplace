package com.melbournemarketplace.app;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageOutputStream;

abstract class PhotoHttpSupport extends DraftHttpSupport {
    record FilePart(String name, byte[] bytes) {}

    static byte[] jpeg(int width, int height) throws IOException {
        var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        var buffer = new ByteArrayOutputStream();
        try (var stream = new MemoryCacheImageOutputStream(buffer)) {
            ImageIO.write(image, "jpeg", stream);
        }
        return buffer.toByteArray();
    }

    // Build a valid JPEG with COM segments to exercise the inclusive size limits.
    static byte[] padded(byte[] jpeg, int target, String marker) {
        var buffer = new ByteArrayOutputStream();
        buffer.write(jpeg, 0, 2);
        int extra = target - jpeg.length;
        while (extra > 0) {
            int size = Math.min(60000, extra);
            buffer.write(0xff);
            buffer.write(0xfe);
            buffer.write((size - 2) >> 8);
            buffer.write(size - 2);
            var comment = new byte[size - 4];
            var text = marker.getBytes(StandardCharsets.US_ASCII);
            System.arraycopy(text, 0, comment, 0, Math.min(comment.length, text.length));
            buffer.writeBytes(comment);
            extra -= size;
        }
        buffer.write(jpeg, 2, jpeg.length - 2);
        return buffer.toByteArray();
    }

    HttpResponse<String> upload(String token, byte[] image, byte[] thumb, String... keys) throws Exception {
        return multipart(token, List.of(new FilePart("image", image), new FilePart("thumb", thumb)), keys);
    }

    HttpResponse<String> multipart(String token, List<FilePart> parts, String... keys) throws Exception {
        String boundary = "test-" + UUID.randomUUID();
        var body = new ByteArrayOutputStream();
        for (var part : parts) {
            body.writeBytes(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + part.name()
                    + "\"; filename=\"untrusted.png\"\r\nContent-Type: application/octet-stream\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            body.writeBytes(part.bytes());
            body.writeBytes(new byte[]{13, 10});
        }
        body.writeBytes(("--" + boundary + "--\r\n").getBytes(StandardCharsets.US_ASCII));
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/photos"))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .header("X-User-Id", UUID.randomUUID().toString()).POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()));
        if (token != null) request.header("Authorization", "Bearer " + token);
        for (var header : keys) request.header("Idempotency-Key", header);
        return api.send(request);
    }
}
