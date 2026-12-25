package com.melbournemarketplace.app;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

record AcceptanceRequest(long expectedOfferVersion, long expectedRound, long expectedContentVersion,
                         List<String> contactChannels) {
    static AcceptanceRequest parse(JsonNode body) {
        if (!body.isObject() || body.size() != 4) throw DraftRequest.malformed();
        return new AcceptanceRequest(DraftRequest.version(body.get("expectedOfferVersion")),
                DraftRequest.version(body.get("expectedRound")), DraftRequest.version(body.get("expectedContentVersion")),
                channels(body));
    }

    static List<String> channels(JsonNode body) {
        if (!body.path("contactChannels").isArray()) throw DraftRequest.malformed();
        var selected = new TreeSet<String>();
        for (var channel : body.get("contactChannels")) {
            if (!channel.isTextual()) throw DraftRequest.malformed();
            if (!CHANNELS.contains(channel.textValue()) || !selected.add(channel.textValue())) {
                throw DraftRequest.invalid();
            }
        }
        if (selected.isEmpty()) throw DraftRequest.invalid();
        return List.copyOf(selected);
    }

    private static final Set<String> CHANNELS = Set.of("WECHAT", "PHONE", "WHATSAPP", "EMAIL");
}
