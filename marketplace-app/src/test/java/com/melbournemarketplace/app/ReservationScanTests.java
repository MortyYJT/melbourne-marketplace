package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.melbournemarketplace.trade.ReservationCandidates;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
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
        jdbc.update("UPDATE listings SET remaining_us=600123456 WHERE id=?", listing);
        var due = moveDeadline(trade);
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
            connection.setAutoCommit(false);
            lock.setObject(1, head);
            try (var rows = lock.executeQuery()) {
                assertThat(rows.next()).isTrue();
                moveDeadline(first);
                moveDeadline(trade);
                awaitExpiry(trade);
                assertThat(status(first)).isEqualTo("PENDING_CONFIRMATION");
            }
            connection.rollback();
        }
        awaitExpiry(first);
    }

    @Test
    void discoveryUsesAnInclusiveCutoffAndSeeksWithinTiedDeadlines(@Autowired ReservationCandidates candidates)
            throws Exception {
        var first = trade;
        arrange();
        var due = Instant.parse(pending.get("reservationDueAt").asText());
        jdbc.update("UPDATE trades SET reservation_due_at=? WHERE id=?", Timestamp.from(due), first);
        assertThat(candidates.page(due.minusNanos(1000), null, 1)).isEmpty();
        var head = candidates.page(due, null, 1).getFirst();
        var tail = candidates.page(due, head, 1).getFirst();
        assertThat(head.id().toString()).isLessThan(tail.id().toString());
        assertThat(List.of(head.id(), tail.id())).containsExactlyInAnyOrder(first, trade);
        assertThat(candidates.page(due, tail, 1)).isEmpty();
    }

    @Test
    void aFailedCommitLeavesNoPartialEffectsAndDoesNotStopLaterPages() throws Exception {
        var failed = trade;
        arrange();
        jdbc.execute("""
                CREATE FUNCTION block_expiry() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                  RAISE EXCEPTION 'test commit failure';
                END $$
                """);
        try {
            jdbc.execute("""
                    CREATE CONSTRAINT TRIGGER expiry_fault AFTER INSERT ON trade_status_history
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.trade_id='%s' AND NEW.action='EXPIRE')
                    EXECUTE FUNCTION block_expiry()
                    """.formatted(failed));
            moveDeadline(failed);
            moveDeadline(trade);
            awaitExpiry(trade);
            assertThat(status(failed)).isEqualTo("PENDING_CONFIRMATION");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM trade_status_history WHERE trade_id=?",
                    Integer.class, failed)).isOne();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id=? AND event_type='ReservationEnded'",
                    Integer.class, failed)).isZero();
        } finally {
            jdbc.execute("DROP FUNCTION block_expiry() CASCADE");
        }
        awaitExpiry(failed);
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
