package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;

abstract class ReservationHttpSupport extends ListingHttpSupport {
    UUID listing;
    UUID trade;
    String buyer;
    JsonNode pending;

    @BeforeEach
    void arrange() throws Exception {
        listing = draft(valid());
        api.expect(command(listing, "publish", 1, fresh()), 200);
        buyer = register();
        var offer = api.expect(send(buyer, listing, "offers",
                json.createObjectNode().put("amountCents", 100).put("expectedContentVersion", 1).toString(), fresh()), 201);
        channel(access, "WECHAT");
        channel(buyer, "PHONE");
        var accept = request("WECHAT");
        accept.remove("expectedTradeVersion");
        accept.put("expectedOfferVersion", 1).put("expectedRound", 1).put("expectedContentVersion", 1);
        pending = api.expect(call(access, "offers/" + offer.get("offerId").asText() + "/accept", accept, fresh()), 201);
        trade = UUID.fromString(pending.get("tradeId").asText());
    }

    String fresh() { return UUID.randomUUID().toString(); }

    String register() throws Exception {
        var peer = new AuthHttp(port, json);
        peer.register();
        return peer.expect(peer.login(), 200).get("accessToken").asText();
    }

    void channel(String actor, String type) throws Exception {
        assertThat(api.profile("PUT", "/contacts/" + type, actor, Map.of("value", fresh()), owner).statusCode())
                .isEqualTo(204);
    }

    ObjectNode request(String... channels) {
        var body = json.createObjectNode().put("expectedTradeVersion", 1);
        body.set("contactChannels", json.valueToTree(channels));
        return body;
    }

    HttpResponse<String> confirm(String actor, ObjectNode body, String requestKey) throws Exception {
        return call(actor, "trades/" + trade + "/confirm-reservation", body, requestKey);
    }

    HttpResponse<String> call(String actor, String path, ObjectNode body, String requestKey) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/" + path))
                .header("Idempotency-Key", requestKey).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
        if (actor != null) request.header("Authorization", "Bearer " + actor);
        return api.send(request);
    }
}
