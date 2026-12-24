package com.melbournemarketplace.trade;

import java.time.Instant;
import java.util.UUID;

record TradabilityState(UUID listingId, UUID sellerId, Status status, UUID activeTradeId, long version, Instant updatedAt) {
    enum Status { ELIGIBLE, INELIGIBLE, RESERVED, SOLD }
}
