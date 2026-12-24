package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.melbournemarketplace.user.CancellationRisk;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class OfferHistoryTests extends ListingHttpSupport {
    private String buyer;
    private UUID item;
    private UUID offer;

    @BeforeEach
    void initialOffer() throws Exception {
        buyer = register();
        item = draft(valid().put("priceMode", "NEGOTIABLE"));
        api.expect(command(item, "publish", 1, fresh()), 200);
        offer = submit();
        // This suite has no storage credentials. Exercise missing thumbnails without a fallback.
        jdbc.update("UPDATE photos SET thumb_status='DELETING' WHERE owner_id=?", owner);
    }

    @Test
    void onlyParticipantsSeeTheHistoryAndOnlyTheSellerListIncludesRisk() throws Exception {
        var stranger = register();
        for (var path : List.of("offers/mine", listing(), detail())) {
            api.expect(get(null, path), 401);
            error(get(buyer, path + "?version=1"), 400, "BAD_REQUEST", false);
        }
        error(get(stranger, detail()), 404, "NOT_FOUND", false);
        error(get(buyer, listing()), 404, "NOT_FOUND", false);
        error(get(access, "offers/" + fresh()), 404, "NOT_FOUND", false);
        assertThat(read(access, "offers/mine").get("items")).isEmpty();
        assertThat(read(stranger, "offers/mine").get("items")).isEmpty();
        var mine = read(buyer, detail());
        assertThat(read(buyer, "offers/mine").at("/items/0")).isEqualTo(mine);
        assertThat(mine.has("buyerRisk")).isFalse();
        assertThat(mine.get("summary").size()).isEqualTo(4);
        assertThat(mine.get("rounds").size()).isOne();
        assertThat(mine.at("/rounds/0/message").asText()).isEqualTo("Original");
        assertThat(actions(mine)).containsExactly("UPDATE", "withdraw");
        var seller = read(access, detail());
        assertThat(seller.has("buyerRisk")).isFalse();
        assertThat(actions(seller)).containsExactly("COUNTER", "reject");
        var entry = read(access, listing()).at("/items/0");
        assertThat(entry.required("buyerRisk").booleanValue()).isFalse();
        assertThat(actions(entry)).isEqualTo(actions(seller));
    }

    @Test
    void historyUsesTheOriginalVersionAndCurrentListingState() throws Exception {
        change(access, "rounds", """
                {"expectedOfferVersion":1,"expectedRound":1,"action":"COUNTER","amountCents":85,"message":"Second"}
                """, 201);
        var live = read(buyer, detail());
        assertThat(actions(live)).containsExactlyInAnyOrder("COUNTER", "AGREE", "withdraw", "reject");
        assertThat(actions(read(access, detail()))).containsExactly("UPDATE");
        api.expect(command(item, "unpublish", 2, fresh()), 200);
        assertThat(read(buyer, detail()).at("/summary/listingStatus").asText()).isEqualTo("OFFLINE");
        jdbc.update("UPDATE photos SET thumb_status='READY' WHERE owner_id=?", owner);
        var edit = HttpRequest.newBuilder(uri("listings/" + item)).header("Authorization", "Bearer " + access)
                .header("Content-Type", "application/json").header("Idempotency-Key", fresh())
                .method("PATCH", HttpRequest.BodyPublishers.ofString("""
                        {"expectedContentVersion":1,"priceCents":350,"title":"New","appearance":"NEW"}
                        """));
        api.expect(api.send(edit), 200);
        api.expect(command(item, "publish", 4, fresh()), 200);
        jdbc.update("UPDATE photos SET thumb_status='DELETED' WHERE owner_id=?", owner);
        var old = read(buyer, detail());
        assertThat(old.get("listingVersion").asLong()).isOne();
        assertThat(old.path("status").asText()).isEqualTo("CLOSED");
        assertThat(actions(old)).isEmpty();
        assertThat(old.get("summary")).isEqualTo(live.get("summary"));
        assertThat(old.at("/summary/title").asText()).isEqualTo("Desk");
        assertThat(old.at("/summary/priceCents").asLong()).isEqualTo(100);
        assertThat(old.at("/summary/appearance").asText()).isEqualTo("LIKE_NEW");
        assertThat(old.get("rounds")).isEqualTo(live.get("rounds"));
        assertThat(old.at("/rounds/1/message").asText()).isEqualTo("Second");
    }

    @Test
    void signedContinuationUsesDatabaseTimeAndIdAndIsPrivateToItsScope() throws Exception {
        change(buyer, "withdraw", "{\"expectedOfferVersion\":1,\"expectedRound\":1}", 200);
        submit();
        jdbc.update("UPDATE offers SET created_at=statement_timestamp()-interval '1 hour' WHERE listing_id=?", item);
        var ids = jdbc.queryForList("SELECT id::text FROM offers WHERE listing_id=? ORDER BY id DESC", String.class, item);
        var first = read(buyer, "offers/mine?limit=1");
        var suffix = "?cursor=" + first.required("nextCursor").asText();
        var next = read(buyer, "offers/mine" + suffix);
        assertThat(first.at("/items/0/offerId").asText()).isEqualTo(ids.getFirst());
        assertThat(next.at("/items/0/offerId").asText()).isEqualTo(ids.getLast());
        assertThat(next.has("nextCursor")).isFalse();
        for (var path : List.of(listing() + suffix, "offers/mine" + suffix, "offers/mine?limit=101",
                "offers/mine?limit=0", "offers/mine?limit=2&limit=3", "offers/mine?cursor=")) {
            error(get(access, path), 400, "BAD_REQUEST", false);
        }
        error(get(buyer, "offers/mine" + suffix + "x"), 400, "BAD_REQUEST", false);
    }

    @Test
    void sixthCancellationCountsAtTheUpperButNotTheLowerBoundary(@Autowired CancellationRisk risks) {
        var actor = jdbc.queryForObject("SELECT buyer_id FROM offers WHERE id=?", UUID.class, offer);
        var now = Instant.parse("2026-01-31T00:00:00Z");
        var start = now.minus(Duration.ofDays(30));
        // Seven different cancelled trades, five inside the window and one at each endpoint.
        jdbc.update("""
                WITH fixture AS (
                    SELECT gen_random_uuid() AS id,?::timestamptz+n*interval '5 days' AS ended
                    FROM generate_series(0,6) n
                ), accepted AS (
                    INSERT INTO offers(id,listing_id,buyer_id,seller_id,listing_version_no,status,created_at,expires_at)
                    SELECT id,?,?,?,1,'ACCEPTED',ended-interval '1 day',ended+interval '2 days' FROM fixture RETURNING *
                ), first_round AS (
                    INSERT INTO offer_rounds(offer_id,actor_id,round_no,action,amount_cents,occurred_at,expires_at)
                    SELECT id,buyer_id,1,'SUBMIT',50,created_at,expires_at FROM accepted RETURNING offer_id
                ), cancelled AS (
                    INSERT INTO trades(id,listing_id,offer_id,buyer_id,seller_id,end_actor_id,listing_version_no,
                        amount_cents,accepted_round,status,end_reason,created_at,reservation_due_at,reserved_at,ended_at)
                    SELECT gen_random_uuid(),a.listing_id,a.id,a.buyer_id,a.seller_id,a.buyer_id,1,50,1,
                           'CANCELLED','BUYER',a.created_at,a.created_at+interval '12 hours',
                           a.created_at+interval '1 hour',f.ended
                    FROM accepted a JOIN first_round r ON r.offer_id=a.id JOIN fixture f ON f.id=a.id
                    RETURNING id,buyer_id,ended_at
                )
                INSERT INTO cancellation_events SELECT id,buyer_id,'BUYER',ended_at FROM cancelled
                """, Timestamp.from(start), item, actor, owner);
        var buyers = List.of(actor, owner);
        assertThat(risks.flagged(buyers, start, now.minusNanos(1000))).isEmpty();
        assertThat(risks.flagged(buyers, start, now)).containsExactly(actor);
    }

    @Test
    void logicalExpiryNeverWritesOnRead() throws Exception {
        jdbc.update("""
                UPDATE listings SET published_at=now()-interval '2 days',expires_at=now()-interval '1 day'
                WHERE id=?
                """, item);
        var elapsed = read(buyer, detail());
        assertThat(elapsed.at("/summary/listingStatus").asText()).isEqualTo("OFFLINE");
        assertThat(actions(elapsed)).isEmpty();
        jdbc.update("UPDATE offers SET created_at=now()-interval '4 days',expires_at=now()-interval '1 day' WHERE id=?", offer);
        jdbc.update("""
                UPDATE offer_rounds r SET occurred_at=o.created_at,expires_at=o.expires_at
                FROM offers o WHERE o.id=r.offer_id AND o.id=?
                """, offer);
        var expired = read(buyer, detail());
        assertThat(expired.get("status").asText()).isEqualTo("EXPIRED");
        assertThat(expired.get("frozen").asBoolean()).isFalse();
        assertThat(actions(expired)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT status FROM offers WHERE id=?", String.class, offer))
                .isEqualTo("PENDING_SELLER");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id=?", Integer.class, offer)).isOne();
    }

    private String register() throws Exception {
        var peer = new AuthHttp(port, json);
        peer.register();
        return peer.expect(peer.login(), 200).get("accessToken").asText();
    }

    private UUID submit() throws Exception {
        var result = api.expect(send(buyer, item, "offers", """
                {"expectedContentVersion":1,"amountCents":50,"message":"Original"}
                """, fresh()), 201);
        return UUID.fromString(result.get("offerId").asText());
    }

    private void change(String token, String action, String body, int status) throws Exception {
        api.expect(api.send(HttpRequest.newBuilder(uri(detail() + "/" + action)).header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json").header("Idempotency-Key", fresh())
                .POST(HttpRequest.BodyPublishers.ofString(body))), status);
    }

    private String fresh() { return UUID.randomUUID().toString(); }
    private String listing() { return "listings/" + item + "/offers"; }
    private String detail() { return "offers/" + offer; }
    private URI uri(String path) { return URI.create("http://localhost:" + port + "/api/v1/" + path); }

    private List<String> actions(JsonNode node) {
        return node.required("allowedActions").valueStream().map(JsonNode::asText).toList();
    }

    private HttpResponse<String> get(String token, String path) throws Exception {
        var request = HttpRequest.newBuilder(uri(path)).GET().header("X-User-Id", owner.toString());
        if (token != null) request.header("Authorization", "Bearer " + token);
        return api.send(request);
    }

    private JsonNode read(String token, String path) throws Exception {
        var response = get(token, path);
        var data = api.expect(response, 200);
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
        return data;
    }
}
