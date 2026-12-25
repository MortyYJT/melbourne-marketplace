package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TradeHistoryTests extends ReservationHttpSupport {
    @BeforeEach
    void retireMedia() {
        // Exercise independent trade progress when storage is absent and neither variant is eligible.
        jdbc.update("UPDATE photos SET image_status='DELETING',thumb_status='DELETED' WHERE owner_id=?", owner);
    }

    @Test
    void progressIsPrivateAndScopedToEachParticipant() throws Exception {
        var other = register();
        for (var path : List.of("mine", trade.toString())) {
            assertThat(get(null, path).statusCode()).isEqualTo(401);
            error(get(access, path + "?actor=other"), 400, "BAD_REQUEST", false);
        }
        error(get(other, trade.toString()), 404, "NOT_FOUND", false);
        error(get(access, fresh()), 404, "NOT_FOUND", false);
        assertThat(read(other, "mine").required("items")).isEmpty();
        var mine = read(buyer, trade.toString());
        assertThat(mine.required("role").asText()).isEqualTo("BUYER");
        assertThat(mine.has("selectedChannels")).isFalse();
        assertThat(actions(mine)).containsExactly("confirmReservation", "decline");
        assertThat(mine.at("/listingAtAcceptance/title").asText()).isEqualTo("Desk");
        assertThat(mine.at("/listingAtAcceptance/images")).isEmpty();
        var seller = read(access, trade.toString());
        assertThat(seller.required("role").asText()).isEqualTo("SELLER");
        assertThat(types(seller)).containsExactly("WECHAT");
        assertThat(actions(seller)).containsExactly("cancel", "replaceGrants");
        ((ObjectNode) seller).remove("listingAtAcceptance");
        assertThat(read(access, "mine").at("/items/0")).isEqualTo(seller);
    }

    @Test
    void confirmedReportsAndCompletionKeepTheAcceptedPriceAndVersionedTimeline() throws Exception {
        api.expect(confirm(buyer, request("PHONE"), fresh()), 200);
        var item = read(buyer, "mine").at("/items/0");
        assertThat(types(item)).containsExactly("PHONE");
        assertThat(actions(item)).containsExactly("complete", "cancel", "replaceGrants");
        for (int version : List.of(2, 3)) {
            var actor = version == 2 ? buyer : access;
            var result = api.expect(call(actor, "trades/" + trade + "/confirm-completion",
                    json.createObjectNode().put("expectedTradeVersion", version), fresh()), 200);
            var progress = read(buyer, trade.toString());
            result.properties().forEach(field -> assertThat(progress.required(field.getKey())).isEqualTo(field.getValue()));
            assertThat(progress.required("amountCents").asLong()).isEqualTo(100);
            assertThat(progress.required("acceptedRound").asInt()).isOne();
            assertThat(progress.required("listingVersion").asLong()).isOne();
            assertThat(progress.required("history").size()).isEqualTo(version + 1);
            if (version == 2) {
                assertThat(actions(progress)).containsExactly("replaceGrants");
                assertThat(actions(read(access, trade.toString()))).containsExactly("complete", "replaceGrants");
            }
        }
        jdbc.update("UPDATE trades SET contact_until=completed_at+interval '1 microsecond' WHERE id=?", trade);
        var sold = read(buyer, trade.toString());
        assertThat(actions(sold)).isEmpty();
        assertThat(sold.has("selectedChannels") || sold.has("contactUntil")).isFalse();
        assertThat(sold.at("/listingAtAcceptance/status").asText()).isEqualTo("SOLD");
        assertThat(sold.get("history").valueStream().map(entry -> entry.get("status").asText()))
                .containsExactly("PENDING_CONFIRMATION", "RESERVED", "PENDING_COMPLETION", "COMPLETED");
        for (var entry : sold.get("history")) {
            assertThat(entry.size()).isEqualTo(2);
            Instant.parse(entry.required("at").asText());
        }
    }

    @Test
    void elapsedReservationRemovesPermissionsWithoutSettlement() throws Exception {
        jdbc.update("""
                UPDATE trades SET created_at=now()-interval '13 hours',reservation_due_at=now()-interval '1 hour'
                WHERE id=?
                """, trade);
        for (var actor : List.of(buyer, access)) {
            var item = read(actor, trade.toString());
            assertThat(item.required("status").asText()).isEqualTo("PENDING_CONFIRMATION");
            assertThat(actions(item)).isEmpty();
            assertThat(item.has("selectedChannels") || item.has("listingAtAcceptance")).isFalse();
            assertThat(read(actor, "mine").at("/items/0")).isEqualTo(item);
        }
        assertThat(jdbc.queryForObject("SELECT version FROM trades WHERE id=?", Long.class, trade)).isOne();
    }

    @Test
    void cancelledHistoryHasOnlyThePublicReasonCodeAndNoGrantsOrImages() throws Exception {
        var note = fresh();
        api.expect(call(access, "trades/" + trade + "/cancel",
                json.createObjectNode().put("expectedTradeVersion", 1).put("reason", note), fresh()), 200);
        for (var actor : List.of(buyer, access)) {
            var item = read(actor, trade.toString());
            assertThat(item.required("endReason").asText()).isEqualTo("SELLER_CANCELLED");
            assertThat(item.toString().contains(note)).isFalse();
            assertThat(item.has("listingAtAcceptance") || item.has("selectedChannels")).isFalse();
            assertThat(actions(item)).isEmpty();
        }
    }

    @Test
    void invalidPagesAndWrongTradeProvenanceDoNotExposeRows() throws Exception {
        for (var query : List.of("limit=0", "limit=01", "limit=101", "limit=1&limit=2", "cursor=", "cursor=bad")) {
            error(get(buyer, "mine?" + query), 400, "BAD_REQUEST", false);
        }
        jdbc.update("UPDATE trades SET amount_cents=99 WHERE id=?", trade);
        error(get(buyer, trade.toString()), 404, "NOT_FOUND", false);
    }

    @Test
    void tiedCreationTimesUseDescendingDatabaseIdsAndAnOwnerBoundCursor() throws Exception {
        var first = trade;
        arrange();
        jdbc.update("UPDATE trades SET created_at=(SELECT created_at FROM trades WHERE id=?) WHERE id=?", first, trade);
        var order = jdbc.queryForList("SELECT id::text FROM trades WHERE seller_id=? ORDER BY trades.id DESC",
                String.class, owner);
        var page = read(access, "mine?limit=1");
        var cursor = page.required("nextCursor").asText();
        assertThat(page.at("/items/0/tradeId").asText()).isEqualTo(order.getFirst());
        var next = read(access, "mine?cursor=" + cursor);
        assertThat(next.at("/items/0/tradeId").asText()).isEqualTo(order.getLast());
        assertThat(next.has("nextCursor")).isFalse();
        error(get(buyer, "mine?cursor=" + cursor), 400, "BAD_REQUEST", false);
        error(get(access, "mine?cursor=" + cursor + "a"), 400, "BAD_REQUEST", false);
    }

    private List<String> actions(JsonNode row) {
        return row.required("allowedActions").valueStream().map(JsonNode::asText).toList();
    }

    private List<String> types(JsonNode row) {
        return row.required("selectedChannels").valueStream().map(JsonNode::asText).toList();
    }

    private JsonNode read(String actor, String path) throws Exception {
        var response = get(actor, path);
        var body = api.expect(response, 200);
        assertThat(response.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
        assertThat(response.headers().allValues("Set-Cookie")).isEmpty();
        return body;
    }

    private HttpResponse<String> get(String actor, String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/trades/" + path))
                .header("X-User-Id", owner.toString());
        if (actor != null) request.header("Authorization", "Bearer " + actor);
        return api.send(request);
    }
}
