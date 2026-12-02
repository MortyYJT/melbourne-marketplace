package com.melbournemarketplace.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;

@Component
class CdcSnapshotMapper {
    private final ObjectMapper json;
    private final Centroids centroids;

    CdcSnapshotMapper(ObjectMapper json, Centroids centroids) {
        this.json = json;
        this.centroids = centroids;
    }

    CdcDocument map(JsonNode row) {
        String id = text(row, "id");
        long version = required(row, "read_version").longValue();
        if (required(row, "archived").booleanValue()) {
            var tombstone =
                    json.createObjectNode()
                            .put("id", id)
                            .put("readVersion", version)
                            .put("visible", false)
                            .put("deleted", true);
            return new CdcDocument(id, version, tombstone);
        }
        String status = text(row, "status"), suburb = text(row, "suburb");
        List<String> images =
                json.convertValue(
                        required(row, "image_refs"),
                        new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {});
        var snapshot =
                new Snapshot(
                        id,
                        text(row, "seller_id"),
                        text(row, "title"),
                        text(row, "description"),
                        text(row, "category"),
                        text(row, "condition"),
                        status,
                        suburb,
                        required(row, "price_cents").longValue(),
                        version,
                        required(row, "content_version").longValue(),
                        required(row, "tradability_version").longValue(),
                        Instant.parse(text(row, "created_at")),
                        Instant.parse(text(row, "updated_at")),
                        List.of("AVAILABLE", "RESERVED", "SOLD").contains(status),
                        false,
                        images,
                        null);
        ObjectNode body = json.valueToTree(snapshot);
        body.remove("location");
        var point = centroids.find(suburb);
        if (point != null) body.set("location", json.valueToTree(point));
        return new CdcDocument(id, version, body);
    }

    private JsonNode required(JsonNode row, String name) {
        return row.required(name).requireNonNull();
    }

    private String text(JsonNode row, String name) {
        String value = required(row, name).textValue();
        if (value == null || value.equals("__debezium_unavailable_value"))
            throw new IllegalArgumentException("Incomplete CDC field: " + name);
        return value;
    }
}
