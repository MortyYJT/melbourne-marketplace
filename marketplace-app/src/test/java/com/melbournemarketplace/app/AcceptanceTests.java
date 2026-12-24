package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AcceptanceTests extends ListingHttpSupport {
    private UUID listing;
    private UUID offer;
    private String buyer;
    private final String contact = fresh();

    @BeforeEach
    void arrange() throws Exception {
        listing = draft(valid().put("priceMode", "NEGOTIABLE"));
        api.expect(command(listing, "publish", 1, fresh()), 200);
        buyer = register();
        offer = submit(buyer);
        jdbc.update("UPDATE photos SET thumb_status='DELETED' WHERE owner_id=?", owner);
    }

    @Test
    void sellerChoosesOnlyUsableChannelsAndTheCurrentPrice() throws Exception {
        assertThat(actions(access, offer)).doesNotContain("accept");
        channel();
        assertThat(actions(access, offer)).contains("accept");
        assertThat(actions(buyer, offer)).doesNotContain("accept");
        var before = jdbc.queryForObject("SELECT expires_at FROM listings WHERE id=?", Timestamp.class, listing);
        var result = api.expect(accept(offer, request(), key), 201);
        assertThat(result.size()).isEqualTo(4);
        assertThat(result.get("status").asText()).isEqualTo("PENDING_CONFIRMATION");
        assertThat(result.get("version").asLong()).isOne();
        assertThat(api.expect(accept(offer, request(), key), 201)).isEqualTo(result);
        assertThat(actions(access, offer)).isEmpty();
        var trade = UUID.fromString(result.get("tradeId").asText());
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM trades t JOIN offers o ON o.id=t.offer_id JOIN listings l ON l.active_trade_id=t.id
                JOIN trade_status_history h ON h.trade_id=t.id JOIN trade_contact_grants g ON g.trade_id=t.id
                JOIN idempotency_keys k ON k.resource_id=t.id
                WHERE t.id=? AND t.status='PENDING_CONFIRMATION' AND o.status='ACCEPTED' AND o.version=2
                  AND t.accepted_round=1 AND t.amount_cents=55 AND t.listing_version_no=1
                  AND t.reservation_due_at=? AND t.reservation_due_at=t.created_at+interval '12 hours'
                  AND l.status='RESERVED' AND l.expires_at IS NULL AND l.expiry_generation=3 AND l.read_version=3
                  AND l.remaining_us=extract(epoch FROM (?::timestamptz-t.created_at))*1000000
                  AND h.actor_id=t.seller_id AND h.actor_type='SELLER' AND h.from_status IS NULL
                  AND h.trade_version=1 AND h.to_status=t.status AND h.occurred_at=t.created_at
                  AND g.owner_id=t.seller_id AND g.channel='WECHAT' AND g.granted_at=t.created_at
                  AND k.operation='accept' AND k.response_code=201 AND k.response_body=?::jsonb
                """, Integer.class, trade, Timestamp.from(Instant.parse(result.get("reservationDueAt").asText())),
                before, result.toString())).isOne();
        assertThat(jdbc.queryForList("SELECT event_type FROM outbox WHERE aggregate_id=?", String.class, trade))
                .containsExactlyInAnyOrder("ReservationCreated", "ReminderDue", "ReservationExpiryCheck");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM outbox e JOIN reminder_jobs j ON e.aggregate_id=j.subject_id
                WHERE j.subject_id=? AND j.status='PENDING' AND j.node='RESERVATION_LAST_2H'
                  AND j.due_at=j.valid_until-interval '2 hours' AND e.event_type='ReminderDue'
                  AND e.deliver_at=j.due_at AND (e.payload->>'dueAt')::timestamptz=j.due_at
                """, Integer.class, trade)).isOne();
        error(api.profile("DELETE", "/contacts/WECHAT", access, null, owner), 409, "LAST_CONTACT_REQUIRED", false);
    }

    @Test
    void noChannelOrWrongRoleOrStalePriceCannotSelect() throws Exception {
        error(accept(offer, request(), fresh()), 422, "VALIDATION_FAILED", false);
        channel();
        error(postOffer(buyer, offer, "accept", request(), fresh()), 403, "FORBIDDEN", false);
        error(postOffer(register(), offer, "accept", request(), fresh()), 404, "NOT_FOUND", false);
        error(accept(offer, request().put("amountCents", 1), fresh()), 400, "BAD_REQUEST", false);
        for (var field : List.of("expectedOfferVersion", "expectedRound", "expectedContentVersion")) {
            error(accept(offer, request().put(field, 2), fresh()), 409, "STALE_VERSION", false);
        }
        var duplicate = request();
        duplicate.putArray("contactChannels").add("WECHAT").add("WECHAT");
        error(accept(offer, duplicate, fresh()), 422, "VALIDATION_FAILED", false);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM trades WHERE listing_id=?", Integer.class, listing)).isZero();
    }

    @Test
    void onlyTheExactExpiredReservationCanRestoreTheSavedBalance(@Autowired ReservationExpiry expiry) throws Exception {
        channel();
        var selected = api.expect(accept(offer, request(), key), 201);
        var trade = UUID.fromString(selected.get("tradeId").asText());
        var due = Instant.parse(selected.get("reservationDueAt").asText());
        assertThat(ReservationExpiry.due(due.minusNanos(1000), due)).isFalse();
        assertThat(ReservationExpiry.due(due, due)).isTrue();
        assertThat(expiry.expireIfDue(listing, trade, 1, due, "early")).isFalse();
        var elapsed = elapse(trade);
        assertThat(expiry.expireIfDue(listing, trade, 1, due, "wrong-clock")).isFalse();
        assertThat(expiry.expireIfDue(listing, trade, 2, elapsed, "wrong-version")).isFalse();
        assertThat(expiry.expireIfDue(listing, trade, 1, elapsed, "due")).isTrue();
        assertThat(expiry.expireIfDue(listing, trade, 1, elapsed, "duplicate")).isFalse();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM listings l JOIN trades t ON t.listing_id=l.id
                JOIN trade_status_history h ON h.trade_id=t.id AND h.trade_version=t.version
                JOIN outbox e ON e.aggregate_id=t.id AND e.event_type='ReservationEnded'
                WHERE l.id=? AND t.id=? AND t.version=2 AND t.status='EXPIRED' AND t.ended_at=h.occurred_at
                  AND h.actor_type='SYSTEM' AND h.actor_id IS NULL AND h.from_status='PENDING_CONFIRMATION'
                  AND h.to_status='EXPIRED' AND l.status='AVAILABLE' AND l.active_trade_id IS NULL
                  AND l.remaining_us IS NULL AND l.expires_at=t.ended_at+interval '600.123456 seconds'
                  AND l.read_version=4 AND l.expiry_generation=4 AND e.occurred_at=t.ended_at
                  AND e.correlation_id='due' AND e.aggregate_version=2
                """, Integer.class, listing, trade)).isOne();
        assertThat(api.expect(accept(offer, request(), key), 201)).isEqualTo(selected);
    }

    @Test
    void replacementInheritsThePauseAndOldSignalsCannotReleaseIt(@Autowired ReservationExpiry expiry) throws Exception {
        channel();
        var other = submit(register());
        var first = api.expect(accept(offer, request(), key), 201);
        var old = UUID.fromString(first.get("tradeId").asText());
        error(accept(other, request(), fresh()), 409, "LISTING_OCCUPIED", false);
        assertThat(actions(access, other)).isEmpty();
        var due = elapse(old);
        assertThat(actions(access, other)).containsExactly("accept");
        var replacementKey = fresh();
        var result = api.expect(accept(other, request(), replacementKey), 201);
        assertThat(expiry.expireIfDue(listing, old, 1, due, "duplicate")).isFalse();
        assertThat(api.expect(accept(other, request(), replacementKey), 201)).isEqualTo(result);
        assertThat(api.expect(accept(offer, request(), key), 201)).isEqualTo(first);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM listings l JOIN trades b ON b.id=l.active_trade_id
                JOIN trades a ON a.listing_id=l.id WHERE a.id=? AND a.status='EXPIRED'
                  AND b.id=? AND b.status='PENDING_CONFIRMATION' AND b.created_at=a.ended_at
                  AND l.status='RESERVED' AND l.remaining_us=600123456 AND l.expires_at IS NULL
                  AND l.expiry_generation=4 AND l.read_version=4
                """, Integer.class, old, UUID.fromString(result.get("tradeId").asText()))).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reminder_jobs WHERE subject_id=?", Integer.class, listing))
                .isOne();
    }

    @Test
    void withdrawnReplacementCommitsReleaseAndReplaysTheConflict() throws Exception {
        channel();
        var peer = register();
        var other = submit(peer);
        var first = api.expect(accept(offer, request(), key), 201);
        var old = UUID.fromString(first.get("tradeId").asText());
        var seen = json.createObjectNode().put("expectedOfferVersion", 1).put("expectedRound", 1);
        api.expect(postOffer(peer, other, "withdraw", seen, fresh()), 200);
        elapse(old);
        var retry = fresh();
        for (int i = 0; i < 2; i++) {
            error(accept(other, request(), retry), 409, "STALE_VERSION", false);
        }
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM listings l JOIN trades a ON a.listing_id=l.id
                JOIN idempotency_keys k ON k.user_id=l.seller_id
                WHERE a.id=? AND a.status='EXPIRED' AND l.status='AVAILABLE'
                  AND l.expires_at=a.ended_at+interval '600.123456 seconds' AND l.active_trade_id IS NULL
                  AND k.request_key=? AND k.status='COMPLETED' AND k.response_code=409
                  AND k.response_body=jsonb_build_object('code','STALE_VERSION')
                """, Integer.class, old, retry)).isOne();
    }

    private Instant elapse(UUID trade) {
        jdbc.update("UPDATE listings SET remaining_us=600123456 WHERE id=?", listing);
        return jdbc.queryForObject("""
                UPDATE trades SET created_at=now()-interval '750 minutes',reservation_due_at=now()-interval '30 minutes'
                WHERE id=? RETURNING reservation_due_at
                """, Timestamp.class, trade).toInstant();
    }

    private String fresh() { return UUID.randomUUID().toString(); }

    private String register() throws Exception {
        var peer = new AuthHttp(port, json);
        peer.register();
        return peer.expect(peer.login(), 200).get("accessToken").asText();
    }

    private UUID submit(String token) throws Exception {
        var result = api.expect(send(token, listing, "offers",
                "{\"amountCents\":55,\"expectedContentVersion\":1}", fresh()), 201);
        return UUID.fromString(result.get("offerId").asText());
    }

    private void channel() throws Exception {
        assertThat(api.profile("PUT", "/contacts/WECHAT", access, Map.of("value", contact), owner).statusCode())
                .isEqualTo(204);
    }

    private ObjectNode request() {
        var body = json.createObjectNode().put("expectedOfferVersion", 1).put("expectedRound", 1)
                .put("expectedContentVersion", 1);
        body.putArray("contactChannels").add("WECHAT");
        return body;
    }

    private List<String> actions(String token, UUID id) throws Exception {
        var response = api.send(HttpRequest.newBuilder(uri(id)).header("Authorization", "Bearer " + token).GET());
        return api.expect(response, 200).required("allowedActions").valueStream().map(JsonNode::asText).toList();
    }

    private URI uri(UUID id) { return URI.create("http://localhost:" + port + "/api/v1/offers/" + id); }

    private HttpResponse<String> accept(UUID id, ObjectNode body, String requestKey) throws Exception {
        return postOffer(access, id, "accept", body, requestKey);
    }

    private HttpResponse<String> postOffer(String actor, UUID id, String path, ObjectNode body, String requestKey)
            throws Exception {
        var response = api.send(HttpRequest.newBuilder(URI.create(uri(id) + "/" + path))
                .header("Authorization", "Bearer " + actor).header("Idempotency-Key", requestKey)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString())));
        assertThat(response.body().contains(contact)).isFalse();
        return response;
    }
}
