package com.melbournemarketplace.app;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;

abstract class ListingHttpSupport extends DraftHttpSupport {
    final UUID root = UUID.randomUUID();
    final UUID leaf = UUID.randomUUID();
    final UUID suburb = UUID.randomUUID();

    @BeforeEach
    void catalog() {
        jdbc.update("INSERT INTO suburbs VALUES (?,?,'Test','0300','1',0,0)", suburb, suburb.toString());
        var sql = "INSERT INTO categories(id,parent_id,code,name_en,name_zh) VALUES (?,?,?,'T','T')";
        jdbc.update(sql, root, null, root.toString());
        jdbc.update(sql, leaf, root, leaf.toString());
    }

    ObjectNode valid() {
        var draft = json.createObjectNode().put("title", "Desk").put("description", "Oak")
                .put("categoryId", leaf.toString()).put("suburbId", suburb.toString())
                .put("priceMode", "FIXED").put("priceCents", 100)
                .put("appearance", "LIKE_NEW").put("functionStatus", "WORKING");
        draft.putArray("deliveryModes").add("PICKUP");
        draft.putArray("photoIds").add(photo(owner).toString());
        return draft;
    }

    UUID draft(ObjectNode body) throws Exception {
        return UUID.fromString(created(body.toString(), UUID.randomUUID().toString()).get("listingId").asText());
    }

    HttpResponse<String> send(String token, UUID id, String action, String body, String... keys) throws Exception {
        var uri = URI.create("http://localhost:" + port + "/api/v1/listings/" + id + "/" + action);
        var request = HttpRequest.newBuilder(uri).header("X-User-Id", owner.toString())
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        if (token != null) request.header("Authorization", "Bearer " + token);
        for (var header : keys) request.header("Idempotency-Key", header);
        return api.send(request);
    }

    HttpResponse<String> command(UUID id, String action, long version, String requestKey) throws Exception {
        return send(access, id, action, "{\"expectedReadVersion\":" + version + "}", requestKey);
    }
}
