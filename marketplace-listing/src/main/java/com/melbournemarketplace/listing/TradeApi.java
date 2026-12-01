package com.melbournemarketplace.listing;

import java.time.Instant;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.service.annotation.PutExchange;

interface TradeApi {
    record Command(UUID sellerId, boolean eligible, long expectedVersion) {}
    record Snapshot(UUID listingId, UUID sellerId, String status, UUID activeTradeId, long version, Instant updatedAt) {}
    @PutExchange(value = "/internal/v1/tradable-listings/{id}", contentType = "application/json",
            accept = {"application/json", "application/problem+json"})
    ResponseEntity<String> command(@PathVariable UUID id, @RequestHeader("Idempotency-Key") UUID key,
                                  @RequestHeader("X-Correlation-Id") String correlation, @RequestBody Command command);
}
