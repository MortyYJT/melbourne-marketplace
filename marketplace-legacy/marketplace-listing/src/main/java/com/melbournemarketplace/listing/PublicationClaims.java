package com.melbournemarketplace.listing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.BusinessException;
import com.melbournemarketplace.common.ErrorCode;
import com.melbournemarketplace.common.Ids;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class PublicationClaims {
    record StoredResult(int status, String body) {}
    record PublicResult(UUID listingId, String status, long version) {}
    private final ListingMapper listings;
    private final ListingService rules;
    private final PublicationMapper records;
    private final ObjectMapper json;
    private final ListingDetailCache cache;
    PublicationClaims(ListingMapper listings, ListingService rules, PublicationMapper records, ObjectMapper json,
                      ListingDetailCache cache) {
        this.listings = listings; this.rules = rules; this.records = records; this.json = json;
        this.cache = cache;
    }
    @Transactional(rollbackFor = JsonProcessingException.class)
    public PublicationClaim claim(UUID id, UUID owner, UUID key, boolean eligible, long contentVersion) throws JsonProcessingException {
        // Every competing Listing mutation takes this lock before inspecting or inserting claims.
        var listing = rules.owned(listings.lock(id), owner);
        String operation = eligible ? "publish" : "unpublish";
        String route = "POST /api/v1/listings/{id}/" + operation;
        String hash = PublicationIdentity.hash(id, contentVersion);
        records.expire(owner, route, key);
        var existing = records.lock(owner, route, key);
        if (existing != null) {
            if (!existing.requestHash().equals(hash)) throw new BusinessException(ErrorCode.IDEMPOTENCY_KEY_REUSED, "Key was used for a different request.");
            if (existing.status().equals("COMPLETED")) return existing;
            if (existing.status().equals("IN_PROGRESS") && existing.leaseActive()) {
                throw new BusinessException(ErrorCode.REQUEST_IN_PROGRESS, "Request is being processed.");
            }
            records.reclaim(existing, Ids.newId());
            return records.lock(owner, route, key);
        }
        rules.requireNoPendingCommand(listing);
        var command = new TradeApi.Command(listing.sellerId(), eligible, listing.tradabilityVersion());
        if (records.insert(owner, route, key, id, hash, Ids.newId(), PublicationIdentity.commandId(id, operation, key), json.writeValueAsString(command)) == 0) {
            // Same-key requests for different listings do not share the listing row lock.
            throw new BusinessException(ErrorCode.IDEMPOTENCY_KEY_REUSED, "Key was used for a different listing.");
        }
        var claim = records.lock(owner, route, key);
        ErrorCode localError = listing.archived() ? ErrorCode.STATE_CONFLICT
                : listing.contentVersion() != contentVersion ? ErrorCode.VERSION_CONFLICT
                : !eligible && listing.status() == ListingStatus.DRAFT ? ErrorCode.STATE_CONFLICT : null;
        if (localError != null) records.complete(claim, 409, errorBody(localError));
        return records.lock(owner, route, key);
    }
    @Transactional(rollbackFor = JsonProcessingException.class)
    public StoredResult finish(PublicationClaim claim, TradeClient.Reply reply) throws JsonProcessingException {
        listings.lock(claim.listingId());
        var current = records.lock(claim.userId(), claim.route(), claim.requestKey());
        if (!current.status().equals("IN_PROGRESS") || !current.claimToken().equals(claim.claimToken()) || !current.leaseActive()) {
            return new StoredResult(503, errorBody(ErrorCode.UPSTREAM_UNAVAILABLE));
        }
        if (reply.error() == ErrorCode.UPSTREAM_UNAVAILABLE) {
            records.uncertain(claim);
            return new StoredResult(503, errorBody(reply.error()));
        }
        if (reply.snapshot() != null && records.project(reply.snapshot()) == 1) {
            cache.evictAfterCommit(claim.listingId(), listings.find(claim.listingId()).readVersion());
        }
        var outcome = reply.error() == null
                ? new StoredResult(200, json.writeValueAsString(new PublicResult(claim.listingId(), reply.snapshot().status(), reply.snapshot().version())))
                : new StoredResult(reply.error().status().value(), errorBody(reply.error()));
        records.complete(claim, outcome.status(), outcome.body());
        return outcome;
    }
    private String errorBody(ErrorCode code) throws JsonProcessingException {
        return json.writeValueAsString(Map.of("code", code.code(), "detail",
                switch (code) {
                    case INTERNAL_ERROR -> "An unexpected error occurred.";
                    case UPSTREAM_UNAVAILABLE -> "Listing authority outcome is uncertain; retry with the same Idempotency-Key.";
                    default -> "Listing authority command rejected.";
                }));
    }
}
