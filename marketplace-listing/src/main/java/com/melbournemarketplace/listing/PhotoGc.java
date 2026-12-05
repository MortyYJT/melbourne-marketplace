package com.melbournemarketplace.listing;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Hourly cleanup (ADR-013 Q7). Removing a photo from a listing only stops referencing it, so
 * unreferenced photos are deleted after a 24 hour grace (a seller may still be composing the
 * listing). Files without a row (a crash between the file move and the insert) go the same way.
 * One Listing instance runs this; a second run deleting the same things is harmless.
 */
@Component
class PhotoGc {
    private static final Logger log = LoggerFactory.getLogger(PhotoGc.class);
    private static final long GRACE_HOURS = 24;
    private static final Pattern PHOTO_FILE = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}(-t)?\\.jpg");

    private final PhotoMapper photos;
    private final PhotoStore store;
    private final PhotoMetrics metrics;

    PhotoGc(PhotoMapper photos, PhotoStore store, PhotoMetrics metrics) {
        this.photos = photos; this.store = store; this.metrics = metrics;
    }

    @Scheduled(initialDelayString = "${marketplace.photos.gc.initial-delay:PT30S}", fixedDelayString = "${marketplace.photos.gc.interval:PT1H}")
    void collect() throws IOException {
        var expired = photos.expiredUnreferenced();
        for (UUID id : expired) {
            // Files first: if the row delete fails, the next run finishes the job.
            store.delete(id);
            photos.delete(id);
        }
        metrics.gcDeleted(expired.size());
        var known = new HashSet<>(photos.allIds());
        sweep("p", name -> !PHOTO_FILE.matcher(name).matches() || known.contains(UUID.fromString(name.substring(0, 36))));
        sweep("tmp", name -> false);
        int missing = (int) known.stream().filter(id -> !Files.exists(store.file(id, false))).count();
        if (missing > 0) log.warn("{} registered photos have no file (volume restored from an older backup?)", missing);
        metrics.storedBytes(photos.totalBytes());
        log.info("Photo GC removed {} photos", expired.size());
    }

    private void sweep(String directory, Predicate<String> keep) throws IOException {
        Path dir = store.root().resolve(directory);
        if (!Files.isDirectory(dir)) return;
        Instant cutoff = Instant.now().minus(GRACE_HOURS, ChronoUnit.HOURS);
        try (Stream<Path> files = Files.list(dir)) {
            for (Path file : files.toList()) {
                String name = file.getFileName().toString();
                if (!keep.test(name) && Files.getLastModifiedTime(file).toInstant().isBefore(cutoff)) Files.deleteIfExists(file);
            }
        }
    }
}
