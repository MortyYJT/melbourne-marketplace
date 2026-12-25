package com.melbournemarketplace.common;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.melbournemarketplace.common.OutboxQueue.Claim;
import java.io.IOException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Set;
import java.util.UUID;

public final class EventEnvelope {
    private EventEnvelope() {}

    public static final class Invalid extends RuntimeException {}

    public record ReservationCheck(UUID eventId, UUID listingId, UUID tradeId, long expectedVersion,
                                   Instant deadline, String correlationId) {}

    public record Fact(UUID eventId, String eventType, String aggregateType, UUID aggregateId,
                       long aggregateVersion, Instant occurredAt, JsonNode payload) {
        public UUID reference(String name) {
            return UUID.fromString(payload.get(name).textValue());
        }
    }

    public static Fact fact(ObjectMapper json, String key, byte[] body) {
        require(body != null);
        try {
            var root = json.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(body);
            require(root != null && root.isObject() && root.path("payload").isObject());
            fields(root, "eventId", "eventType", "schemaVersion", "aggregateType", "aggregateId", "aggregateVersion",
                    "occurredAt", "correlationId", "payload");
            require(uuid(root, "eventId").equals(key));
            require(number(root, "schemaVersion") == 1);
            var trace = root.path("correlationId").textValue();
            require(trace != null && trace.matches("[A-Za-z0-9._-]{1,64}"));
            var fact = new Fact(UUID.fromString(key), root.path("eventType").asText(),
                    root.path("aggregateType").asText(), UUID.fromString(uuid(root, "aggregateId")),
                    number(root, "aggregateVersion"), time(root, "occurredAt"), root.get("payload"));
            validateFact(fact);
            return fact;
        } catch (IOException invalid) {
            throw new Invalid();
        }
    }

    private static JsonNode timedEnvelope(ObjectMapper json, String key, byte[] body, String type) {
        require(body != null);
        try {
            var root = json.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(body);
            require(root != null && root.isObject());
            fields(root, "eventId", "eventType", "schemaVersion", "aggregateType", "aggregateId", "aggregateVersion",
                    "occurredAt", "correlationId", "node", "generation", "dueAt", "payload");
            require(uuid(root, "eventId").equals(key));
            oneOf(root, "eventType", type);
            require(number(root, "schemaVersion") == 1);
            number(root, "aggregateVersion");
            time(root, "occurredAt");
            var trace = root.path("correlationId").textValue();
            require(trace != null && trace.matches("[A-Za-z0-9._-]{1,64}"));
            require(root.path("dueAt").equals(root.path("payload").path("dueAt")));
            return root;
        } catch (IOException invalid) {
            throw new Invalid();
        }
    }

    public static ReservationCheck reservationCheck(ObjectMapper json, String key, byte[] body) {
        var root = timedEnvelope(json, key, body, "ReservationExpiryCheck");
        oneOf(root, "aggregateType", "TRADE");
        oneOf(root, "node", "RESERVATION_EXPIRE");
        var payload = root.path("payload");
        fields(payload, "tradeId", "listingId", "expectedVersion", "dueAt");
        var trade = uuid(payload, "tradeId");
        require(trade.equalsIgnoreCase(uuid(root, "aggregateId")));
        var version = number(payload, "expectedVersion");
        require(number(root, "generation") == version);
        return new ReservationCheck(UUID.fromString(key), UUID.fromString(uuid(payload, "listingId")),
                UUID.fromString(trade), version, time(payload, "dueAt"), root.path("correlationId").textValue());
    }

    public static ReminderDue reminder(ObjectMapper json, String key, byte[] body) {
        var root = timedEnvelope(json, key, body, "ReminderDue");
        var payload = root.path("payload");
        var node = reminderNode(payload);
        oneOf(root, "node", node);
        var type = oneOf(root, "aggregateType", payload.path("subjectType").textValue());
        var subject = uuid(payload, "subjectId");
        require(subject.equalsIgnoreCase(uuid(root, "aggregateId")));
        var generation = number(payload, "generation");
        require(number(root, "generation") == generation);
        // A listing event carries its read version separately from its expiry generation.
        if (type.equals("TRADE")) require(number(root, "aggregateVersion") == generation);
        var due = time(payload, "dueAt");
        var until = payload.has("validUntil") ? time(payload, "validUntil") : null;
        require(until == null || until.isAfter(due));
        return new ReminderDue(UUID.fromString(key), type, UUID.fromString(subject), node, generation, due, until);
    }

    private static String reminderNode(JsonNode p) {
        fields(p, "subjectType", "subjectId", "node", "generation", "dueAt", "validUntil");
        var type = oneOf(p, "subjectType", "LISTING", "TRADE");
        return type.equals("LISTING") ? oneOf(p, "node", "LISTING_LAST_3D")
                : oneOf(p, "node", "RESERVATION_LAST_2H", "RESERVED_DAY_3", "RESERVED_DAY_7", "COMPLETION_LAST_24H");
    }

    static String encode(ObjectMapper json, Claim claim) {
        require(claim.schemaVersion() == 1 && claim.correlationId().matches("[A-Za-z0-9._-]{1,64}"));
        try {
            var payload = json.readTree(claim.payload());
            require(payload.isObject());
            var root = json.createObjectNode()
                    .put("eventId", claim.eventId().toString())
                    .put("eventType", claim.eventType())
                    .put("schemaVersion", claim.schemaVersion())
                    .put("aggregateType", claim.aggregateType())
                    .put("aggregateId", claim.aggregateId().toString())
                    .put("aggregateVersion", claim.aggregateVersion())
                    .put("occurredAt", claim.occurredAt().toString())
                    .put("correlationId", claim.correlationId());
            validate(claim, payload, root);
            require(root.has("dueAt") == (claim.deliverAt() != null));
            root.set("payload", payload);
            return json.writeValueAsString(root);
        } catch (JsonProcessingException invalid) {
            throw new Invalid();
        }
    }

