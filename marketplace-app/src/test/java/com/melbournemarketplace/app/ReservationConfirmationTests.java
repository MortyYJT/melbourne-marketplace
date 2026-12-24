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
class ReservationConfirmationTests extends ListingHttpSupport {
    private UUID listing;
    private UUID trade;
    private String buyer;
    private JsonNode pending;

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

    @Test
    void confirmationKeepsThePauseAndReplacesOnlyThePendingReminder(@Autowired ReservationExpiry expiry) throws Exception {
        var stock = jdbc.queryForMap("SELECT * FROM listings WHERE id=?", listing);
        var due = Instant.parse(pending.get("reservationDueAt").asText());
        jdbc.update("""
                UPDATE reminder_jobs SET status='PROCESSING',lease_owner=gen_random_uuid(),lease_until=now()+interval '1 minute'
                WHERE subject_id=?
                """, trade);
        var result = api.expect(confirm(buyer, request("PHONE"), key), 200);
        assertThat(result.size()).isEqualTo(5);
        assertThat(result.get("tradeId")).isEqualTo(pending.get("tradeId"));
        assertThat(result.get("reservationDueAt")).isEqualTo(pending.get("reservationDueAt"));
        assertThat(result.get("version").asLong()).isEqualTo(2);
        assertThat(result.get("status").asText()).isEqualTo("RESERVED");
        var now = Instant.parse(result.get("reservedAt").asText());
        assertThat(now).isBefore(due);
        assertThat(expiry.expireIfDue(listing, trade, 1, due, "old")).isFalse();
        assertThat(api.expect(confirm(buyer, request("PHONE"), key), 200)).isEqualTo(result);
        error(confirm(buyer, request("PHONE"), fresh()), 409, "STALE_VERSION", false);
        error(confirm(buyer, request("EMAIL"), key), 409, "IDEMPOTENCY_KEY_REUSED", false);
        assertThat(jdbc.queryForMap("SELECT * FROM listings WHERE id=?", listing)).isEqualTo(stock);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM trades t JOIN trade_contact_grants g ON g.trade_id=t.id AND g.owner_id=t.buyer_id
                JOIN trade_status_history h ON h.trade_id=t.id AND h.trade_version=t.version
                JOIN outbox e ON e.aggregate_id=t.id AND e.event_type='ReservationConfirmed'
                JOIN idempotency_keys k ON k.resource_id=t.id AND k.operation='confirmReservation' AND k.response_code=200
                WHERE t.id=? AND t.version=2 AND t.status='RESERVED' AND t.reserved_at=? AND t.reservation_due_at=?
                  AND t.updated_at=t.reserved_at AND g.granted_at=t.reserved_at AND g.channel='PHONE'
                  AND h.from_status='PENDING_CONFIRMATION' AND h.to_status=t.status AND h.actor_id=t.buyer_id
                  AND h.occurred_at=t.reserved_at AND e.occurred_at=t.reserved_at AND e.aggregate_version=t.version
                  AND k.response_body=?::jsonb
                """, Integer.class, trade, Timestamp.from(now), Timestamp.from(due), result.toString())).isOne();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM reminder_jobs WHERE subject_id=? AND status='SKIPPED'
                  AND lease_owner IS NULL AND lease_until IS NULL AND next_attempt_at IS NULL
                """, Integer.class, trade)).isOne();
        assertThat(jdbc.queryForList("""
                SELECT j.node FROM reminder_jobs j JOIN outbox e ON e.aggregate_id=j.subject_id
                WHERE j.subject_id=? AND j.generation=2 AND j.status='PENDING' AND j.valid_until IS NULL
                  AND j.created_at=? AND j.due_at=j.created_at+
                    CASE j.node WHEN 'RESERVED_DAY_3' THEN interval '3 days' ELSE interval '7 days' END
                  AND e.event_type='ReminderDue' AND e.aggregate_version=2 AND e.deliver_at=j.due_at
                  AND e.payload->>'node'=j.node AND NOT jsonb_exists(e.payload,'validUntil')
                """, String.class, trade, Timestamp.from(now))).containsExactlyInAnyOrder("RESERVED_DAY_3", "RESERVED_DAY_7");
        error(api.profile("DELETE", "/contacts/PHONE", buyer, null, owner), 409, "LAST_CONTACT_REQUIRED", false);
        error(api.profile("DELETE", "/contacts/WECHAT", access, null, owner), 409, "LAST_CONTACT_REQUIRED", false);
    }

    @Test
    void onlyTheBuyerCanGrantTheirOwnUsableTypesOnTheCurrentVersion() throws Exception {
        var phone = request("PHONE");
        error(confirm(access, phone, fresh()), 403, "FORBIDDEN", false);
        error(confirm(register(), phone, fresh()), 404, "NOT_FOUND", false);
        assertThat(confirm(null, phone, fresh()).statusCode()).isEqualTo(401);
        for (var invalid : List.of("", "a".repeat(129))) {
            error(confirm(buyer, phone, invalid), 400, "BAD_REQUEST", false);
        }
        error(confirm(buyer, request("PHONE").put("expectedTradeVersion", 0), fresh()), 422, "VALIDATION_FAILED", false);
        error(confirm(buyer, request("PHONE").put("expectedTradeVersion", 1.5), fresh()), 400, "BAD_REQUEST", false);
        for (var extra : List.of("amountCents", "contactValue", "buyerId", "round", "reservationDueAt")) {
            error(confirm(buyer, phone.deepCopy().put(extra, fresh()), fresh()), 400, "BAD_REQUEST", false);
        }
        for (var bad : List.of(request(), request("PHONE", "PHONE"), request("WECHAT"), request(" "))) {
            error(confirm(buyer, bad, fresh()), 422, "VALIDATION_FAILED", false);
        }
        error(confirm(buyer, phone.put("expectedTradeVersion", 2), fresh()), 409, "STALE_VERSION", false);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM trade_contact_grants WHERE trade_id=?", Integer.class, trade)).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM trade_status_history WHERE trade_id=?", Integer.class, trade)).isOne();
    }

    @Test
    void inconsistentAcceptedAmountCannotCreateGrantsOrFinishTheReceipt() throws Exception {
        jdbc.update("UPDATE trades SET amount_cents=99 WHERE id=?", trade);
        error(confirm(buyer, request("PHONE"), key), 503, "DEPENDENCY_UNAVAILABLE", true);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM trade_contact_grants WHERE trade_id=?", Integer.class, trade)).isOne();
        jdbc.update("UPDATE trades SET amount_cents=100 WHERE id=?", trade);
        api.expect(confirm(buyer, request("PHONE"), key), 200);
    }

    @Test
    void lateConfirmationCommitsOneExpiryAndTheConflict(@Autowired ReservationExpiry expiry) throws Exception {
        var due = jdbc.queryForObject("""
                UPDATE trades SET created_at=now()-interval '13 hours',reservation_due_at=now()-interval '1 hour'
                WHERE id=? RETURNING reservation_due_at
                """, Timestamp.class, trade).toInstant();
        for (int i = 0; i < 2; i++) error(confirm(buyer, request("PHONE"), key), 409, "DEADLINE_PASSED", false);
        assertThat(expiry.expireIfDue(listing, trade, 1, due, "duplicate")).isFalse();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM trades t JOIN listings l ON l.id=t.listing_id
                JOIN idempotency_keys k ON k.resource_id=t.id AND k.operation='confirmReservation'
                JOIN outbox e ON e.aggregate_id=t.id AND e.event_type='ReservationEnded'
                WHERE t.id=? AND t.status='EXPIRED' AND t.version=2 AND t.reserved_at IS NULL
                  AND l.status='AVAILABLE' AND l.active_trade_id IS NULL AND k.response_code=409
                  AND NOT EXISTS (SELECT FROM trade_contact_grants WHERE trade_id=t.id AND owner_id=t.buyer_id)
                """, Integer.class, trade)).isOne();
    }

    private String fresh() { return UUID.randomUUID().toString(); }

    private String register() throws Exception {
        var peer = new AuthHttp(port, json);
        peer.register();
        return peer.expect(peer.login(), 200).get("accessToken").asText();
    }

    private void channel(String actor, String type) throws Exception {
        assertThat(api.profile("PUT", "/contacts/" + type, actor, Map.of("value", fresh()), owner).statusCode())
                .isEqualTo(204);
    }

    private ObjectNode request(String... channels) {
        var body = json.createObjectNode().put("expectedTradeVersion", 1);
        body.set("contactChannels", json.valueToTree(channels));
        return body;
    }

    private HttpResponse<String> confirm(String actor, ObjectNode body, String requestKey) throws Exception {
        return call(actor, "trades/" + trade + "/confirm-reservation", body, requestKey);
    }

    private HttpResponse<String> call(String actor, String path, ObjectNode body, String requestKey) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/" + path))
                .header("Idempotency-Key", requestKey).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
        if (actor != null) request.header("Authorization", "Bearer " + actor);
        return api.send(request);
    }
}
