package com.melbournemarketplace.app;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.melbournemarketplace.app.ListingCache.AbsenceCheck;
import com.melbournemarketplace.app.ListingCache.Content;
import com.melbournemarketplace.app.ListingCache.Lease;
import com.melbournemarketplace.app.ListingCache.Result;
import com.melbournemarketplace.app.ListingCache.Revision;
import com.melbournemarketplace.app.ListingCache.Target;
import com.melbournemarketplace.listing.CurrentListings;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
final class ListingDetailReader {
    private final ListingCache cache;
    private final CurrentListings listings;
    private final ListingDetails details;
    private final Semaphore fallback;

    ListingDetailReader(ListingCache cache, CurrentListings listings, ListingDetails details,
                        @Value("${marketplace.listings.cache.fallback-concurrency:8}") int limit) {
        if (limit < 1) throw new IllegalArgumentException("Fallback concurrency must be positive");
        this.cache = cache;
        this.listings = listings;
        this.details = details;
        this.fallback = new Semaphore(limit);
    }

    // Redis calls finish before the final transaction checks permissions and signs media.
    ObjectNode read(UUID id, UUID viewer) {
        if (!cache.enabled()) return details.read(id, viewer);
        var row = listings.probe(id).orElse(null);
        Target target;
        if (row == null) {
            target = new AbsenceCheck(id);
        } else {
            if (!row.available() || row.sellerId().equals(viewer)) return details.read(id, viewer);
            target = new Revision(id, row.contentVersion(), row.readVersion());
        }

        var reply = cache.read(target);
        if (reply == Result.MISS) reply = cache.begin(target);
        if (reply instanceof Content hit && hit.attributes() != null) return details.read(id, viewer, hit);
        if (reply instanceof Lease lease) return details.read(id, viewer, rebuild(lease));
        if (reply == Result.ABSENT) return details.read(id, viewer);

        if (!fallback.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
        try {
            return details.read(id, viewer);
        } finally {
            fallback.release();
        }
    }

    private Content rebuild(Lease lease) {
        boolean filled = false;
        try {
            if (lease.target() instanceof Revision revision) {
                var content = details.loadPublic(revision);
                if (content != null) filled = cache.fill(lease, content) == Result.STORED;
                return content;
            }
            if (listings.probe(lease.target().listingId()).isEmpty()) {
                filled = cache.confirmMissing(lease) == Result.STORED;
            }
            return null;
        } finally {
            if (!filled) cache.release(lease);
        }
    }
}
