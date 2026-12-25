package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.melbournemarketplace.app.OutboxObservations.State;
import com.melbournemarketplace.common.Outbox;
import com.melbournemarketplace.common.OutboxSender;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.schemas=backlog_test",
        "spring.datasource.hikari.connection-init-sql=SET search_path TO backlog_test"
})
class OutboxObservationsTests extends AppInfrastructure {
    private static final Instant NOW = Instant.parse("2026-02-01T00:00:00Z");
    @Autowired JdbcTemplate db;
    @Autowired OutboxObservations observations;
    @Autowired TransactionTemplate transactions;
    @Autowired Outbox events;
    @Autowired OutboxSender sender;

    @BeforeEach
    void isolate() {
        assertThat(db.queryForObject("SELECT current_schema()", String.class)).isEqualTo("backlog_test");
        db.execute("TRUNCATE backlog_test.outbox");
    }

    private OutboxObservations.Backlog current() {
        var result = observations.sample();
        assertThat(result.state()).isEqualTo(State.AVAILABLE);
        return result.backlog();
    }

    private static Timestamp at(Long offset) {
        return offset == null ? null : Timestamp.from(NOW.plus(offset, ChronoUnit.MICROS));
    }

    private void add(String status, long occurrence, Long delivery, Long retry, Long lease) {
        db.update("""
                INSERT INTO outbox(event_id,aggregate_id,aggregate_type,aggregate_version,event_type,
                    payload,correlation_id,status,occurred_at,deliver_at,next_attempt_at,lease_until,lease_owner)
                VALUES(gen_random_uuid(),gen_random_uuid(),'LISTING',1,'ListingChanged',
                    '{}','private',?,?,?,?,?,?)
                """, status, at(occurrence), at(delivery), at(retry), at(lease),
                lease == null ? null : UUID.randomUUID());
    }

    // Only substitute the clock in the test. The production sampler accepts no caller-supplied time.
    private OutboxObservations.Backlog fixed() {
        return db.queryForObject(OutboxObservations.SQL.replace("clock_timestamp()", "?::timestamptz"),
                (row, i) -> OutboxObservations.read(row), at(0L));
    }

    @Test
    void emptyAndSentOnlyReturnNoAgesAndAClaimIsVisibleBeforeAcknowledgement() {
        var empty = current();
        assertThat(empty.sampledAt()).isNotNull();
        assertThat(empty.pending()).isZero();
        assertThat(empty.oldestPendingMicros()).isNull();
        assertThat(empty.oldestOverdueMicros()).isNull();
        assertThat(empty.oldestFailedMicros()).isNull();
        events.listingEvent(UUID.randomUUID(), UUID.randomUUID(), 1, 2, 1, "ListingChanged", "EDITED", "trace");
        assertThat(current().ready()).isOne();
        assertThat(sender.dispatch(1, body -> {
            // Dispatch has a Spring synchronization scope. Observe its committed claim independently.
            assertThat(observations.sample().state()).isEqualTo(State.IN_TRANSACTION);
            var claimed = CompletableFuture.supplyAsync(this::current).join();
            assertThat(claimed.activeLeases()).isOne();
            assertThat(claimed.pending()).isZero();
            assertThat(claimed.overdue()).isOne();
            return true;
        }).sent()).isOne();
        assertThat(current()).usingRecursiveComparison().ignoringFields("sampledAt").isEqualTo(empty);
    }

    @Test
    void distinguishesDeadlinesRetryAndLeaseEqualityWithinOneMicrosecond() {
        for (long offset : new long[]{-1, 0, 1}) {
            add("PENDING", -100, offset, offset, null);
            add("PENDING", -20, null, offset, null);
            add("SENDING", -30, null, null, offset);
        }
        add("SENDING", -500, 1L, null, -1L);
        add("FAILED", -600, null, null, null);
        var backlog = fixed();
        assertThat(backlog.sampledAt()).isEqualTo(NOW);
        assertThat(backlog.pending()).isEqualTo(6);
        assertThat(backlog.oldestPendingMicros()).isEqualTo(100);
        assertThat(backlog.ready()).isEqualTo(4);
        assertThat(backlog.deferred()).isOne();
        assertThat(backlog.futurePending()).isOne();
        assertThat(backlog.futureSending()).isOne();
        assertThat(backlog.activeLeases()).isOne();
        assertThat(backlog.expiredLeases()).isEqualTo(3);
        assertThat(backlog.overdue()).isEqualTo(8);
        assertThat(backlog.oldestOverdueMicros()).isEqualTo(30);
        assertThat(backlog.failed()).isOne();
        assertThat(backlog.oldestFailedMicros()).isEqualTo(600);
    }

    @Test
    void overdueStartsAtLaterOfOccurrenceAndDeliveryAndDoesNotResetDuringBackoff() {
        add("PENDING", -900, -75L, 100L, null);
        add("PENDING", -50, -1000L, null, null);
        add("PENDING", -1100, 1L, null, null);
        var backlog = fixed();
        assertThat(backlog.overdue()).isEqualTo(2);
        assertThat(backlog.oldestOverdueMicros()).isEqualTo(75);
        assertThat(backlog.oldestPendingMicros()).isEqualTo(1100);
        db.execute("TRUNCATE backlog_test.outbox");
        add("PENDING", 1, null, null, null);
        add("FAILED", 1, null, null, null);
        var ahead = fixed();
        assertThat(ahead.oldestPendingMicros()).isZero();
        assertThat(ahead.oldestFailedMicros()).isZero();
        assertThat(ahead.oldestOverdueMicros()).isNull();
    }

    @Test
    void avoidsBusinessContextsWithoutServingThePreviousResult() {
        current();
        transactions.executeWithoutResult(tx -> {
            var sample = observations.sample();
            assertThat(sample.state()).isEqualTo(State.IN_TRANSACTION);
            assertThat(sample.backlog()).isNull();
            assertThat(tx.isRollbackOnly()).isFalse();
        });
        var prior = RequestContextHolder.getRequestAttributes();
        try {
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
            var sample = observations.sample();
            assertThat(sample.state()).isEqualTo(State.IN_REQUEST);
            assertThat(sample.backlog()).isNull();
        } finally {
            RequestContextHolder.setRequestAttributes(prior);
        }
    }
}
