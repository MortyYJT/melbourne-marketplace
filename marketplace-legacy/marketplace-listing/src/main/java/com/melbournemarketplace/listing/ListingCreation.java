package com.melbournemarketplace.listing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.BusinessException;
import com.melbournemarketplace.common.ErrorCode;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class ListingCreation {
    private final ListingMapper listings;
    private final IdempotencyMapper records;
    private final ObjectMapper json;

    ListingCreation(ListingMapper listings, IdempotencyMapper records, ObjectMapper json) {
        this.listings = listings; this.records = records; this.json = json;
    }

    @Transactional(rollbackFor = JsonProcessingException.class)
    public Listing finish(IdempotencyRecord claim, ListingInput input) throws JsonProcessingException {
        var record = records.lock(claim.userId(), claim.requestKey());
        if (!record.requestHash().equals(claim.requestHash())) {
            throw new BusinessException(ErrorCode.IDEMPOTENCY_KEY_REUSED, "Key was used for a different request.");
        }
        if (record.status().equals("COMPLETED")) return json.readValue(record.responseBody(), Listing.class);
        // A delayed old execution must not write after another retry has reclaimed its lease.
        if (!record.claimToken().equals(claim.claimToken()) || !record.leaseActive()) {
            throw new BusinessException(ErrorCode.REQUEST_IN_PROGRESS, "Request must be retried with the same key.");
        }
        listings.insert(record.listingId(), record.userId(), input);
        var listing = listings.find(record.listingId());
        records.complete(record.userId(), record.requestKey(), record.claimToken(), json.writeValueAsString(listing));
        return listing;
    }
}
