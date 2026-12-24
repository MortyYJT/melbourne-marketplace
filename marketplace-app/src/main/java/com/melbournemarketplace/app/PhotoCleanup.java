package com.melbournemarketplace.app;

import com.melbournemarketplace.listing.CleanupPhotos;
import com.melbournemarketplace.listing.CleanupPhotos.Candidate;
import com.melbournemarketplace.listing.CleanupPhotos.Usage;
import com.melbournemarketplace.listing.DraftListings;
import com.melbournemarketplace.trade.PhotoHistory;
import com.melbournemarketplace.trade.PhotoHistory.Version;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class PhotoCleanup {
    public record Batch(int examined, int deleted, int failed) {}

    private final CleanupPhotos photos;
    private final DraftListings clock;
    private final PhotoHistory history;
    private final PhotoStore store;
    private final TransactionTemplate transaction;
    private final Duration unbound;
    private final Duration replaced;
    // Local progress hint only. A failed commit cannot move its retry time in the database.
    private volatile Candidate resumeAfter;

    PhotoCleanup(CleanupPhotos photos, DraftListings clock, PhotoHistory history, PhotoStore store,
                 PlatformTransactionManager manager, @Value("${marketplace.photos.unbound-hours:24}") int hours,
                 @Value("${marketplace.photos.history-days:60}") int days) {
        this.photos = photos;
        this.clock = clock;
        this.history = history;
        this.store = store;
        this.transaction = new TransactionTemplate(manager);
        this.unbound = Duration.ofHours(hours);
        this.replaced = Duration.ofDays(days);
    }

    @Transactional(propagation = Propagation.NEVER)
    public Batch run(int limit) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("Inspect 1 to 100 files per batch.");
        store.requireConfigured();
        var after = resumeAfter;
        var candidates = photos.candidates(limit, after);
        if (candidates.isEmpty() && after != null) candidates = photos.candidates(limit, null);
        int deleted = 0;
        int failed = 0;
        for (var file : candidates) {
            try {
                var key = transaction.execute(tx -> claim(file));
                if (key == null) continue;
                // A crash on either side of this idempotent call leaves a recoverable DELETING row.
                store.delete(key);
                deleted += transaction.execute(tx -> photos.finish(file, key));
            } catch (DataAccessException | TransactionException failure) {
                failed++;
            }
        }
        resumeAfter = failed == 0 ? null : candidates.getLast();
        return new Batch(candidates.size(), deleted, failed);
    }

    private String claim(Candidate file) {
        var locked = photos.lock(file).orElse(null);
        if (locked == null || locked.dueAt() == null || locked.status().equals("DELETED")) return null;
        var uses = photos.usages(file.id());
        var now = clock.decisionTime();
        if (now.isBefore(locked.dueAt())) return null;

        var deadline = deadline(locked.readyAt(), uses);
        if (deadline != null && now.isBefore(deadline)) {
            photos.schedule(file, locked.status(), deadline);
            return null;
        }
        if (deadline == null || retained(uses, file.thumbnail())) {
            // Move protected rows out of the head of the queue without discarding future eligibility.
            photos.schedule(file, locked.status(), now.plus(Duration.ofDays(1)));
            return null;
        }
        // Reserve the next attempt beyond the store timeout. A failed head cannot monopolize a small batch.
        photos.schedule(file, "DELETING", now.plusSeconds(30));
        return locked.objectKey();
    }

    private Instant deadline(Instant readyAt, List<Usage> uses) {
        if (uses.isEmpty()) return readyAt.plus(unbound);
        Instant latest = Instant.MIN;
        for (var use : uses) {
            if (use.currentVersion() || use.supersededAt() == null) return null;
            if (use.supersededAt().isAfter(latest)) latest = use.supersededAt();
        }
        return latest.plus(replaced);
    }

    private boolean retained(List<Usage> uses, boolean thumbnail) {
        // Bound the number of SQL parameters even for a photo reused across many versions.
        for (int i = 0; i < uses.size(); i += 500) {
            var versions = uses.subList(i, Math.min(i + 500, uses.size())).stream()
                    .map(u -> new Version(u.listingId(), u.version(), u.cover())).toList();
            if (history.retains(versions, thumbnail)) return true;
        }
        return false;
    }
}
