package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.melbournemarketplace.common.Outbox;
import com.melbournemarketplace.common.OutboxSender;
import com.melbournemarketplace.common.OutboxSender.Delivery;
import com.melbournemarketplace.common.ReservationEvents;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.schemas=sender_test",
        "spring.datasource.hikari.connection-init-sql=SET search_path TO sender_test"
})
class OutboxTimerTests extends AppInfrastructure {
    @Autowired OutboxSender sender;
    @Autowired Outbox events;
    @Autowired ReservationEvents reservations;
    @Autowired JdbcTemplate db;

    private final UUID id = UUID.randomUUID();
    private final UUID trade = UUID.randomUUID();
    private final ArrayList<Delivery> deliveries = new ArrayList<>();
    private Instant now;
    private Instant due;

    @BeforeEach
    void arrange() {
        assertThat(db.queryForObject("SELECT current_schema()", String.class)).isEqualTo("sender_test");
        db.execute("TRUNCATE sender_test.outbox, sender_test.reminder_jobs");
        now = db.queryForObject("SELECT clock_timestamp()", Timestamp.class).toInstant();
        due = now.plusSeconds(60).truncatedTo(ChronoUnit.MILLIS).plusNanos(1000);
        reservations.check(id, trade, UUID.randomUUID(), due, "trace", now);
    }

    @Test
    void onlyShortReservationTimersMayLeaveBeforeTheirBusinessDeadline() {
        for (String node : new String[]{"RESERVATION_LAST_2H", "RESERVED_DAY_3", "COMPLETION_LAST_24H"}) {
            var job = UUID.randomUUID();
            reservations.reminder(job, trade, node, 3, due, due.plusSeconds(60), now);
            events.reminderDue(UUID.randomUUID(), job, 10, "trace");
        }
        assertThat(sender.dispatch(20, body -> true).claimed()).isZero();
        assertThat(sender.dispatchWithTimers(20, 10, deliveries::add).claimed()).isZero();
        assertThat(sender.dispatchWithTimers(20, 120, deliveries::add).sent()).isEqualTo(2);
        assertThat(deliveries).extracting(Delivery::timerTarget).containsExactly(due, due);
        assertThat(deliveries).extracting(Delivery::eventType)
                .containsExactlyInAnyOrder("ReservationExpiryCheck", "ReminderDue");
        assertThat(db.queryForList("SELECT payload->>'node' FROM outbox WHERE status='PENDING'", String.class))
                .containsExactlyInAnyOrder("RESERVED_DAY_3", "COMPLETION_LAST_24H");
    }

    @Test
    void timerRetriesMustWaitForBackoffEvenWhenRetryTimeEqualsDeliveryTime() {
        assertThat(sender.dispatchWithTimers(1, 120, delivery -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            deliveries.add(delivery);
            return false;
        }).pending()).isOne();
        assertThat(db.queryForObject("SELECT next_attempt_at < deliver_at AND attempts=1 FROM outbox",
                Boolean.class)).isTrue();
        db.update("UPDATE outbox SET next_attempt_at=deliver_at");
        assertThat(sender.dispatchWithTimers(1, 120, deliveries::add).claimed()).isZero();
        db.update("UPDATE outbox SET next_attempt_at=clock_timestamp()");
        assertThat(sender.dispatch(1, body -> true).claimed()).isZero();
        assertThat(sender.dispatchWithTimers(1, 120, deliveries::add).sent()).isOne();
        assertThat(deliveries).hasSize(2).containsOnly(deliveries.getFirst());
    }

    @Test
    void newOwnerCanRecoverAbandonedTimerButOldResultCannotCommit() {
        var batch = sender.dispatchWithTimers(1, 120, delivery -> {
            assertThat(sender.dispatchWithTimers(1, 120, deliveries::add).claimed()).isZero();
            db.update("UPDATE outbox SET lease_until=clock_timestamp()");
            assertThat(sender.dispatchWithTimers(1, 120, deliveries::add).sent()).isOne();
            assertThat(deliveries).containsExactly(delivery);
            return false;
        });
        assertThat(batch.stale()).isOne();
        assertThat(db.queryForObject("SELECT attempts=2 AND status='SENT' FROM outbox", Boolean.class)).isTrue();
    }

    @Test
    void overdueCheckIsImmediateAndNeverReceivesAnotherDelay() {
        reservations.check(UUID.randomUUID(), trade, UUID.randomUUID(), now, "trace", now.minusSeconds(5));
        assertThat(sender.dispatchWithTimers(1, 120, deliveries::add).sent()).isOne();
        assertThat(deliveries.getFirst().timerTarget()).isNull();
        assertThat(deliveries.getFirst().eventType()).isEqualTo("ReservationExpiryCheck");
        assertThat(deliveries.getFirst().eventId()).isNotNull().isNotEqualTo(id);
    }

    @Test
    void invalidWindowsCannotTakeALease() {
        for (int seconds : new int[]{0, -1, 43201}) {
            assertThatThrownBy(() -> sender.dispatchWithTimers(20, seconds, deliveries::add))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(db.queryForObject("SELECT attempts=0 AND status='PENDING' FROM outbox", Boolean.class)).isTrue();
    }
}
