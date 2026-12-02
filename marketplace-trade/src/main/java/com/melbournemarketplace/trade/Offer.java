package com.melbournemarketplace.trade;

import java.time.Instant;
import java.util.UUID;

record Offer(UUID id, UUID listingId, UUID buyerId, UUID sellerId, long amountCents,
             String currency, Status status, long version, UUID tradeId, Instant createdAt, Instant updatedAt) {
    enum Status { OPEN, ACCEPTED, REJECTED, WITHDRAWN, EXPIRED }
}
