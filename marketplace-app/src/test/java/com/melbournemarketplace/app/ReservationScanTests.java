package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.schemas=reservation_scan",
        "spring.datasource.hikari.connection-init-sql=SET search_path TO reservation_scan",
        "marketplace.reservations.scan.enabled=true",
        "marketplace.reservations.scan.interval=150ms",
        "marketplace.reservations.scan.page-size=1"
})
class ReservationScanTests extends ReservationHttpSupport {
    @Test
    void scheduledWakeWithoutBrokerRestoresTheExactPauseOnce() throws Exception {
        var due = elapse(trade);
        awaitExpiry(trade);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM trades t JOIN listings l ON l.id=t.listing_id
                JOIN trade_status_history h ON h.trade_id=t.id AND h.trade_version=t.version
                JOIN reminder_jobs j ON j.subject_id=t.id AND j.node='RESERVATION_LAST_2H'
                JOIN outbox o ON o.aggregate_id=t.id AND o.event_type='ReservationEnded'
                WHERE t.id=? AND t.version=2 AND h.trigger_source='SCAN' AND h.action='EXPIRE'
                  AND t.reservation_due_at=? AND t.ended_at>=t.reservation_due_at AND j.status='SKIPPED'
                  AND o.occurred_at=t.ended_at AND l.status='AVAILABLE' AND l.active_trade_id IS NULL
                  AND l.expires_at=t.ended_at+interval '600.123456 seconds'
                """, Integer.class, trade, Timestamp.from(due))).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inbox", Integer.class)).isZero();
    }

    @Test
    void aLockedFirstListingDoesNotHideTheNextPage(@Autowired DataSource source) throws Exception {
        var first = trade;
        var head = listing;
        arrange();
        try (var connection = source.getConnection();
             var lock = connection.prepareStatement("SELECT id FROM listings WHERE id=? FOR UPDATE")) {
            elapseBalance(head);
            connection.setAutoCommit(false);
            lock.setObject(1, head);
            try (var rows = lock.executeQuery()) {
                assertThat(rows.next()).isTrue();
                moveDeadline(first);
                elapse(trade);
                awaitExpiry(trade);
                assertThat(status(first)).isEqualTo("PENDING_CONFIRMATION");
            }
            connection.rollback();
        }
        awaitExpiry(first);
    }

    private void elapseBalance(UUID id) {
        jdbc.update("UPDATE listings SET remaining_us=600123456 WHERE id=?", id);
    }

    private Instant elapse(UUID id) {
        elapseBalance(listing);
        return moveDeadline(id);
    }

    private Instant moveDeadline(UUID id) {
        return jdbc.queryForObject("""
                UPDATE trades SET created_at=now()-interval '13 hours',reservation_due_at=now()-interval '1 hour'
                WHERE id=? RETURNING reservation_due_at
                """, Timestamp.class, id).toInstant();
    }

    private String status(UUID id) {
        return jdbc.queryForObject("SELECT status FROM trades WHERE id=?", String.class, id);
    }

    private void awaitExpiry(UUID id) throws InterruptedException {
        for (int i = 0; i < 50 && status(id).equals("PENDING_CONFIRMATION"); i++) Thread.sleep(50);
        assertThat(status(id)).isEqualTo("EXPIRED");
    }
}
