package com.melbournemarketplace.listing;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.time.Instant;
import java.util.UUID;
import jakarta.validation.constraints.*;

@JsonIgnoreProperties(ignoreUnknown=true)
record TradabilityEvent(@NotNull UUID eventId, @Pattern(regexp="ListingTradabilityChanged") @NotNull String eventType,
        @Min(1) @Max(1) int schemaVersion, @NotNull @Pattern(regexp="TradableListing") String aggregateType,
        @NotNull UUID listingId, @NotNull UUID sellerId,
        @NotNull @Pattern(regexp="ELIGIBLE|INELIGIBLE|RESERVED|SOLD") String status,
        UUID activeTradeId,@Min(1) @Max(9007199254740991L) long version,
        @NotNull Instant occurredAt,@NotNull @Pattern(regexp="[A-Za-z0-9._-]{1,64}") String correlationId) {}
