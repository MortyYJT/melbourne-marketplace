package com.melbournemarketplace.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.melbournemarketplace.listing.Draft;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

final class DraftRequest {
    private static final Set<String> FIELDS = Set.of("title", "description", "categoryId", "suburbId",
            "priceMode", "priceCents", "appearance", "functionStatus", "functionNote", "deliveryModes",
            "brand", "model", "originalPriceCents", "photoIds");
    private static final Set<String> PRICES = Set.of("FIXED", "NEGOTIABLE", "FREE");
    private static final Set<String> APPEARANCES = Set.of(
            "NEW", "LIKE_NEW", "LIGHT_WEAR", "VISIBLE_WEAR", "HEAVY_WEAR");
    private static final Set<String> FUNCTIONS = Set.of(
            "WORKING", "PARTIAL", "NOT_WORKING", "UNTESTED", "NOT_APPLICABLE");
    private static final Set<String> DELIVERY = Set.of("PICKUP", "PUBLIC_MEETUP", "SELLER_DELIVERY");

    private DraftRequest() {}

    record Patch(long expectedVersion, Draft fields) {}

    static Patch patch(JsonNode body) {
        if (!(body instanceof ObjectNode object)) throw malformed();
        var fields = object.deepCopy();
        var version = fields.remove("expectedContentVersion");
        return new Patch(version(version), parse(fields, true));
    }

    static long expectedReadVersion(JsonNode body) {
        if (!body.isObject() || body.size() != 1) throw malformed();
        return version(body.get("expectedReadVersion"));
    }

    private static long version(JsonNode value) {
        if (value == null || !value.isIntegralNumber()) throw malformed();
        if (!value.canConvertToLong() || value.longValue() < 1) throw invalid();
        return value.longValue();
    }

    static Draft parse(JsonNode body) {
        return parse(body, false);
    }

    static void validatePrice(String mode, Long price) {
        if (mode != null && price != null && mode.equals("FREE") != (price == 0)) throw invalid();
    }

    private static Draft parse(JsonNode body, boolean sparse) {
        if (!body.isObject() || body.properties().stream().anyMatch(f -> !FIELDS.contains(f.getKey()))) {
            throw malformed();
        }
        var mode = option(body.get("priceMode"), PRICES);
        var price = cents(body.get("priceCents"));
        validatePrice(mode, price);

        var modes = new ArrayList<String>();
        for (var item : array(body.get("deliveryModes"), 3)) {
            var value = option(item, DELIVERY);
            if (modes.contains(value)) throw invalid();
            modes.add(value);
        }
        var photos = new ArrayList<UUID>();
        for (var item : array(body.get("photoIds"), 9)) {
            var photo = uuid(item);
            if (photos.contains(photo)) throw invalid();
            photos.add(photo);
        }
        return new Draft(text(body.get("title")), text(body.get("description")), uuid(body.get("categoryId")),
                uuid(body.get("suburbId")), mode, price, option(body.get("appearance"), APPEARANCES),
                option(body.get("functionStatus"), FUNCTIONS), text(body.get("functionNote")),
                sparse && !body.has("deliveryModes") ? null : List.copyOf(modes),
                text(body.get("brand")), text(body.get("model")), cents(body.get("originalPriceCents")),
                sparse && !body.has("photoIds") ? null : List.copyOf(photos));
    }

    private static Iterable<JsonNode> array(JsonNode node, int limit) {
        if (node == null) return List.of();
        if (!node.isArray()) throw malformed();
        if (node.size() > limit) throw invalid();
        return node;
    }

    private static UUID uuid(JsonNode node) {
        if (node == null) return null;
        if (!node.isTextual()) throw malformed();
        return uuid(node.textValue());
    }

    static UUID uuid(String value) {
        if (!value.matches("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")) {
            throw malformed();
        }
        return UUID.fromString(value);
    }

    private static Long cents(JsonNode node) {
        if (node == null) return null;
        if (!node.isIntegralNumber()) throw malformed();
        if (!node.canConvertToLong() || node.longValue() < 0 || node.longValue() > 9007199254740991L) {
            throw invalid();
        }
        return node.longValue();
    }

    private static String option(JsonNode node, Set<String> allowed) {
        if (node == null) return null;
        if (!node.isTextual()) throw malformed();
        if (!allowed.contains(node.textValue())) throw invalid();
        return node.textValue();
    }

    private static String text(JsonNode node) {
        if (node == null) return null;
        if (!node.isTextual()) throw malformed();
        var value = node.textValue();
        int start = 0;
        int end = value.length();
        while (start < end && space(value.charAt(start))) start++;
        while (start < end && space(value.charAt(end - 1))) end--;
        // Reject invalid Unicode before JDBC can silently replace it in the stored version.
        if (start == end || value.indexOf(0) >= 0 || !StandardCharsets.UTF_8.newEncoder().canEncode(value)) {
            throw invalid();
        }
        return value.substring(start, end);
    }

    static boolean blank(String text) {
        return text == null || text.chars().allMatch(c -> space((char) c));
    }

    private static boolean space(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c) || c == 0x85;
    }

    static ResponseStatusException malformed() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST);
    }

    static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY);
    }
}
