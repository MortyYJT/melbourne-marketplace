package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.melbournemarketplace.trade.OfferNegotiations;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class OfferResponseTests extends ListingHttpSupport {
    private UUID item;
    private UUID offer;
    private UUID buyer;
    private String token;
    private Instant initialDeadline;

    @BeforeEach
    void submit() throws Exception {
        var peer = new AuthHttp(port, json);
        buyer = UUID.fromString(peer.register().required("userId").asText());
        token = peer.expect(peer.login(), 200).get("accessToken").asText();
        item = draft(valid().put("priceMode", "NEGOTIABLE"));
        api.expect(command(item, "publish", 1, fresh()), 200);
        var result = api.expect(send(token, item, "offers",
                "{\"amountCents\":50,\"expectedContentVersion\":1}", fresh()), 201);
        offer = UUID.fromString(result.get("offerId").asText());
        initialDeadline = Instant.parse(result.get("expiresAt").asText());
    }

    @Test
    void agreementUsesTheLatestCounterAndStillWaitsForSelection() throws Exception {
        var body = round(1, "COUNTER", 80);
        var counter = api.expect(respond(access, "rounds", body, key), 201);
        assertThat(counter.path("status").asText()).isEqualTo("PENDING_BUYER");
        assertThat(Instant.parse(counter.path("expiresAt").asText())).isAfter(initialDeadline);
        api.expect(respond(access, "rounds", round(2, "UPDATE", 75), fresh()), 201);
        error(respond(token, "rounds", round(3, "AGREE", 80), fresh()), 422, "VALIDATION_FAILED", false);
        var agreed = api.expect(respond(token, "rounds", round(3, "AGREE", 75), fresh()), 201);
        assertThat(agreed.path("status").asText()).isEqualTo("PENDING_SELLER");
        assertThat(agreed.path("version").asLong()).isEqualTo(4);
        assertThat(agreed.path("currentRound").asInt()).isEqualTo(4);
        assertThat(api.expect(respond(access, "rounds", body, key), 201)).isEqualTo(counter);
        error(respond(access, "rounds", round(1, "COUNTER", 81), key), 409, "IDEMPOTENCY_KEY_REUSED", false);
        assertThat(jdbc.queryForList("""
                SELECT r.action FROM offer_rounds r JOIN outbox e ON e.aggregate_id=r.offer_id
                  AND e.aggregate_version=r.round_no AND e.payload->>'action'=r.action
                JOIN offers o ON o.id=r.offer_id JOIN listings l ON l.id=o.listing_id
                WHERE r.offer_id=? AND r.expires_at=r.occurred_at+interval '72 hours'
                  AND e.occurred_at=r.occurred_at AND e.payload->>'message' IS NULL
                  AND (e.payload->>'recipientId')::uuid=CASE WHEN r.actor_id=o.buyer_id THEN o.seller_id ELSE o.buyer_id END
                  AND l.status='AVAILABLE' AND l.active_trade_id IS NULL
                  AND NOT EXISTS(SELECT FROM trades WHERE listing_id=l.id)
                ORDER BY r.round_no
                """, String.class, offer)).containsExactly("SUBMIT", "COUNTER", "UPDATE", "AGREE");
    }

    @Test
    void onlyTheResponderCanRejectAndOnlyTheBuyerCanWithdraw() throws Exception {
        error(respond(access, "withdraw", expected(1, 1), fresh()), 403, "FORBIDDEN", false);
        error(respond(token, "reject", expected(1, 1), fresh()), 409, "NOT_YOUR_TURN", false);
        error(respond(token, "rounds", round(1, "COUNTER", 75), fresh()), 409, "NOT_YOUR_TURN", false);
        api.expect(respond(access, "rounds", round(1, "COUNTER", 75), fresh()), 201);
        error(respond(access, "reject", expected(2, 2), fresh()), 409, "NOT_YOUR_TURN", false);
        error(respond(access, "rounds", round(2, "AGREE", 75), fresh()), 403, "FORBIDDEN", false);
        var rejected = api.expect(respond(token, "reject", expected(2, 2), fresh()), 200);
        assertThat(rejected.get("status").asText()).isEqualTo("REJECTED");
        error(respond(token, "withdraw", expected(3, 2), fresh()), 409, "OFFER_ENDED", false);
    }

    @Test
    void withdrawalAndRejectionAdvanceOnlyTheVersionAndCanReplay() throws Exception {
        var response = api.expect(respond(token, "withdraw", expected(1, 1), key), 200);
        assertThat(response.path("status").asText()).isEqualTo("WITHDRAWN");
        assertThat(response.path("version").asLong()).isEqualTo(2);
        assertThat(response.path("currentRound").asInt()).isOne();
        assertThat(Instant.parse(response.path("expiresAt").asText())).isEqualTo(initialDeadline);
        var old = offer;
        var again = api.expect(send(token, item, "offers",
                "{\"amountCents\":50,\"expectedContentVersion\":1}", fresh()), 201);
        offer = UUID.fromString(again.get("offerId").asText());
        assertThat(offer).isNotEqualTo(old);
        var rejected = api.expect(respond(access, "reject", expected(1, 1), key), 200);
        assertThat(rejected.get("status").asText()).isEqualTo("REJECTED");
        assertThat(api.expect(respond(access, "reject", expected(1, 1), key), 200)).isEqualTo(rejected);
        offer = old;
        assertThat(api.expect(respond(token, "withdraw", expected(1, 1), key), 200)).isEqualTo(response);
        assertThat(jdbc.queryForList("""
                SELECT (payload->>'recipientId')::uuid FROM outbox WHERE event_type='OfferEnded'
                 AND aggregate_id IN (?,?) AND aggregate_version=2 AND payload->>'round'='1'
                """, UUID.class, old, UUID.fromString(again.get("offerId").asText())))
                .containsExactlyInAnyOrder(owner, buyer);
    }

    @Test
    void strictInputsAndStaleCommandsLeaveHistoryUntouched() throws Exception {
        var body = round(1, "UPDATE", 60);
        error(respond(token, "rounds", body), 400, "BAD_REQUEST", false);
        error(respond(token, "rounds", body, key, key), 400, "BAD_REQUEST", false);
        for (var invalid : List.of(expected(1, 1), body.replace("60", "60.0"), body.replace("60", "null"),
                body.replace("}", ",\"buyerId\":1}"), body.replace("}", ",\"message\":null}"))) {
            error(respond(token, "rounds", invalid, key), 400, "BAD_REQUEST", false);
        }
        error(respond(token, "withdraw", body, key), 400, "BAD_REQUEST", false);
        for (var invalid : List.of(round(1, "UPDATE", 0), round(1, "UPDATE", -1),
                body.replace("}", ",\"message\":\"" + "📦".repeat(201) + "\"}"))) {
            error(respond(token, "rounds", invalid, fresh()), 422, "VALIDATION_FAILED", false);
        }
        for (var stale : List.of(expected(1, 2), expected(2, 1))) {
            error(respond(token, "withdraw", stale, fresh()), 409, "STALE_VERSION", false);
        }
        var stranger = new AuthHttp(port, json);
        stranger.register();
        var other = stranger.expect(stranger.login(), 200).get("accessToken").asText();
        error(respond(other, "rounds", body, key), 404, "NOT_FOUND", false);
        api.expect(respond(token, "rounds", body.replace("}", ",\"message\":\"" + "📦".repeat(200) + "\"}"), key), 201);
        assertThat(jdbc.queryForList("SELECT amount_cents FROM offer_rounds WHERE offer_id=? ORDER BY round_no",
                Long.class, offer)).containsExactly(50L, 60L);
    }

    @Test
    void aLateCommandCommitsExpiryAndBothNotificationsOnlyOnce() throws Exception {
        backdate();
        for (int i = 0; i < 2; i++) {
            error(respond(token, "withdraw", expected(1, 1), key), 409, "DEADLINE_PASSED", false);
        }
        assertThat(jdbc.queryForList("""
                SELECT (payload->>'recipientId')::uuid FROM outbox e JOIN offers o ON o.id=e.aggregate_id
                WHERE o.id=? AND o.status='EXPIRED' AND e.aggregate_version=o.version AND o.version=2
                  AND e.event_type='OfferEnded' AND e.payload->>'action'='EXPIRED'
                """, UUID.class, offer)).containsExactlyInAnyOrder(buyer, owner);
    }

    @Test
    void expiryIncludesTheExactDeadline(@Autowired OfferExpiry expiry) {
        var state = new OfferNegotiations.State(offer, buyer, owner, 1, "PENDING_SELLER", 1, 1, initialDeadline);
        assertThat(state.due(initialDeadline.minusNanos(1))).isFalse();
        assertThat(state.due(initialDeadline)).isTrue();
        backdate();
        var deadline = jdbc.queryForObject("SELECT expires_at FROM offers WHERE id=?",
                java.sql.Timestamp.class, offer).toInstant();
        assertThat(expiry.expireIfDue(offer, 1, deadline, "on-time")).isTrue();
        assertThat(expiry.expireIfDue(offer, 1, deadline, "retry")).isFalse();
    }

    @Test
    void oldRoundWrongDeadlineAndDuplicateScansCannotEndTheCurrentRound(
            @Autowired OfferExpiry expiry) throws Exception {
        assertThat(expiry.expireIfDue(offer, 1, initialDeadline, "early")).isFalse();
        api.expect(respond(access, "rounds", round(1, "COUNTER", 90), fresh()), 201);
        backdate();
        var deadline = jdbc.queryForObject("SELECT expires_at FROM offers WHERE id=?",
                java.sql.Timestamp.class, offer).toInstant();
        assertThat(expiry.expireIfDue(offer, 1, initialDeadline, "late")).isFalse();
        assertThat(expiry.expireIfDue(offer, 1, deadline, "round")).isFalse();
        assertThat(expiry.expireIfDue(offer, 2, deadline.plusNanos(1), "clock")).isFalse();
        assertThat(expiry.expireIfDue(offer, 2, deadline, "due")).isTrue();
        assertThat(expiry.expireIfDue(offer, 2, deadline, "duplicate")).isFalse();
        assertThat(jdbc.queryForList("""
                SELECT (payload->>'recipientId')::uuid FROM outbox WHERE aggregate_id=? AND event_type='OfferEnded'
                AND correlation_id='due' AND aggregate_version=3 AND payload->>'round'='2'
                """, UUID.class, offer)).containsExactlyInAnyOrder(buyer, owner);
    }

    private void backdate() {
        jdbc.update("""
                UPDATE offers SET created_at=now()-interval '4 days',expires_at=now()-interval '1 day' WHERE id=?
                """, offer);
        jdbc.update("""
                UPDATE offer_rounds r SET occurred_at=o.created_at,expires_at=o.expires_at
                FROM offers o WHERE r.offer_id=o.id AND o.id=? AND r.round_no=o.current_round
                """, offer);
    }

    private String expected(int version, int number) {
        return json.createObjectNode().put("expectedOfferVersion", version).put("expectedRound", number).toString();
    }

    private String round(int number, String action, long amount) {
        return json.createObjectNode().put("expectedOfferVersion", number).put("expectedRound", number)
                .put("action", action).put("amountCents", amount).toString();
    }

    private String fresh() {
        return UUID.randomUUID().toString();
    }

    private HttpResponse<String> respond(String actor, String path, String body, String... keys) throws Exception {
        var uri = URI.create("http://localhost:" + port + "/api/v1/offers/" + offer + "/" + path);
        var request = HttpRequest.newBuilder(uri).header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + actor).POST(HttpRequest.BodyPublishers.ofString(body));
        for (var header : keys) request.header("Idempotency-Key", header);
        return api.send(request);
    }
}
