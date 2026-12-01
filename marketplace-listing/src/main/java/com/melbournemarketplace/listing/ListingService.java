package com.melbournemarketplace.listing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.BusinessException;
import com.melbournemarketplace.common.ErrorCode;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.redisson.client.RedisException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class ListingService {
    record Page(List<Listing> items, int page, int size, long totalElements) {}
    private final ListingMapper listings;
    private final CreateIdempotency idempotency;
    private final ListingCreation creation;
    private final ObjectMapper json;
    private final ListingDetailCache cache;

    ListingService(ListingMapper listings, CreateIdempotency idempotency, ListingCreation creation, ObjectMapper json,
                   ListingDetailCache cache) {
        this.listings = listings;
        this.idempotency = idempotency;
        this.creation = creation;
        this.json = json;
        this.cache = cache;
    }

    Listing create(UUID owner, UUID key, ListingInput input) throws JsonProcessingException {
        String hash;
        try {
            hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(input)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is required by the JDK", exception);
        }
        var claim = idempotency.claim(owner, key, hash);
        return claim.status().equals("COMPLETED")
                ? json.readValue(claim.responseBody(), Listing.class) : creation.finish(claim, input);
    }

    Listing get(UUID id, UUID caller) {
        Listing cached;
        try { cached = cache.get(id); }
        catch (RedisException exception) { return loadVisible(id, caller); }
        if (cached != null && publicDetail(cached, caller)) return cached;
        var listing = loadVisible(id, caller);
        if (publicDetail(listing, caller)) cache.put(listing);
        return listing;
    }

    Listing loadVisible(UUID id, UUID caller) {
        var listing = listings.find(id);
        if (listing == null || (!listing.sellerId().equals(caller) && !listing.publiclyVisible())) throw notFound();
        return listing;
    }

    private boolean publicDetail(Listing listing, UUID caller) {
        return !listing.sellerId().equals(caller) && !listing.archived() && listing.status() == ListingStatus.AVAILABLE;
    }

    Page browse(ListingQuery query, boolean mine, UUID owner) {
        if (!mine && query.status() != null && !query.status().publicStatus()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Public status filter is invalid.");
        }
        var status = query.status() == null && !mine ? ListingStatus.AVAILABLE : query.status();
        return new Page(listings.page(query, mine, owner, status, query.page() * query.size()), query.page(), query.size(),
                listings.count(query, mine, owner, status));
    }

    @Transactional
    public Listing patch(UUID id, UUID owner, ListingPatch patch) {
        var listing = owned(listings.lock(id), owner);
        requireNoPendingCommand(listing);
        if (listing.archived() || listing.status() == ListingStatus.AVAILABLE) throw stateConflict();
        if (listing.status() == ListingStatus.RESERVED) throw new BusinessException(ErrorCode.LISTING_LOCKED, "Listing is reserved.");
        if (listing.status() == ListingStatus.SOLD) throw new BusinessException(ErrorCode.LISTING_SOLD, "Listing is sold.");
        if (listings.update(id, patch) == 0) throw versionConflict();
        cache.evictAfterCommit(id);
        return listings.find(id);
    }

    @Transactional
    public void archive(UUID id, UUID owner, long version) {
        var listing = owned(listings.lock(id), owner);
        if (listing.archived()) return;
        requireNoPendingCommand(listing);
        if (listing.status() == ListingStatus.RESERVED) throw new BusinessException(ErrorCode.LISTING_LOCKED, "Listing is reserved.");
        if (listing.status() == ListingStatus.AVAILABLE) throw stateConflict();
        if (listings.archive(id, version) == 0) throw versionConflict();
        cache.evictAfterCommit(id);
    }

    Listing owned(Listing listing, UUID owner) {
        if (listing == null) throw notFound();
        if (!listing.sellerId().equals(owner)) {
            if (!listing.publiclyVisible()) throw notFound();
            throw new BusinessException(ErrorCode.FORBIDDEN, "Only the listing owner can modify it.");
        }
        return listing;
    }

    void requireNoPendingCommand(Listing listing) {
        if (listings.hasUnfinishedCommand(listing.id())) {
            throw new BusinessException(ErrorCode.REQUEST_IN_PROGRESS, "An authority command is unresolved.");
        }
    }
    private BusinessException notFound() { return new BusinessException(ErrorCode.NOT_FOUND, "Listing not found."); }
    private BusinessException stateConflict() { return new BusinessException(ErrorCode.STATE_CONFLICT, "Listing must be offline before this change."); }
    private BusinessException versionConflict() { return new BusinessException(ErrorCode.VERSION_CONFLICT, "Listing content version changed."); }
}
