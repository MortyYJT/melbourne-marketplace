package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ReservationEndTests extends ReservationHttpSupport {
    private ObjectNode version(int n) {
        return json.createObjectNode().put("expectedTradeVersion", n);
    }

    private HttpResponse<String> end(String actor, String command, ObjectNode body, String requestKey) throws Exception {
        return call(actor, "trades/" + trade + "/" + command, body, requestKey);
    }

    private JsonNode risk(String actor) throws Exception {
        var response = api.profile("GET", "/risk", actor, null, owner);
        assertThat(response.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
        return api.expect(response, 200);
    }

    @Test
    void frequencyDetailsAreOnlyForTheAccountOwner() throws Exception {
        assertThat(api.profile("GET", "/risk", null, null, owner).statusCode()).isEqualTo(401);
        assertThat(risk(access).get("active").asBoolean()).isFalse();
        assertThat(risk(buyer).get("count30Days").asLong()).isZero();
    }

    @Test
    void buyerDeclineResumesAtTheExactBalanceWithoutChargingEitherParty() throws Exception {
        jdbc.update("UPDATE listings SET remaining_us=600123456 WHERE id=?", listing);
        var result = api.expect(end(buyer, "decline", version(1), key), 200);
        assertThat(result.required("status").asText()).isEqualTo("CANCELLED");
        assertThat(result.required("version").asLong()).isEqualTo(2);
        assertThat(result.required("reservationDueAt")).isEqualTo(pending.get("reservationDueAt"));
        assertThat(api.expect(end(buyer, "decline", version(1), key), 200)).isEqualTo(result);
        error(end(buyer, "decline", version(2), key), 409, "IDEMPOTENCY_KEY_REUSED", false);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM trades t JOIN listings l ON l.id=t.listing_id
                JOIN trade_status_history h ON h.trade_id=t.id AND h.trade_version=t.version
                JOIN outbox e ON e.aggregate_id=t.id AND e.event_type='ReservationEnded'
                WHERE t.id=? AND t.status='CANCELLED' AND t.end_actor_id=t.buyer_id
                  AND t.end_reason='BUYER_DECLINED' AND h.action='DECLINE' AND h.actor_id=t.buyer_id
                  AND h.occurred_at=t.ended_at AND e.occurred_at=t.ended_at AND e.payload->>'reason'=t.end_reason
                  AND l.status='AVAILABLE' AND l.active_trade_id IS NULL AND l.remaining_us IS NULL
                  AND l.expires_at=t.ended_at+interval '600.123456 seconds'
                  AND NOT EXISTS (SELECT FROM cancellation_events WHERE trade_id=t.id)
                """, Integer.class, trade)).isOne();
        for (var actor : List.of(access, buyer)) {
            var summary = risk(actor);
            assertThat(summary.get("count30Days").asLong()).isZero();
            assertThat(summary.has("nextExpiryAt")).isFalse();
        }
    }

    @Test
    void activeCancellationIsPrivateAndOnlyCountsTheInitiator() throws Exception {
        var reason = fresh();
        var request = version(2).put("reason", reason);
        api.expect(confirm(buyer, request("PHONE"), fresh()), 200);
        var result = api.expect(end(buyer, "cancel", request, key), 200);
        assertThat(result.toString().contains(reason)).isFalse();
        assertThat(result.required("version").asLong()).isEqualTo(3);
        assertThat(api.expect(end(buyer, "cancel", request, key), 200)).isEqualTo(result);
        error(end(buyer, "cancel", request.put("reason", fresh()), key), 409, "IDEMPOTENCY_KEY_REUSED", false);
        var now = Instant.parse(result.get("endedAt").asText());
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM cancellation_events c JOIN trades t ON t.id=c.trade_id
                JOIN trade_status_history h ON h.trade_id=t.id AND h.trade_version=3
                JOIN outbox e ON e.aggregate_id=t.id AND e.event_type='ReservationEnded'
                JOIN idempotency_keys k ON k.resource_id=t.id AND k.operation='cancel'
                WHERE t.id=? AND t.status='CANCELLED' AND t.end_actor_id=t.buyer_id AND t.ended_at=?
                  AND t.ended_at=c.occurred_at AND c.actor_id=t.buyer_id AND c.actor_role='BUYER'
                  AND h.action='CANCEL' AND h.reason=? AND h.actor_id=c.actor_id AND h.occurred_at=t.ended_at
                  AND k.response_body=?::jsonb AND e.payload->>'reason'='BUYER_CANCELLED'
                  AND NOT EXISTS (SELECT FROM reminder_jobs WHERE subject_id=t.id AND status<>'SKIPPED')
                """, Integer.class, trade, Timestamp.from(now), reason, result.toString())).isOne();
        var summary = risk(buyer);
        assertThat(summary.get("count30Days").asLong()).isOne();
        assertThat(summary.get("threshold").asInt()).isEqualTo(6);
        assertThat(Instant.parse(summary.get("nextExpiryAt").asText())).isEqualTo(now.plus(Duration.ofDays(30)));
        assertThat(risk(access).get("count30Days").asLong()).isZero();
        var uri = URI.create("http://localhost:" + port + "/api/v1/trades/" + trade + "/contacts");
        error(api.send(HttpRequest.newBuilder(uri).header("Authorization", "Bearer " + access)), 404, "NOT_FOUND", false);
    }

    @Test
    void timingAndRoleDenialsCannotTurnIntoVoluntaryCancellations() throws Exception {
        var body = version(1).put("reason", fresh());
        var denied = fresh();
        error(end(buyer, "cancel", body, denied), 403, "FORBIDDEN", false);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM idempotency_keys WHERE operation='cancel' AND request_key=?
                  AND status='COMPLETED' AND response_code=403 AND response_body=jsonb_build_object('code','FORBIDDEN')
                """, Integer.class, denied)).isOne();
        error(end(access, "decline", version(1), fresh()), 403, "FORBIDDEN", false);
        error(end(register(), "cancel", body, fresh()), 404, "NOT_FOUND", false);
        error(end(access, "cancel", version(1), fresh()), 400, "BAD_REQUEST", false);
        for (var blank : List.of("", " ", "\u00a0\u2007\u202f")) {
            error(end(access, "cancel", version(1).put("reason", blank), fresh()), 422, "VALIDATION_FAILED", false);
        }
        jdbc.update("""
                UPDATE trades SET created_at=now()-interval '13 hours',reservation_due_at=now()-interval '1 hour'
                WHERE id=?
                """, trade);
        error(end(access, "cancel", body, key), 409, "DEADLINE_PASSED", false);
        error(end(access, "cancel", body, key), 409, "DEADLINE_PASSED", false);
        assertThat(jdbc.queryForObject("SELECT status FROM trades WHERE id=?", String.class, trade)).isEqualTo("EXPIRED");
        assertThat(risk(access).get("count30Days").asLong()).isZero();
    }

    @Test
    void sellerFlagClearsOnTheLiveWindowEvenBeforePeriodRepair(@Autowired RiskPeriods periods) throws Exception {
        for (int i = 0; i < 6; i++) {
            if (i > 0) arrange();
            api.expect(end(access, "cancel", version(1).put("reason", fresh()), fresh()), 200);
            var summary = risk(access);
            assertThat(summary.get("count30Days").asInt()).isEqualTo(i + 1);
            assertThat(summary.get("active").asBoolean()).isEqualTo(i == 5);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM risk_flag_periods WHERE user_id=?", Integer.class, owner)).isOne();
        jdbc.update("""
                UPDATE cancellation_events SET occurred_at=now()-interval '30 days'
                WHERE trade_id=(SELECT trade_id FROM cancellation_events WHERE actor_id=? ORDER BY occurred_at LIMIT 1)
                """, owner);
        var live = risk(access);
        assertThat(live.get("count30Days").asInt()).isEqualTo(5);
        assertThat(live.get("active").asBoolean()).isFalse();
        assertThat(periods.reconcile(owner, "first")).isTrue();
        assertThat(periods.reconcile(owner, "repeat")).isFalse();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM risk_flag_periods p JOIN outbox e ON e.aggregate_id=p.user_id
                WHERE p.user_id=? AND e.event_type='RiskFlagEnded' AND e.occurred_at=p.ended_at
                  AND e.payload->>'periodId'=p.id::text AND e.payload->>'action'='END'
                  AND p.ended_at=(SELECT min(occurred_at) FROM cancellation_events WHERE actor_id=p.user_id)
                    +interval '30 days'
                """, Integer.class, owner)).isOne();
    }
}
