package com.melbournemarketplace.listing;

import java.util.UUID;

record IdempotencyRecord(UUID userId, UUID requestKey, UUID listingId, String requestHash,
                         String status, UUID claimToken, boolean leaseActive, String responseBody) {}
