package com.melbournemarketplace.app;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

record TradeChannels(long expectedTradeVersion, List<String> contactChannels) {
    static TradeChannels parse(JsonNode body) {
        if (!body.isObject() || body.size() != 2) throw DraftRequest.malformed();
        return new TradeChannels(DraftRequest.version(body.get("expectedTradeVersion")),
                AcceptanceRequest.channels(body));
    }
}
