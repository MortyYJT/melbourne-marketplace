package com.melbournemarketplace.app;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.util.Set;

record OfferRequest(long expectedContentVersion, long amountCents, String message) {
    private static final Set<String> FIELDS = Set.of("expectedContentVersion", "amountCents", "message");

    static OfferRequest parse(JsonNode body) {
        if (!body.isObject() || body.properties().stream().anyMatch(f -> !FIELDS.contains(f.getKey()))) {
            throw DraftRequest.malformed();
        }
        var version = DraftRequest.version(body.get("expectedContentVersion"));
        var amount = DraftRequest.cents(body.path("amountCents"));
        return new OfferRequest(version, amount, message(body.get("message")));
    }

    private static String message(JsonNode node) {
        if (node == null) return null;
        if (!node.isTextual()) throw DraftRequest.malformed();
        var text = node.textValue();
        if (text.isEmpty() || text.codePointCount(0, text.length()) > 200 || text.indexOf(0) >= 0
                || !StandardCharsets.UTF_8.newEncoder().canEncode(text)) throw DraftRequest.invalid();
        return text;
    }
}
