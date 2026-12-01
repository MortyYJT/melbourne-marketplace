package com.melbournemarketplace.listing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.BusinessException;
import com.melbournemarketplace.common.ErrorCode;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
class PublicationService {
    private final PublicationClaims claims;
    private final TradeClient trade;
    private final ObjectMapper json;
    PublicationService(PublicationClaims claims, TradeClient trade, ObjectMapper json) {
        this.claims = claims; this.trade = trade; this.json = json;
    }
    PublicationClaims.PublicResult execute(UUID id, UUID owner, UUID key, boolean eligible, long contentVersion) throws JsonProcessingException {
        var claim = claims.claim(id, owner, key, eligible, contentVersion);
        // No database transaction spans network I/O. Only the current lease can complete the row.
        var result = claim.status().equals("COMPLETED")
                ? new PublicationClaims.StoredResult(claim.responseStatus(), claim.responseBody())
                : claims.finish(claim, trade.send(claim));
        if (result.status() == 200) return json.readValue(result.body(), PublicationClaims.PublicResult.class);
        var error = json.readTree(result.body());
        throw new BusinessException(ErrorCode.valueOf(error.path("code").asText()), error.path("detail").asText());
    }
}
