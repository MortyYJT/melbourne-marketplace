package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import java.util.function.BooleanSupplier;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.support.TransactionTemplate;

// Release the three scan workers and their pool before other isolated test contexts start.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.schemas=long_cycle_scan",
        "spring.datasource.hikari.minimum-idle=1",
        "spring.datasource.hikari.maximum-pool-size=6",
        "spring.datasource.hikari.connection-init-sql=SET search_path TO long_cycle_scan",
        "marketplace.expiry.scan.enabled=true",
        "marketplace.expiry.scan.interval=150ms",
        "marketplace.expiry.scan.page-size=1"
})
class LongCycleScanTests extends ReservationHttpSupport {
    @Test
    void waitingOfferExpiresWithoutTouchingTheListing() throws Exception {
        var item = publish();
        var offer = submit(item);
        elapseOffer(offer);
        await(() -> expired(offer));
        assertThat(jdbc.queryForObject("""
                SELECT count(DISTINCT payload->>'recipientId') FROM outbox
                WHERE aggregate_id=? AND event_type='OfferEnded' AND payload->>'reason'='OFFER_EXPIRED'
                """, Integer.class, offer)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT status FROM listings WHERE id=?", String.class, item))
                .isEqualTo("AVAILABLE");
    }

    @Test
    void aBusyFirstListingAllowsProgressOnLaterPagesAndOtherClocks(@Autowired DataSource source) throws Exception {
        var head = publish();
        var next = publish();
        var offer = submit(publish());
        try (var connection = source.getConnection();
             var lock = connection.prepareStatement("SELECT id FROM reminder_jobs WHERE subject_id=? FOR UPDATE")) {
            connection.setAutoCommit(false);
            lock.setObject(1, head);
            try (var rows = lock.executeQuery()) {
                assertThat(rows.next()).isTrue();
                elapseListing(head);
                elapseListing(next);
                elapseOffer(offer);
                await(() -> offline(next) && expired(offer));
                assertThat(offline(head)).isFalse();
            }
            connection.rollback();
        }
        await(() -> offline(head));
        assertThat(jdbc.queryForObject("SELECT status FROM reminder_jobs WHERE subject_id=?", String.class, head))
                .isEqualTo("SKIPPED");
    }

    @Test
    void oneReportTimesOutWithoutRecordingASale() throws Exception {
        api.expect(confirm(buyer, request("PHONE"), fresh()), 200);
        api.expect(call(access, "trades/" + trade + "/confirm-completion",
                json.createObjectNode().put("expectedTradeVersion", 2), fresh()), 200);
        jdbc.update("""
                UPDATE trades SET created_at=now()-interval '10 days', reservation_due_at=now()-interval '228 hours',
                    reserved_at=now()-interval '239 hours', seller_confirmed_at=now()-interval '8 days',
                    completion_due_at=now()-interval '1 day' WHERE id=?
                """, trade);
        await(() -> offline(listing));
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM trades t JOIN listings l ON l.id=t.listing_id
                JOIN trade_status_history h ON h.trade_id=t.id AND h.trade_version=t.version
                WHERE t.id=? AND t.status='CLOSED' AND t.version=4 AND h.action='CLOSE'
                  AND t.contact_until IS NULL AND t.completed_at IS NULL AND l.active_trade_id IS NULL
                  AND l.sale_source IS NULL AND l.offline_reason='COMPLETION_TIMEOUT'
                """, Integer.class, trade)).isOne();
    }

    @Test
    void simultaneousListingAndOfferDeadlinesProduceOneEndFactPerParty(@Autowired TransactionTemplate tx)
            throws Exception {
        var item = publish();
        var due = submit(item);
        var open = api.expect(send(register(), item, "offers",
                json.createObjectNode().put("amountCents", 100).put("expectedContentVersion", 1).toString(), fresh()), 201);
        var live = UUID.fromString(open.get("offerId").asText());
        tx.executeWithoutResult(status -> {
            elapseOffer(due);
            jdbc.update("""
                    UPDATE listings SET published_at=now()-interval '30 days', expires_at=now()-interval '1 hour'
                    WHERE id=?
                    """, item);
        });
        await(() -> offline(item));
        assertThat(expired(due)).isTrue();
        assertThat(jdbc.queryForObject("SELECT status FROM offers WHERE id=?", String.class, live)).isEqualTo("CLOSED");
        assertThat(jdbc.queryForObject("""
                SELECT count(*)=3 AND count(DISTINCT (aggregate_id,payload->>'recipientId'))=3
                    AND count(*) FILTER(WHERE aggregate_id=? AND payload->>'reason'='OFFER_EXPIRED')=2
                    AND count(*) FILTER(WHERE aggregate_id=? AND payload->>'reason'='LISTING_EXPIRED')=1
                FROM outbox WHERE event_type='OfferEnded' AND aggregate_id IN (?,?)
                """, Boolean.class, due, live, due, live)).isTrue();
    }

    @Test
    void deferredFailureCannotCommitTheListingOrItsFactsAndDoesNotStopTheNextPage() throws Exception {
        var failed = publish();
        var next = publish();
        jdbc.execute("""
                CREATE FUNCTION fail_offline() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                  RAISE EXCEPTION 'test commit failure';
                END $$
                """);
        try {
            jdbc.execute("""
                    CREATE CONSTRAINT TRIGGER offline_fault AFTER INSERT ON outbox
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
                    WHEN (NEW.aggregate_id='%s' AND NEW.event_type='ListingOfflined')
                    EXECUTE FUNCTION fail_offline()
                    """.formatted(failed));
            elapseListing(failed);
            elapseListing(next);
            await(() -> offline(next));
            assertThat(offline(failed)).isFalse();
            assertThat(jdbc.queryForObject("SELECT status FROM reminder_jobs WHERE subject_id=?", String.class, failed))
                    .isEqualTo("PENDING");
            assertThat(offlinedEvents(failed)).isZero();
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS offline_fault ON outbox");
            jdbc.execute("DROP FUNCTION fail_offline()");
        }
        await(() -> offline(failed));
        assertThat(offlinedEvents(failed)).isOne();
    }

    private int offlinedEvents(UUID item) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox WHERE event_type='ListingOfflined' AND aggregate_id=?",
                Integer.class, item);
    }

    private UUID publish() throws Exception {
        var id = draft(valid());
        api.expect(command(id, "publish", 1, fresh()), 200);
        return id;
    }

    private UUID submit(UUID item) throws Exception {
        var result = api.expect(send(buyer, item, "offers", json.createObjectNode().put("amountCents", 100)
                .put("expectedContentVersion", 1).toString(), fresh()), 201);
        return UUID.fromString(result.get("offerId").asText());
    }

    private void elapseListing(UUID id) {
        jdbc.update("""
                UPDATE listings SET published_at=now()-interval '31 days', expires_at=now()-interval '1 day'
                WHERE id=?
                """, id);
    }

    private void elapseOffer(UUID id) {
        jdbc.update("""
                UPDATE offer_rounds SET occurred_at=now()-interval '73 hours', expires_at=now()-interval '1 hour'
                WHERE offer_id=?
                """, id);
        jdbc.update("""
                UPDATE offers o SET created_at=r.occurred_at, expires_at=r.expires_at
                FROM offer_rounds r WHERE o.id=r.offer_id AND o.id=?
                """, id);
    }

    private boolean expired(UUID id) {
        return jdbc.queryForObject("SELECT status='EXPIRED' FROM offers WHERE id=?", Boolean.class, id);
    }

    private boolean offline(UUID id) {
        return jdbc.queryForObject("SELECT status='OFFLINE' FROM listings WHERE id=?", Boolean.class, id);
    }

    private void await(BooleanSupplier done) throws InterruptedException {
        for (int i = 0; i < 50 && !done.getAsBoolean(); i++) Thread.sleep(50);
        assertThat(done.getAsBoolean()).isTrue();
    }
}
