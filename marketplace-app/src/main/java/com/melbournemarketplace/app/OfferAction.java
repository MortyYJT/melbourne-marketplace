package com.melbournemarketplace.app;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Set;

record OfferAction(long expectedOfferVersion, long expectedRound, String action, Long amountCents, String message) {
    private static final Set<String> FIELDS = Set.of("expectedOfferVersion", "expectedRound", "action",
            "amountCents", "message");

    static OfferAction parse(String command, JsonNode body) {
        if (!body.isObject()) throw DraftRequest.malformed();
        long version = DraftRequest.version(body.get("expectedOfferVersion"));
        long round = DraftRequest.version(body.get("expectedRound"));
        if (!command.equals("rounds")) {
            if (body.size() != 2) throw DraftRequest.malformed();
            return new OfferAction(version, round, command.equals("reject") ? "REJECT" : "WITHDRAW", null, null);
        }
        if (body.properties().stream().anyMatch(field -> !FIELDS.contains(field.getKey()))
                || !body.path("action").isTextual()) throw DraftRequest.malformed();
        var action = body.get("action").textValue();
        if (!Set.of("COUNTER", "UPDATE", "AGREE").contains(action)) throw DraftRequest.invalid();
        var amount = DraftRequest.cents(body.path("amountCents"));
        if (amount == 0) throw DraftRequest.invalid();
        return new OfferAction(version, round, action, amount, OfferRequest.message(body.get("message")));
    }

    String operation() {
        return switch (action) {
            case "REJECT" -> "reject";
            case "WITHDRAW" -> "withdraw";
            default -> "addRound";
        };
    }

    boolean appends() {
        return operation().equals("addRound");
    }
}
