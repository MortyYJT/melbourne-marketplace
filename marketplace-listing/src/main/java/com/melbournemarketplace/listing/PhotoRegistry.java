package com.melbournemarketplace.listing;

import com.melbournemarketplace.common.BusinessException;
import com.melbournemarketplace.common.ErrorCode;
import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Caps, idempotency and the registry row of one upload, decided under one advisory lock. */
@Service
class PhotoRegistry {
    private final PhotoMapper photos;
    private final PhotoStore store;
    private final PhotoMetrics metrics;
    private final long maxBytes, minFreeBytes, maxBytesPerSeller;
    private final int maxPerSeller;

    PhotoRegistry(PhotoMapper photos, PhotoStore store, PhotoMetrics metrics,
                  @Value("${marketplace.photos.max-bytes}") long maxBytes,
                  @Value("${marketplace.photos.min-free-bytes}") long minFreeBytes,
                  @Value("${marketplace.photos.max-bytes-per-seller}") long maxBytesPerSeller,
                  @Value("${marketplace.photos.max-per-seller}") int maxPerSeller) {
        this.photos = photos; this.store = store; this.metrics = metrics;
        this.maxBytes = maxBytes; this.minFreeBytes = minFreeBytes; this.maxBytesPerSeller = maxBytesPerSeller; this.maxPerSeller = maxPerSeller;
    }

    /**
     * Publishes the temp files and records them. The file move happens before the insert: a crash
     * in between leaves files without a row, which the garbage collector removes.
     */
    @Transactional
    PhotoStored register(UUID id, UUID seller, UUID key, String hash, PhotoParts parts) throws IOException {
        photos.lockQuota();
        var existing = photos.findByKey(seller, key);
        if (existing != null) {
            if (!existing.requestHash().equals(hash)) {
                throw new BusinessException(ErrorCode.IDEMPOTENCY_KEY_REUSED, "Key was used for a different request.");
            }
            return PhotoStored.of(existing.id(), existing.bytes(), existing.width(), existing.height());
        }
        int bytes = parts.imageBytes() + parts.thumbBytes();
        // Bytes per seller as well as count: a few accounts pinning photos to listings must not fill the global cap.
        if (photos.countBySeller(seller) >= maxPerSeller || photos.bytesBySeller(seller) + bytes > maxBytesPerSeller) {
            throw new BusinessException(ErrorCode.PHOTO_QUOTA_EXCEEDED, "Photo limit for this account has been reached.");
        }
        long total = photos.totalBytes() + bytes;
        if (total > maxBytes || store.usableSpace() - bytes < minFreeBytes) {
            throw new BusinessException(ErrorCode.PHOTO_STORAGE_FULL, "Photo storage is full.");
        }
        store.publish(id, parts.tempImage(), parts.tempThumb());
        photos.insert(id, seller, key, hash, bytes, parts.width(), parts.height());
        metrics.storedBytes(total);
        return PhotoStored.of(id, bytes, parts.width(), parts.height());
    }

    /**
     * Deletes one expired photo row unless a listing references it. Runs under the same lock as uploads and returns
     * whether it deleted; the caller then removes the files. The check and the delete are one statement, so a listing
     * attached since the garbage collector chose its candidates keeps its photo.
     */
    @Transactional
    boolean deleteIfUnreferenced(UUID id) {
        photos.lockQuota();
        return photos.deleteUnreferenced(id) != null;
    }

    /** Sanitised temp files of one upload; sizes are those of the sanitised output. */
    record PhotoParts(Path tempImage, Path tempThumb, int imageBytes, int thumbBytes, int width, int height) {}
}
