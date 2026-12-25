package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.melbournemarketplace.trade.Completions;
import com.melbournemarketplace.trade.Reservations;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CompletionTests extends ReservationHttpSupport {
    private HttpResponse<String> report(String actor, int version, String requestKey) throws Exception {
        return call(actor, "trades/" + trade + "/confirm-completion",
                json.createObjectNode().put("expectedTradeVersion", version), requestKey);
    }

    @Test
    void requiresTheCurrentParticipantsAndExactlyOneVersion() throws Exception {
        assertThat(report(null, 1, key).statusCode()).isEqualTo(401);
        error(report(register(), 1, key), 404, "NOT_FOUND", false);
        error(report(access, 1, ""), 400, "BAD_REQUEST", false);
        error(report(access, 0, key), 422, "VALIDATION_FAILED", false);
        error(call(buyer, "trades/" + trade + "/confirm-completion", request("PHONE"), key),
                400, "BAD_REQUEST", false);
        error(report(buyer, 1, key), 409, "TRADE_NOT_RESERVED", false);
        api.expect(confirm(buyer, request("PHONE"), fresh()), 200);
        error(report(buyer, 1, key), 409, "TRADE_NOT_RESERVED", false);
        error(report(access, 1, fresh()), 409, "STALE_VERSION", false);
        jdbc.update("UPDATE trades SET amount_cents=99 WHERE id=?", trade);
        error(report(access, 2, key), 503, "DEPENDENCY_UNAVAILABLE", true);
        jdbc.update("UPDATE trades SET amount_cents=100 WHERE id=?", trade);
        api.expect(report(access, 2, key), 200);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theFirstReportFixesOneDeadlineAndStopsCancellations(boolean buyerFirst) throws Exception {
        api.expect(confirm(buyer, request("PHONE"), fresh()), 200);
        var stock = jdbc.queryForMap("SELECT * FROM listings WHERE id=?", listing);
        var actor = buyerFirst ? buyer : access;
        var result = api.expect(report(actor, 2, key), 200);
        assertThat(result.get("status").asText()).isEqualTo("PENDING_COMPLETION");
        assertThat(result.get("version").asLong()).isEqualTo(3);
        var first = Instant.parse(result.get(buyerFirst ? "buyerConfirmedAt" : "sellerConfirmedAt").asText());
        assertThat(result.has(buyerFirst ? "sellerConfirmedAt" : "buyerConfirmedAt")).isFalse();
        assertThat(Instant.parse(result.get("completionDueAt").asText())).isEqualTo(first.plus(Duration.ofHours(168)));
        var row = jdbc.queryForMap("SELECT * FROM trades WHERE id=?", trade);
        assertThat(row.get("contact_until")).isNull();
        assertThat(api.expect(report(actor, 2, key), 200)).isEqualTo(result);
        error(report(actor, 3, key), 409, "IDEMPOTENCY_KEY_REUSED", false);
        error(report(actor, 3, fresh()), 409, "ALREADY_REPORTED", false);
        for (var who : List.of(access, buyer)) {
            error(call(who, "trades/" + trade + "/cancel",
                    json.createObjectNode().put("expectedTradeVersion", 3).put("reason", "Test"), fresh()),
                    409, "TRADE_NOT_CANCELLABLE", false);
        }
        assertThat(jdbc.queryForMap("SELECT * FROM listings WHERE id=?", listing)).isEqualTo(stock);
        assertThat(jdbc.queryForMap("SELECT * FROM trades WHERE id=?", trade)).isEqualTo(row);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM reminder_jobs WHERE subject_id=? AND status='SKIPPED'
                """, Integer.class, trade)).isEqualTo(3);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM trades t JOIN reminder_jobs j ON j.subject_id=t.id
                JOIN outbox e ON e.aggregate_id=t.id AND e.event_type='CompletionReported'
                JOIN trade_status_history h ON h.trade_id=t.id AND h.trade_version=t.version
                WHERE t.id=? AND t.updated_at=? AND e.payload->>'actorRole'=? AND h.actor_type=e.payload->>'actorRole'
                  AND h.occurred_at=t.updated_at AND e.occurred_at=t.updated_at
                  AND (e.payload->>'completionDueAt')::timestamptz=t.completion_due_at
                  AND j.status='PENDING' AND j.node='COMPLETION_LAST_24H' AND j.generation=t.version
                  AND j.due_at=t.completion_due_at-interval '24 hours' AND j.valid_until=t.completion_due_at
                """, Integer.class, trade, Timestamp.from(first), buyerFirst ? "BUYER" : "SELLER")).isOne();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void onlyTheOtherParticipantCanSellAndStartTheIndependentContactClock(boolean buyerFirst) throws Exception {
        api.expect(confirm(buyer, request("PHONE"), fresh()), 200);
        var first = buyerFirst ? buyer : access;
        var second = buyerFirst ? access : buyer;
        var original = api.expect(report(first, 2, key), 200);
        error(report(second, 2, fresh()), 409, "STALE_VERSION", false);
        var result = api.expect(report(second, 3, key), 200);
        assertThat(result.get("status").asText()).isEqualTo("COMPLETED");
        assertThat(result.get("version").asLong()).isEqualTo(4);
        assertThat(result.get("completionDueAt")).isEqualTo(original.get("completionDueAt"));
        var at = result.get("completedAt");
        assertThat(result.get("endedAt")).isEqualTo(at);
        assertThat(result.get(buyerFirst ? "sellerConfirmedAt" : "buyerConfirmedAt")).isEqualTo(at);
        assertThat(result.has("contactUntil")).isFalse();
        assertThat(api.expect(report(second, 3, key), 200)).isEqualTo(result);
        assertThat(api.expect(report(first, 2, key), 200)).isEqualTo(original);
        error(report(first, 4, fresh()), 409, "STALE_VERSION", false);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM trades t JOIN listings l ON l.id=t.listing_id
                JOIN outbox e ON e.aggregate_id=t.id AND e.event_type='TradeCompleted'
                JOIN trade_status_history h ON h.trade_id=t.id AND h.trade_version=4
                WHERE t.id=? AND t.status='COMPLETED' AND t.version=4 AND t.completed_at=?
                  AND t.contact_until=t.completed_at+interval '168 hours' AND t.contact_until>t.completion_due_at
                  AND e.occurred_at=t.completed_at AND h.occurred_at=t.completed_at AND h.actor_id=t.end_actor_id
                  AND e.payload->>'actorRole'=h.actor_type AND l.status='SOLD' AND l.sale_source='TRADE'
                  AND l.active_trade_id IS NULL AND l.remaining_us IS NULL AND l.expires_at IS NULL
                  AND NOT EXISTS (SELECT FROM reminder_jobs WHERE subject_id=t.id AND status<>'SKIPPED')
                """, Integer.class, trade, Timestamp.from(Instant.parse(at.asText())))).isOne();
    }

    @Test
    void lateReportCommitsTheTimeoutAndReplaysItsFailure() throws Exception {
        api.expect(confirm(buyer, request("PHONE"), fresh()), 200);
        api.expect(report(access, 2, fresh()), 200);
        jdbc.update("UPDATE trades SET completion_due_at=seller_confirmed_at+interval '1 microsecond' WHERE id=?", trade);
        for (int i = 0; i < 2; i++) error(report(buyer, 3, key), 409, "DEADLINE_PASSED", false);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM trades t JOIN listings l ON l.id=t.listing_id
                JOIN outbox e ON e.aggregate_id=t.id AND e.event_type='CompletionClosed'
                JOIN trade_status_history h ON h.trade_id=t.id AND h.trade_version=4
                JOIN idempotency_keys k ON k.resource_id=t.id AND k.operation='complete' AND k.response_code=409
                WHERE t.id=? AND t.status='CLOSED' AND t.version=4 AND t.ended_at>=t.completion_due_at
                  AND t.contact_until IS NULL AND t.buyer_confirmed_at IS NULL AND h.actor_type='SYSTEM'
                  AND t.ended_at=e.occurred_at AND h.occurred_at=e.occurred_at AND l.status='OFFLINE'
                  AND l.offline_reason='COMPLETION_TIMEOUT' AND l.active_trade_id IS NULL AND l.remaining_us IS NULL
                  AND NOT EXISTS (SELECT FROM reminder_jobs WHERE subject_id=t.id AND status<>'SKIPPED')
                  AND NOT EXISTS (SELECT FROM cancellation_events WHERE trade_id=t.id)
                """, Integer.class, trade)).isOne();
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0, 1})
    void exactlyOneDatabaseTransitionIsLegalAtEachMicrosecond(long offset, @Autowired Reservations trades,
            @Autowired Completions completions, @Autowired TransactionTemplate transactions) throws Exception {
        var reserved = api.expect(confirm(buyer, request("PHONE"), fresh()), 200);
        var first = Instant.parse(reserved.get("reservedAt").asText()).plusSeconds(1);
        var due = first.plus(Duration.ofDays(7));
        transactions.executeWithoutResult(tx -> {
            var active = trades.lockTrade(listing, trade).orElseThrow();
            assertThat(completions.report(active, owner, first, due)).isOne();
            var pendingSale = trades.lockTrade(listing, trade).orElseThrow();
            var now = due.plusNanos(offset * 1000);
            var until = now.plus(Duration.ofDays(7));
            assertThat(completions.complete(pendingSale, owner, now, until)).isZero();
            if (offset < 0) {
                assertThat(completions.close(pendingSale, now)).isZero();
                assertThat(completions.complete(pendingSale, active.buyerId(), now, until)).isOne();
            } else {
                assertThat(completions.complete(pendingSale, active.buyerId(), now, until)).isZero();
                assertThat(completions.close(pendingSale, now)).isOne();
            }
            tx.setRollbackOnly();
        });
    }

    @Test
    void expiryRequiresTheOriginalSelectionVersionAndDeadline(@Autowired TradeCompletion completion) throws Exception {
        api.expect(confirm(buyer, request("PHONE"), fresh()), 200);
        var reported = api.expect(report(buyer, 2, key), 200);
        var original = Instant.parse(reported.get("completionDueAt").asText());
        assertThat(completion.expireIfDue(listing, trade, 3, original, "early")).isFalse();
        var due = jdbc.queryForObject("""
                UPDATE trades SET completion_due_at=buyer_confirmed_at+interval '1 microsecond'
                WHERE id=? RETURNING completion_due_at
                """, Timestamp.class, trade).toInstant();
        assertThat(completion.expireIfDue(listing, trade, 3, original, "wrong-time")).isFalse();
        assertThat(completion.expireIfDue(listing, trade, 2, due, "wrong-version")).isFalse();
        assertThat(completion.expireIfDue(listing, trade, 3, due, "scan")).isTrue();
        assertThat(completion.expireIfDue(listing, trade, 3, due, "repeated")).isFalse();
        assertThat(api.expect(report(buyer, 2, key), 200)).isEqualTo(reported);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM trade_status_history
                WHERE trade_id=? AND trade_version=4 AND to_status='CLOSED' AND correlation_id='scan'
                """, Integer.class, trade)).isOne();
    }
}
