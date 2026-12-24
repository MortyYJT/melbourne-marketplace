package com.melbournemarketplace.app;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;

record ReservationEndRequest(String command, long expectedTradeVersion, String reason) {
    static ReservationEndRequest parse(String command, JsonNode body) {
        if (!body.isObject()) throw DraftRequest.malformed();
        long version = DraftRequest.version(body.get("expectedTradeVersion"));
        if (command.equals("decline")) {
            if (body.size() != 1) throw DraftRequest.malformed();
            return new ReservationEndRequest(command, version, null);
        }
        if (body.size() != 2 || !body.path("reason").isTextual()) throw DraftRequest.malformed();
        var reason = body.get("reason").textValue();
        if (reason.indexOf(0) >= 0 || !StandardCharsets.UTF_8.newEncoder().canEncode(reason)
                || reason.codePoints().allMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c) || c == 0x85)) {
            throw DraftRequest.invalid();
        }
        return new ReservationEndRequest(command, version, reason);
    }

    boolean decline() { return command.equals("decline"); }
}
