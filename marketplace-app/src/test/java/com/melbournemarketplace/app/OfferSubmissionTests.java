package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class OfferSubmissionTests extends ListingHttpSupport {
    private static final String FIXED = "{\"amountCents\":100,\"expectedContentVersion\":1}";
    private String token;
    private UUID buyer;

    @BeforeEach
    void buyer() throws Exception {
        var peer = new AuthHttp(port, json);
        buyer = UUID.fromString(peer.register().required("userId").asText());
        token = peer.expect(peer.login(), 200).get("accessToken").asText();
    }

    @Test
    void firstRoundAndSellerEventShareTheReceiptTransactionAndDatabaseInstant() throws Exception {
        var id = publish("FIXED", 100);
        var text = " " + "📦".repeat(198) + " ";
        var body = request(100, text);
        var result = submit(id, body, key);
        var offer = UUID.fromString(result.required("offerId").asText());
        assertThat(result.size()).isEqualTo(5);
        assertThat(result.required("status").asText()).isEqualTo("PENDING_SELLER");
        assertThat(result.required("version").longValue()).isOne();
        assertThat(result.required("currentRound").intValue()).isOne();
        var expires = Instant.parse(result.required("expiresAt").asText());
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM offers o JOIN offer_rounds r ON r.offer_id=o.id
                JOIN outbox e ON e.aggregate_id=o.id JOIN idempotency_keys k ON k.resource_id=o.id
                JOIN listings l ON l.id=o.listing_id
                WHERE o.id=? AND o.listing_id=? AND o.buyer_id=? AND o.seller_id=?
                  AND o.listing_version_no=l.content_version AND l.status='AVAILABLE' AND l.read_version=2
                  AND l.active_trade_id IS NULL AND o.status='PENDING_SELLER' AND o.version=1 AND o.current_round=1
                  AND o.created_at=o.updated_at AND o.expires_at-o.created_at=interval '72 hours'
                  AND r.actor_id=o.buyer_id AND r.action='SUBMIT' AND r.round_no=1 AND r.amount_cents=100
                  AND r.message=? AND r.expires_at=o.expires_at AND r.occurred_at=o.created_at
                  AND o.expires_at=? AND e.event_type='OfferSubmitted' AND e.aggregate_type='OFFER'
                  AND e.aggregate_version=1 AND e.status='PENDING' AND e.occurred_at=o.created_at
                  AND e.correlation_id='auth-test' AND e.payload=jsonb_build_object('offerId',o.id,
                      'recipientId',o.seller_id,'round',1,'action','SUBMIT')
                  AND k.user_id=o.buyer_id AND k.operation='submitOffer' AND k.request_key=?
                  AND k.status='COMPLETED' AND k.response_code=201 AND k.response_body=?::jsonb
                  AND NOT EXISTS (SELECT FROM trades WHERE listing_id=l.id)
                """, Integer.class, offer, id, buyer, owner, text, java.sql.Timestamp.from(expires), key,
                result.toString())).isOne();
        var reordered = json.createObjectNode().put("message", text).put("amountCents", 100)
                .put("expectedContentVersion", 1);
        assertThat(submit(id, reordered.toString(), key)).isEqualTo(result);
        error(send(token, id, "offers", FIXED, key), 409, "IDEMPOTENCY_KEY_REUSED", false);
        error(send(token, id, "offers", body, fresh()), 409, "ACTIVE_OFFER_EXISTS", false);
        api.expect(command(id, "unpublish", 2, fresh()), 200);
        assertThat(submit(id, body, key)).isEqualTo(result);
    }

    @Test
    void fixedFreeAndNegotiableAmountsMustRespectTheirOwnRules() throws Exception {
        var fixed = publish("FIXED", 100);
        var free = publish("FREE", 0);
        var negotiable = publish("NEGOTIABLE", 100);
        for (long wrong : new long[]{0, 99, 101}) invalid(fixed, request(wrong, "a"));
        invalid(free, request(1, "a"));
        invalid(negotiable, request(0, "a"));
        invalid(negotiable, request(9007199254740992L, "a"));
        invalid(negotiable, request(-1, "a"));
        submit(fixed, FIXED, key);
        submit(free, request(0, " "), fresh());
        submit(negotiable, request(9007199254740991L, "📦"), fresh());
        error(send(token, free, "offers", request(0, " "), key), 409, "IDEMPOTENCY_KEY_REUSED", false);
    }

    @Test
    void strictInputIdentityAndVisibilityBeforeBusinessEffects() throws Exception {
        var id = draft(valid());
        error(send(token, id, "offers", FIXED, fresh()), 404, "NOT_FOUND", false);
        api.expect(command(id, "publish", 1, fresh()), 200);
        api.expect(send(null, id, "offers", FIXED, key), 401);
        error(send(access, id, "offers", FIXED, key), 403, "FORBIDDEN", false);
        error(send(token, id, "offers", FIXED), 400, "BAD_REQUEST", false);
        error(send(token, id, "offers", FIXED, key, key), 400, "BAD_REQUEST", false);
        for (var body : List.of("{}", "[]", FIXED.replace("100", "100.0"), FIXED.replace("100", "\"100\""),
                FIXED.replace("100", "1e2"), FIXED.replace("100", "null"), FIXED + "{}",
                FIXED.replace("}", ",\"message\":null}"), FIXED.replace("}", ",\"buyerId\":1}"),
                FIXED.replace("}", ",\"amountCents\":1}"))) {
            error(send(token, id, "offers", body, fresh()), 400, "BAD_REQUEST", false);
        }
        for (var text : List.of("", "m".repeat(201), "📦".repeat(201), "\0")) invalid(id, request(100, text));
        invalid(id, FIXED.replace("}", ",\"message\":\"\\ud800\"}"));
        error(send(token, id, "offers", FIXED.replace(":1}", ":2}"), fresh()), 409, "STALE_VERSION", false);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM offers WHERE listing_id=?", Integer.class, id)).isZero();
        submit(id, request(100, "m".repeat(200)), key);
    }

    @Test
    void elapsedOfferIsEndedForBothRecipientsWithoutRewritingTheOldRound() throws Exception {
        var id = publish("NEGOTIABLE", 100);
        var first = submit(id, FIXED, key);
        var old = UUID.fromString(first.get("offerId").asText());
        jdbc.update("""
                UPDATE offers SET created_at=now()-interval '4 days',expires_at=now()-interval '1 day' WHERE id=?
                """, old);
        jdbc.update("""
                UPDATE offer_rounds r SET occurred_at=o.created_at,expires_at=o.expires_at
                FROM offers o WHERE o.id=r.offer_id AND o.id=?
                """, old);
        var snapshot = jdbc.queryForMap("SELECT * FROM offer_rounds WHERE offer_id=?", old);
        var next = submit(id, request(101, "new"), fresh());
        assertThat(next.get("offerId")).isNotEqualTo(first.get("offerId"));
        assertThat(jdbc.queryForMap("SELECT * FROM offer_rounds WHERE offer_id=?", old)).isEqualTo(snapshot);
        assertThat(jdbc.queryForList("""
                SELECT (e.payload->>'recipientId')::uuid FROM offers o JOIN outbox e ON e.aggregate_id=o.id
                WHERE o.id=? AND o.status='EXPIRED' AND o.version=2 AND e.event_type='OfferEnded'
                  AND e.aggregate_version=o.version AND e.payload->>'action'='EXPIRED'
                  AND e.payload->>'reason'='OFFER_EXPIRED' AND e.occurred_at=o.updated_at
                """, UUID.class, old)).containsExactlyInAnyOrder(owner, buyer);
        assertThat(submit(id, FIXED, key)).isEqualTo(first);
    }

    private UUID publish(String mode, long price) throws Exception {
        var id = draft(valid().put("priceMode", mode).put("priceCents", price));
        api.expect(command(id, "publish", 1, fresh()), 200);
        return id;
    }

    private String fresh() {
        return UUID.randomUUID().toString();
    }

    private String request(long amount, String message) {
        return json.createObjectNode().put("expectedContentVersion", 1).put("amountCents", amount)
                .put("message", message).toString();
    }

    private JsonNode submit(UUID id, String body, String requestKey) throws Exception {
        return api.expect(send(token, id, "offers", body, requestKey), 201);
    }

    private void invalid(UUID id, String body) throws Exception {
        error(send(token, id, "offers", body, fresh()), 422, "VALIDATION_FAILED", false);
    }
}
