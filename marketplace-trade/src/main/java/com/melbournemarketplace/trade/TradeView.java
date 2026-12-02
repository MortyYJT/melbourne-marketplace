package com.melbournemarketplace.trade;

import java.time.Instant;
import java.util.UUID;

record TradeView(UUID id, UUID listingId, UUID offerId, UUID buyerId, UUID sellerId, long amountCents,
                 String currency, String status, long version, Instant paymentDueAt,
                 Instant buyerConfirmedAt, Instant sellerConfirmedAt, Payment paymentSimulation,
                 Refund refundSimulation, String cancellationReason, Instant cancelledAt,
                 Instant completedAt, Instant createdAt, Instant updatedAt) {
    record Payment(UUID id, long amountCents, String currency, Instant simulatedAt) {}
    record Refund(UUID id, UUID paymentId, long amountCents, String currency, Instant simulatedAt) {}
}
