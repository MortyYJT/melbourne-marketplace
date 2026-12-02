package com.melbournemarketplace.trade;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.melbournemarketplace.common.MessageTelemetry;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.BusinessException;
import com.melbournemarketplace.common.ErrorCode;
import com.melbournemarketplace.common.CorrelationIdFilter;
import com.melbournemarketplace.common.Ids;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import java.time.Instant;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class TradabilityService {
    record Result(int status, ErrorCode code, TradabilityState state) {
        static Result success(TradabilityState state) { return new Result(200, null, state); }
        static Result error(ErrorCode code, TradabilityState state) { return new Result(code.status().value(), code, state); }
    }
    record EffectiveRequest(UUID listingId, EligibilityCommand command) {}
    record Event(UUID eventId, String eventType, int schemaVersion, String aggregateType,
                 UUID listingId, UUID sellerId, TradabilityState.Status status, UUID activeTradeId,
                 long version, Instant occurredAt, String correlationId) {}
    private final TradabilityMapper database;
    private final ObjectMapper json;
    private final MessageTelemetry telemetry;
    TradabilityService(TradabilityMapper database, ObjectMapper json, MessageTelemetry telemetry) { this.telemetry=telemetry; this.database = database; this.json = json; }

    TradabilityState get(UUID id) {
        var state = database.find(id);
        if (state == null) throw new BusinessException(ErrorCode.NOT_FOUND, "Listing authority not found.");
        return state;
    }

    @Transactional(rollbackFor = JsonProcessingException.class)
    public Result command(UUID id, UUID key, EligibilityCommand input) throws JsonProcessingException {
        String hash;
        try {
            hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(json.writeValueAsBytes(new EffectiveRequest(id, input))));
        } catch (NoSuchAlgorithmException exception) { throw new IllegalStateException("SHA-256 is required by the JDK", exception); }
        database.expire(key);
        // The unique command insert waits for a duplicate transaction; rollback removes the claim too.
        if (database.claim(key, hash) == 0) {
            var stored = database.stored(key);
            if (!stored.requestHash().equals(hash)) throw new BusinessException(ErrorCode.IDEMPOTENCY_KEY_REUSED, "Command ID was used for a different request.");
            return json.readValue(stored.responseBody(), Result.class);
        }
        var result = apply(id, input);
        database.complete(key, result.status(), json.writeValueAsString(result));
        return result;
    }

    private Result apply(UUID id, EligibilityCommand input) throws JsonProcessingException {
        if (input.eligible() && input.expectedVersion() == 0 && database.initialize(id, input.sellerId()) == 1) {
            return changed(database.find(id));
        }
        var state = database.lock(id);
        if (state == null) return Result.error(input.eligible() ? ErrorCode.VERSION_CONFLICT : ErrorCode.NOT_FOUND, null);
        if (!state.sellerId().equals(input.sellerId())) return Result.error(ErrorCode.FORBIDDEN, null);
        if (state.version() != input.expectedVersion()) return Result.error(ErrorCode.VERSION_CONFLICT, state);
        if (state.status() == TradabilityState.Status.SOLD) return Result.error(ErrorCode.LISTING_SOLD, state);
        if (input.eligible()) {
            if (state.status() != TradabilityState.Status.INELIGIBLE) return Result.success(state);
        } else if (state.status() != TradabilityState.Status.ELIGIBLE) return Result.error(ErrorCode.LISTING_LOCKED, state);
        database.transition(id, state.version(), input.eligible() ? TradabilityState.Status.ELIGIBLE : TradabilityState.Status.INELIGIBLE);
        return changed(database.find(id));
    }

    Result changed(TradabilityState state) throws JsonProcessingException {
        String correlationId = MDC.get(CorrelationIdFilter.MDC_KEY);
        // Non-HTTP callers (the expiry consumer and scan) have no request correlation filter.
        if (correlationId == null) correlationId = UUID.randomUUID().toString();
        var event = new Event(Ids.newId(), "ListingTradabilityChanged", 1, "TradableListing",
                state.listingId(), state.sellerId(), state.status(), state.activeTradeId(),
                state.version(), state.updatedAt(), correlationId);
        database.enqueue(event, json.writeValueAsString(event), json.writeValueAsString(telemetry.capture()));
        return Result.success(state);
    }
}
