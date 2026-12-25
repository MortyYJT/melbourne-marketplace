package com.melbournemarketplace.listing;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** One photos directory per JVM: contexts share it, so tests assert on their own files only. */
final class PhotoTestSupport {
    static final Path DIR = createDir();

    private PhotoTestSupport() {}

    private static Path createDir() {
        try {
            return Files.createTempDirectory("photos-test");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static MockHttpServletRequestBuilder upload(UUID seller, UUID key, byte[] image, byte[] thumb) {
        return multipart("/api/v1/photos")
                .file(new MockMultipartFile("image", "image.jpg", "image/jpeg", image))
                .file(new MockMultipartFile("thumb", "thumb.jpg", "image/jpeg", thumb))
                .with(jwt().jwt(token -> token.subject(seller.toString())))
                .header("Idempotency-Key", key);
    }

    static long fileCount(Path directory) throws IOException {
        if (!Files.exists(directory)) return 0;
        try (Stream<Path> files = Files.list(directory)) {
            return files.count();
        }
    }
}
