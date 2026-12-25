package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.melbournemarketplace.common.Outbox;
import com.melbournemarketplace.common.OutboxSender;
import com.melbournemarketplace.common.ReservationEvents;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.schemas=progress_test",
        "spring.datasource.hikari.connection-init-sql=SET search_path TO progress_test"
})
class OutboxProgressTests extends AppInfrastructure {
    @Autowired OutboxSender sender;
    @Autowired Outbox events;
    @Autowired ReservationEvents reservations;
    @Autowired JdbcTemplate db;

    private Instant now;

    @BeforeEach
    void arrange() {
        assertThat(db.queryForObject("SELECT current_schema()", String.class)).isEqualTo("progress_test");
        db.execute("TRUNCATE progress_test.outbox, progress_test.reminder_jobs");
        now = db.queryForObject("SELECT clock_timestamp()", Timestamp.class).toInstant();
        var trade = UUID.randomUUID();
        var job = UUID.randomUUID();
        reservations.check(UUID.randomUUID(), trade, UUID.randomUUID(), now.plusSeconds(90), "expiry", now);
        reservations.reminder(job, trade, "RESERVATION_LAST_2H", 1, now.plusSeconds(60), now.plusSeconds(90), now);
        events.reminderDue(UUID.randomUUID(), job, 1, "reminder");
    }

    private void addFacts(String group, int count) {
        db.update("""
                INSERT INTO outbox(event_id,aggregate_id,aggregate_type,aggregate_version,event_type,
                                   payload,correlation_id,status,next_attempt_at,lease_owner,lease_until)
                SELECT gen_random_uuid(),id,'LISTING',1,'ListingChanged',
                       jsonb_build_object('listingId',id,'contentVersion',1,'readVersion',1,
                                          'expiryGeneration',1,'reason','EDITED'),kind,
                       CASE WHEN kind='expired' THEN 'SENDING' ELSE 'PENDING' END,
                       CASE WHEN kind='dated' THEN clock_timestamp() END,
                       CASE WHEN kind='expired' THEN gen_random_uuid() END,
                       CASE WHEN kind='expired' THEN clock_timestamp()-interval '1 minute' END
                FROM (SELECT gen_random_uuid() id, ?::text kind FROM generate_series(1,?)) facts
                """, group, count);
    }

    private void assertProgress(String... groups) {
        assertThat(db.queryForList("SELECT DISTINCT correlation_id FROM outbox WHERE status='SENT'", String.class))
                .containsExactlyInAnyOrder(groups);
        assertThat(db.queryForObject("SELECT count(*) FROM outbox WHERE attempts>1 OR status='FAILED'", Integer.class))
                .isZero();
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 20})
    void datedArrivalsCannotStarveImmediateWorkOrEitherTimer(int limit) {
        addFacts("immediate", 4);
        for (int i = 0; i < 12; i++) {
            addFacts("dated", limit + 1);
            assertThat(sender.dispatchWithTimers(limit, 120, delivery -> true).sent()).isEqualTo(limit);
        }
        assertProgress("dated", "immediate", "reminder", "expiry");
    }

    @Test
    void ordinaryBatchesShareCapacityWithoutAdmittingFutureTimers() {
        for (int i = 0; i < 6; i++) {
            for (String group : new String[]{"expired", "dated", "immediate"}) addFacts(group, 5);
            assertThat(sender.dispatch(4, body -> true).sent()).isEqualTo(4);
        }
        assertProgress("expired", "dated", "immediate");
        assertThat(db.queryForObject("""
                SELECT count(*) FROM outbox WHERE deliver_at IS NOT NULL AND status='PENDING' AND attempts=0
                """, Integer.class)).isEqualTo(2);
    }

    @Test
    void ordinaryCallsCannotConsumeTheTimerTurnAtLimitOne() {
        for (int i = 0; i < 12; i++) {
            for (String group : new String[]{"expired", "dated", "immediate"}) addFacts(group, 3);
            assertThat(sender.dispatch(1, body -> true).sent()).isOne();
            assertThat(sender.dispatchWithTimers(1, 120, delivery -> true).sent()).isOne();
        }
        assertProgress("expired", "dated", "immediate", "reminder", "expiry");
        assertThat(db.queryForObject("SELECT count(*) FROM outbox WHERE sent_at<deliver_at", Integer.class))
                .isEqualTo(2);
    }

    @Test
    void sparseClassesDoNotWasteRemainingCapacity() {
        addFacts("immediate", 1);
        addFacts("dated", 2);
        addFacts("expired", 1);
        assertThat(sender.dispatchWithTimers(20, 120, delivery -> true).sent()).isEqualTo(6);
        assertThat(sender.dispatchWithTimers(1, 120, delivery -> true).claimed()).isZero();
        assertProgress("expired", "dated", "immediate", "reminder", "expiry");
    }
}