    // Only the public event fields may leave the outbox. Free text stays in the business tables.
    private static void validate(Claim claim, JsonNode p, ObjectNode root) {
        switch (claim.eventType()) {
            case "ReservationExpiryCheck" -> {
                fields(p, "tradeId", "listingId", "expectedVersion", "dueAt");
                identity(claim.aggregateType(), claim.aggregateId(), "TRADE", p, "tradeId");
                uuid(p, "listingId");
                timed(claim, p, root, "RESERVATION_EXPIRE", number(p, "expectedVersion"));
            }
            case "ReminderDue" -> {
                var node = reminderNode(p);
                identity(claim.aggregateType(), claim.aggregateId(), p.path("subjectType").textValue(), p, "subjectId");
                if (p.has("validUntil")) time(p, "validUntil");
                timed(claim, p, root, node, number(p, "generation"));
            }
            default -> validateFact(new Fact(claim.eventId(), claim.eventType(), claim.aggregateType(),
                    claim.aggregateId(), claim.aggregateVersion(), claim.occurredAt(), p));
        }
    }

    private static void validateFact(Fact fact) {
        var p = fact.payload();
        switch (fact.eventType()) {
            case "ListingChanged", "ListingOfflined", "ListingRenewed" -> {
                fields(p, "listingId", "contentVersion", "readVersion", "expiryGeneration", "reason");
                identity(fact.aggregateType(), fact.aggregateId(), "LISTING", p, "listingId");
                number(p, "contentVersion");
                require(number(p, "readVersion") == fact.aggregateVersion());
                number(p, "expiryGeneration");
                code(p, "reason");
            }
            case "OfferSubmitted", "OfferRoundAdded", "OfferEnded" -> {
                fields(p, "offerId", "recipientId", "round", "action", "reason");
                identity(fact.aggregateType(), fact.aggregateId(), "OFFER", p, "offerId");
                uuid(p, "recipientId");
                number(p, "round");
                code(p, "action");
                if (p.has("reason")) code(p, "reason");
            }
            case "ReservationCreated", "ReservationConfirmed", "ReservationEnded" -> {
                fields(p, "tradeId", "listingId", "version", "status", "reason");
                identity(fact.aggregateType(), fact.aggregateId(), "TRADE", p, "tradeId");
                uuid(p, "listingId");
                require(number(p, "version") == fact.aggregateVersion());
                switch (fact.eventType()) {
                    case "ReservationCreated" -> oneOf(p, "status", "PENDING_CONFIRMATION");
                    case "ReservationConfirmed" -> oneOf(p, "status", "RESERVED");
                    default -> oneOf(p, "status", "CANCELLED", "EXPIRED");
                }
                if (p.has("reason")) code(p, "reason");
            }
            case "CompletionReported", "TradeCompleted", "CompletionClosed" -> {
                fields(p, "tradeId", "version", "actorRole", "completionDueAt");
                identity(fact.aggregateType(), fact.aggregateId(), "TRADE", p, "tradeId");
                require(number(p, "version") == fact.aggregateVersion());
                oneOf(p, "actorRole", "BUYER", "SELLER", "SYSTEM");
                if (p.has("completionDueAt")) time(p, "completionDueAt");
            }
            case "RiskFlagStarted", "RiskFlagEnded" -> {
                fields(p, "userId", "periodId", "action");
                identity(fact.aggregateType(), fact.aggregateId(), "RISK", p, "userId");
                uuid(p, "periodId");
                oneOf(p, "action", fact.eventType().equals("RiskFlagStarted") ? "START" : "END");
            }
            default -> throw new Invalid();
        }
    }

    private static void timed(Claim claim, JsonNode p, ObjectNode root, String node, long generation) {
        require(time(p, "dueAt").equals(claim.deliverAt()));
        // PostgreSQL can encode the same instant with different offsets. Preserve the producer's string.
        root.put("node", node).put("generation", generation).set("dueAt", p.get("dueAt"));
    }

    private static void identity(String actual, UUID id, String type, JsonNode p, String field) {
        require(type.equals(actual) && id.toString().equalsIgnoreCase(uuid(p, field)));
    }

    private static void fields(JsonNode p, String... names) {
        var allowed = Set.of(names);
        for (var field : p.properties()) require(allowed.contains(field.getKey()));
    }

    private static String uuid(JsonNode p, String field) {
        var value = p.path(field).asText();
        require(value.matches("(?i)[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}"));
        return value;
    }

    private static long number(JsonNode p, String field) {
        var value = p.path(field);
        require(value.isIntegralNumber() && value.canConvertToLong() && value.longValue() > 0);
        return value.longValue();
    }

    private static void code(JsonNode p, String field) {
        var value = p.path(field);
        require(value.isTextual() && value.textValue().matches("[A-Za-z][A-Za-z0-9_]{0,63}"));
    }

    private static String oneOf(JsonNode p, String field, String... choices) {
        var value = p.path(field).asText();
        require(Set.of(choices).contains(value));
        return value;
    }

    private static Instant time(JsonNode p, String field) {
        var value = p.path(field).asText();
        require(value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}([.][0-9]+)?(Z|[+-][0-9]{2}:[0-9]{2})"));
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeParseException invalid) {
            throw new Invalid();
        }
    }

    private static void require(boolean valid) {
        if (!valid) throw new Invalid();
    }
}
