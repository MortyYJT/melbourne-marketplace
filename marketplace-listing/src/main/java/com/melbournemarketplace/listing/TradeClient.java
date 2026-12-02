package com.melbournemarketplace.listing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.CorrelationIdFilter;
import com.melbournemarketplace.common.ErrorCode;
import org.slf4j.MDC;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;

@Component
class TradeClient {
    record Reply(TradeApi.Snapshot snapshot, ErrorCode error) {}
    private final TradeApi api;
    private final ObjectMapper json;
    private final TradeAuthorityGuard guard;
    TradeClient(TradeApi api, ObjectMapper json, TradeAuthorityGuard guard) { this.api = api; this.json = json; this.guard = guard; }
    Reply send(PublicationClaim claim) throws JsonProcessingException {
        ResponseEntity<String> response;
        var command = json.readValue(claim.commandPayload(), TradeApi.Command.class);
        try {
            response = guard.call(() -> api.command(claim.listingId(), claim.commandId(), MDC.get(CorrelationIdFilter.MDC_KEY), command));
        } catch (RestClientException exception) { return new Reply(null, ErrorCode.UPSTREAM_UNAVAILABLE); }
        int status = response.getStatusCode().value();
        if (status >= 500) return new Reply(null, ErrorCode.UPSTREAM_UNAVAILABLE);
        if (status == 200) return new Reply(json.readValue(response.getBody(), TradeApi.Snapshot.class), null);
        if (status == 404) return new Reply(null, ErrorCode.STATE_CONFLICT);
        if (status == 409 && response.hasBody()) {
            try {
                var body = json.readTree(response.getBody());
                ErrorCode error = switch (body.path("code").asText()) {
                    case "VERSION_CONFLICT" -> ErrorCode.VERSION_CONFLICT;
                    case "LISTING_LOCKED" -> ErrorCode.LISTING_LOCKED;
                    case "LISTING_SOLD" -> ErrorCode.LISTING_SOLD;
                    default -> ErrorCode.INTERNAL_ERROR;
                };
                var snapshot = error != ErrorCode.INTERNAL_ERROR && body.hasNonNull("currentState")
                        ? json.treeToValue(body.get("currentState"), TradeApi.Snapshot.class) : null;
                return new Reply(snapshot, error);
            } catch (JsonProcessingException exception) {
                // An unrecognized 4xx is a final integration failure, not a transport uncertainty.
                return new Reply(null, ErrorCode.INTERNAL_ERROR);
            }
        }
        return new Reply(null, ErrorCode.INTERNAL_ERROR);
    }
}
