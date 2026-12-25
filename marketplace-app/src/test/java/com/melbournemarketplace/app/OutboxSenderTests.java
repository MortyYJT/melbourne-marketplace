package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.Outbox;
import com.melbournemarketplace.common.OutboxSender;
import com.melbournemarketplace.common.OutboxSender.Batch;
import com.melbournemarketplace.common.ReservationEvents;
import java.time.Instant;
import java.util.ArrayList;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.schemas=sender_test",
        "spring.datasource.hikari.connection-init-sql=SET search_path TO sender_test"
})
class OutboxSenderTests extends AppInfrastructure {
    @Autowired OutboxSender sender;
    @Autowired Outbox events;
    @Autowired ReservationEvents reservations;
    @Autowired JdbcTemplate db;
    @Autowired TransactionTemplate transactions;
    @Autowired ObjectMapper json;

    private final UUID id = UUID.randomUUID();
    private final UUID listing = UUID.randomUUID();
    private final Instant due = Instant.parse("2020-01-01T00:00:00.000001Z");

    @BeforeEach
    void isolate() {
        assertThat(db.queryForObject("SELECT current_schema()", String.class)).isEqualTo("sender_test");
        db.execute("TRUNCATE sender_test.outbox, sender_test.reminder_jobs");
    }

    private void enqueue(UUID event) {
        events.listingEvent(event, listing, 1, 2, 1, "ListingChanged", "EDITED", "trace");
    }

    @Test
    void onlyCommittedLeasesMayReachTransport() {
        enqueue(id);
        assertThatThrownBy(() -> transactions.executeWithoutResult(tx -> sender.dispatch(1, body -> true)))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThat(sender.dispatch(1, body -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(db.queryForObject("""
                    SELECT status='SENDING' AND lease_owner IS NOT NULL AND lease_until>clock_timestamp()
                    FROM outbox WHERE event_id=? FOR UPDATE NOWAIT
                    """, Boolean.class, id)).isTrue();
            return true;
        })).isEqualTo(new Batch(1, 1, 0, 0, 0));
        assertThat(db.queryForObject("SELECT status FROM outbox", String.class)).isEqualTo("SENT");
        assertThat(sender.replay(id)).isFalse();
    }

    @Test
    void boundedClaimsDoNotSendFutureWork() {
        reservations.check(id, UUID.randomUUID(), listing, Instant.parse("2099-01-01T00:00:00Z"), "trace", due);
        db.update("UPDATE outbox SET next_attempt_at=NULL");
        enqueue(UUID.randomUUID());
        enqueue(UUID.randomUUID());
        for (int limit : new int[]{0, 21}) {
            assertThatThrownBy(() -> sender.dispatch(limit, body -> true)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(sender.dispatch(1, body -> true).sent()).isOne();
        assertThat(sender.dispatch(20, body -> true).sent()).isOne();
        assertThat(db.queryForObject("SELECT event_id FROM outbox WHERE status='PENDING'", UUID.class)).isEqualTo(id);
    }

    @Test
    void timedFieldsKeepOriginalOffsetAndMicroseconds() throws Exception {
        var trade = UUID.randomUUID();
        var job = UUID.randomUUID();
        transactions.executeWithoutResult(tx -> {
            db.execute("SET LOCAL TIME ZONE 'Asia/Kathmandu'");
            reservations.check(id, trade, listing, due, "trace", due.minusSeconds(1));
            reservations.followUp(job, trade, "RESERVED_DAY_7", 3, due, due.minusSeconds(1));
            events.reminderDue(UUID.randomUUID(), job, 8, "trace");
        });
        db.update("UPDATE outbox SET aggregate_version=7 WHERE event_id=?", id);
        var messages = new ArrayList<String>();
        assertThat(sender.dispatch(2, messages::add).sent()).isEqualTo(2);
        for (var message : messages) {
            var root = json.readTree(message);
            boolean check = root.get("eventId").asText().equals(id.toString());
            assertThat(root.get("dueAt")).isEqualTo(root.at("/payload/dueAt"));
            assertThat(root.get("dueAt").asText()).isEqualTo("2020-01-01T05:45:00.000001+05:45");
            assertThat(root.get("node").asText()).isEqualTo(check ? "RESERVATION_EXPIRE" : "RESERVED_DAY_7");
            assertThat(root.get("generation").asInt()).isEqualTo(check ? 1 : 3);
            assertThat(root.get("aggregateVersion").asInt()).isEqualTo(check ? 7 : 8);
        }
    }

    @Test
    void driftAndUnexpectedPrivateFieldsFailInIsolation() {
        reservations.check(id, UUID.randomUUID(), listing, due, "trace", due.minusSeconds(1));
        db.update("UPDATE outbox SET deliver_at=deliver_at+interval '1 microsecond'");
        enqueue(UUID.randomUUID());
        db.update("UPDATE outbox SET payload=payload || jsonb_build_object('note','withheld') WHERE event_id<>?", id);
        var good = UUID.randomUUID();
        enqueue(good);
        var messages = new ArrayList<String>();
        assertThat(sender.dispatch(3, messages::add)).isEqualTo(new Batch(3, 1, 0, 2, 0));
        assertThat(messages).singleElement().asString().contains(good.toString()).doesNotContain("withheld");
        assertThat(db.queryForList("SELECT last_error FROM outbox WHERE status='FAILED'", String.class))
                .containsExactly("INVALID_ENVELOPE", "INVALID_ENVELOPE");
    }

    @Test
    void staleResultsCannotChangeNewOwnershipOrSentRows() {
        enqueue(id);
        assertThat(sender.dispatch(1, body -> {
            db.update("UPDATE outbox SET lease_until=clock_timestamp()");
            assertThat(sender.dispatch(1, newer -> true).sent()).isOne();
            return false;
        }).stale()).isOne();
        assertThat(db.queryForObject("SELECT status FROM outbox", String.class)).isEqualTo("SENT");
        enqueue(UUID.randomUUID());
        assertThat(sender.dispatch(1, body -> {
            db.update("UPDATE outbox SET lease_until=clock_timestamp() WHERE status='SENDING'");
            return true;
        }).stale()).isOne();
        assertThat(sender.dispatch(1, body -> true).sent()).isOne();
    }

    @Test
    void boundedRetriesRetainOriginalFactsAndReplayOnlyFailure() {
        enqueue(id);
        var messages = new ArrayList<String>();
        for (int attempt = 1; attempt <= 4; attempt++) {
            var result = sender.dispatch(1, body -> {
                messages.add(body);
                throw new IllegalStateException("private transport details");
            });
            assertThat(result.claimed()).isOne();
            assertThat(db.queryForObject("SELECT attempts FROM outbox", Integer.class)).isEqualTo(attempt);
            if (attempt < 4) {
                assertThat(result.pending()).isOne();
                assertThat(db.queryForObject("SELECT next_attempt_at>clock_timestamp() FROM outbox", Boolean.class)).isTrue();
                assertThat(sender.dispatch(1, body -> true).claimed()).isZero();
                db.update("UPDATE outbox SET next_attempt_at=clock_timestamp()");
            } else {
                assertThat(result.failed()).isOne();
            }
        }
        assertThat(db.queryForObject("SELECT last_error FROM outbox", String.class)).isEqualTo("RETRY_EXHAUSTED");
        assertThat(sender.replay(id)).isTrue();
        assertThat(sender.replay(id)).isFalse();
        assertThat(sender.dispatch(1, messages::add).sent()).isOne();
        assertThat(messages).hasSize(5).containsOnly(messages.getFirst());
    }
}
