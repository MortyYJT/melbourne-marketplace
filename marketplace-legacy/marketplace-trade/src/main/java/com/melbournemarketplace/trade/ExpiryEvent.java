package com.melbournemarketplace.trade;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.*;
import java.time.Instant;

// Producer schema is closed; ADR-008 consumers tolerate additive fields.
@JsonIgnoreProperties(ignoreUnknown=true)
record ExpiryEvent(@NotNull @Pattern(regexp=UUID_V7) String eventId,
                   @NotNull @Pattern(regexp="TradeExpirationCheckRequested") String eventType,
                   @NotNull @Min(1) @Max(1) Integer schemaVersion,
                   @NotNull @Pattern(regexp="Trade") String aggregateType,
                   @NotNull @Pattern(regexp=UUID_V7) String tradeId,
                   @NotNull @Min(1) @Max(9007199254740991L) Long version,
                   @NotNull @Pattern(regexp=".+Z") String dueAt,
                   @NotNull Instant occurredAt,
                   @NotNull @Pattern(regexp="[A-Za-z0-9._-]{1,64}") String correlationId) {
    static final String UUID_V7="[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-7[0-9a-fA-F]{3}-[89abAB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}";
}
