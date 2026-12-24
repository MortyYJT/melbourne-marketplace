package com.melbournemarketplace.app;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

record ConfirmationRequest(long expectedTradeVersion, List<String> contactChannels) {
    static ConfirmationRequest parse(JsonNode body) {
        if (!body.isObject() || body.size() != 2) throw DraftRequest.malformed();
        return new ConfirmationRequest(DraftRequest.version(body.get("expectedTradeVersion")),
                AcceptanceRequest.channels(body));
    }
}
