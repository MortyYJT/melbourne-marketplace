package com.melbournemarketplace.listing;

import com.melbournemarketplace.common.BusinessException;
import com.melbournemarketplace.common.ErrorCode;
import com.melbournemarketplace.common.Ids;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

/**
 * Sanitises both parts into temp files (streaming, no pixel decoding), then lets
 * {@link PhotoRegistry} decide caps and idempotency and publish them. See ADR-013.
 */
@Service
class PhotoService {
    static final long MAX_IMAGE_BYTES = 512 * 1024, MAX_THUMB_BYTES = 64 * 1024;
    static final JpegSanitizer.Limits IMAGE = new JpegSanitizer.Limits(2048, 4_000_000);
    static final JpegSanitizer.Limits THUMB = new JpegSanitizer.Limits(512, 512 * 512);

    private final PhotoStore store;
    private final PhotoRegistry registry;
    private final PhotoMetrics metrics;

    PhotoService(PhotoStore store, PhotoRegistry registry, PhotoMetrics metrics) {
        this.store = store; this.registry = registry; this.metrics = metrics;
    }

    PhotoStored upload(UUID seller, UUID key, MultipartFile image, MultipartFile thumb) throws IOException {
        try {
            var stored = process(seller, key, image, thumb);
            metrics.upload("stored");
            return stored;
        } catch (BusinessException rejected) {
            metrics.upload(rejected.errorCode().name());
            throw rejected;
        }
    }

    private PhotoStored process(UUID seller, UUID key, MultipartFile image, MultipartFile thumb) throws IOException {
        check(image, MAX_IMAGE_BYTES);
        check(thumb, MAX_THUMB_BYTES);
        UUID id = Ids.newId();
        Path tempImage = null, tempThumb = null;
        try {
            tempImage = store.tempFile(id, false);
            tempThumb = store.tempFile(id, true);
            var digest = MessageDigest.getInstance("SHA-256");
            var imageResult = sanitise(image, tempImage, IMAGE, digest);
            var thumbResult = sanitise(thumb, tempThumb, THUMB, digest);
            // The image length separates the two parts in the hash.
            digest.update(ByteBuffer.allocate(Long.BYTES).putLong(imageResult.bytes()).array());
            var parts = new PhotoRegistry.PhotoParts(tempImage, tempThumb, (int) imageResult.bytes(),
                    (int) thumbResult.bytes(), imageResult.width(), imageResult.height());
            return registry.register(id, seller, key, HexFormat.of().formatHex(digest.digest()), parts);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the JDK", e);
        } finally {
            // After a successful publish the temp files are already gone.
            if (tempImage != null) Files.deleteIfExists(tempImage);
            if (tempThumb != null) Files.deleteIfExists(tempThumb);
        }
    }

    private static void check(MultipartFile part, long maxBytes) {
        if (part.getSize() > maxBytes) {
            throw new BusinessException(ErrorCode.PAYLOAD_TOO_LARGE, "Photo part is too large.");
        }
        // The declared type is only a hint; the sanitiser's check of the bytes is what counts.
        if (!"image/jpeg".equalsIgnoreCase(part.getContentType())) {
            throw new BusinessException(ErrorCode.UNSUPPORTED_MEDIA_TYPE, "Photos must be image/jpeg.");
        }
    }

    private static JpegSanitizer.Result sanitise(MultipartFile part, Path target, JpegSanitizer.Limits limits,
                                                 MessageDigest digest) throws IOException {
        try (var in = part.getInputStream(); var out = new DigestOutputStream(Files.newOutputStream(target), digest)) {
            return JpegSanitizer.sanitise(in, out, limits);
        }
    }
}
