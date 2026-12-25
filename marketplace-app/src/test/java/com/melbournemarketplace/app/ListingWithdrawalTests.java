package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ListingWithdrawalTests extends ListingHttpSupport {
    @Autowired ListingWithdrawal withdrawal;

    private UUID available() throws Exception {
        var id = draft(valid());
        api.expect(command(id, "publish", 1, UUID.randomUUID().toString()), 200);
        return id;
    }

    private UUID buyer() {
        var buyer = UUID.randomUUID();
        jdbc.update("INSERT INTO users(id,email,password_hash,display_name) VALUES (?,?,'fixture','Buyer')",
                buyer, buyer + "@example.invalid");
        return buyer;
    }

    private UUID offer(UUID id, String status, boolean elapsed) {
        var offer = UUID.randomUUID();
        jdbc.update("""
                WITH entry AS (
                  INSERT INTO offers(id,listing_id,listing_version_no,buyer_id,seller_id,status,version,created_at,expires_at)
                  VALUES (?,?,1,?,?,?,5,now()-interval '12 days',now()+?*interval '1 day') RETURNING *
                )
                INSERT INTO offer_rounds(offer_id,round_no,actor_id,action,amount_cents,occurred_at,expires_at)
                SELECT id,1,buyer_id,'SUBMIT',100,created_at,expires_at FROM entry
                """, offer, id, buyer(), owner, status, elapsed ? -1 : 1);
        return offer;
    }

    private JsonNode result(UUID id, String action, long version, String status) throws Exception {
        var first = api.expect(command(id, action, version, key), 200);
        assertThat(first).isEqualTo(json.readTree("""
                {"listingId":"%s","status":"%s","contentVersion":1,"readVersion":%d}
                """.formatted(id, status, version + 1)));
        assertThat(api.expect(command(id, action, version, key), 200)).isEqualTo(first);
        return first;
    }

    @Test
    void unpublishSeparatesOfferDeadlinesAndRecipientsWithoutChangingRounds() throws Exception {
        var id = available();
        for (var status : List.of("PENDING_SELLER", "PENDING_BUYER")) {
            offer(id, status, true);
            offer(id, status, false);
        }
        for (var status : List.of("ACCEPTED", "REJECTED", "WITHDRAWN", "EXPIRED", "CLOSED")) offer(id, status, true);
        var history = jdbc.queryForList("""
                SELECT r.* FROM offer_rounds r JOIN offers o ON o.id=r.offer_id WHERE listing_id=? ORDER BY o.id
                """, id);
        var terminal = jdbc.queryForList("SELECT * FROM offers WHERE listing_id=? AND status NOT LIKE 'PENDING%' ORDER BY id", id);
        var first = result(id, "unpublish", 2, "OFFLINE");
        assertThat(jdbc.queryForObject("""
                SELECT status='OFFLINE' AND offline_reason='SELLER' AND read_version=3 AND content_version=1
                  AND expiry_generation=2 AND expires_at IS NULL FROM listings WHERE id=?
                """, Boolean.class, id)).isTrue();
        assertThat(jdbc.queryForObject("SELECT status FROM reminder_jobs WHERE subject_id=?", String.class, id))
                .isEqualTo("SKIPPED");
        assertThat(jdbc.queryForList("SELECT * FROM offers WHERE listing_id=? AND version=5 ORDER BY id", id))
                .isEqualTo(terminal);
        assertThat(jdbc.queryForList("""
                SELECT r.* FROM offer_rounds r JOIN offers o ON o.id=r.offer_id WHERE listing_id=? ORDER BY o.id
                """, id)).isEqualTo(history);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM offers o JOIN listings l ON l.id=o.listing_id WHERE l.id=? AND o.version=6
                  AND o.updated_at=l.updated_at AND o.current_round=1
                  AND o.status=CASE WHEN o.expires_at<=l.updated_at THEN 'EXPIRED' ELSE 'CLOSED' END
                """, Integer.class, id)).isEqualTo(4);
        assertThat(jdbc.queryForObject("""
                SELECT count(DISTINCT (o.id, e.payload->>'recipientId')) FROM offers o JOIN outbox e ON e.aggregate_id=o.id
                WHERE o.listing_id=? AND e.event_type='OfferEnded' AND e.aggregate_version=6 AND e.aggregate_type='OFFER'
                  AND (e.payload->>'round')::int=o.current_round AND e.payload->>'action'=o.status
                  AND (e.payload->>'offerId')::uuid=o.id AND e.payload->>'reason' IS NOT NULL
                  AND ((e.payload->>'recipientId')::uuid=o.buyer_id OR
                      (o.status='EXPIRED' AND (e.payload->>'recipientId')::uuid=o.seller_id))
                """, Integer.class, id)).isEqualTo(6);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM outbox WHERE aggregate_id=? AND event_type='ListingOfflined'
                    AND aggregate_version=3 AND payload->>'reason'='SELLER'
                """, Integer.class, id)).isOne();
        api.expect(command(id, "publish", 3, "again"), 200);
        assertThat(api.expect(command(id, "unpublish", 2, key), 200)).isEqualTo(first);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM offers WHERE listing_id=? AND status LIKE 'PENDING%'",
                Integer.class, id)).isZero();
    }

    @Test
    void elapsedWithdrawalCommitsExpiryAndRequiresTheExactOwnerAndReadVersion() throws Exception {
        var id = available();
        var peer = new AuthHttp(port, json);
        peer.register();
        var token = peer.expect(peer.login(), 200).get("accessToken").asText();
        for (var action : List.of("unpublish", "mark-sold")) {
            var body = "{\"expectedReadVersion\":2}";
            api.expect(send(null, id, action, body, key), 401);
            error(send(token, id, action, body, key), 404, "NOT_FOUND", false);
            error(send(access, id, action, body), 400, "BAD_REQUEST", false);
            error(send(access, id, action, body, key, key), 400, "BAD_REQUEST", false);
            error(send(access, id, action, "{}", key), 400, "BAD_REQUEST", false);
            error(command(id, action, 1, "stale"), 409, "STALE_VERSION", false);
        }
        jdbc.update("UPDATE listings SET published_at=now()-interval '1 day',expires_at=now() WHERE id=?", id);
        result(id, "unpublish", 2, "OFFLINE");
        assertThat(jdbc.queryForObject("SELECT offline_reason FROM listings WHERE id=?", String.class, id))
                .isEqualTo("EXPIRED");
        error(command(id, "unpublish", 3, key), 409, "IDEMPOTENCY_KEY_REUSED", false);
        error(command(id, "unpublish", 3, "again"), 409, "LISTING_NOT_AVAILABLE", false);
        error(command(id, "mark-sold", 3, key), 409, "MANUAL_SALE_NOT_ALLOWED", false);
    }

    private UUID timeout(UUID id) {
        var offer = offer(id, "ACCEPTED", true);
        var trade = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO trades(id,listing_id,offer_id,buyer_id,seller_id,listing_version_no,version,amount_cents,
                    accepted_round,status,created_at,reservation_due_at,reserved_at,buyer_confirmed_at,
                    completion_due_at,ended_at,end_reason)
                SELECT ?,listing_id,id,buyer_id,seller_id,1,4,100,1,'CLOSED',now()-interval '10 days',
                    now()-interval '10 days'+interval '12 hours',now()-interval '10 days'+interval '1 hour',
                    now()-interval '8 days',now()-interval '1 day',now()-interval '1 day','COMPLETION_TIMEOUT'
                FROM offers WHERE id=?
                """, trade, offer);
        jdbc.update("""
                INSERT INTO trade_status_history(trade_id,trade_version,from_status,to_status,action,actor_type,
                        trigger_source,correlation_id,occurred_at)
                SELECT id,version,'PENDING_COMPLETION','CLOSED','TIMEOUT','SYSTEM','SCAN','fixture',ended_at
                FROM trades WHERE id=?
                """, trade);
        jdbc.update("""
                UPDATE listings SET status='OFFLINE',offline_reason='COMPLETION_TIMEOUT',read_version=3,
                    published_at=now()-interval '20 days',expires_at=NULL WHERE id=?
                """, id);
        return trade;
    }

    @Test
    void manualResolutionChangesOnlyTheListingAndDoesNotCreateACompletion() throws Exception {
        var id = available();
        var trade = timeout(id);
        var before = jdbc.queryForMap("SELECT * FROM trades WHERE id=?", trade);
        var history = jdbc.queryForList("SELECT * FROM trade_status_history WHERE trade_id=?", trade);
        result(id, "mark-sold", 3, "SOLD");
        assertThat(jdbc.queryForObject("""
                SELECT sale_source='MANUAL' AND status='SOLD' AND read_version=4 AND expiry_generation=2
                  AND content_version=1 AND offline_reason IS NULL FROM listings WHERE id=?
                """, Boolean.class, id)).isTrue();
        assertThat(jdbc.queryForMap("SELECT * FROM trades WHERE id=?", trade)).isEqualTo(before);
        assertThat(jdbc.queryForList("SELECT * FROM trade_status_history WHERE trade_id=?", trade)).isEqualTo(history);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM outbox WHERE aggregate_id=? AND aggregate_version=4
                    AND event_type='ListingChanged' AND payload->>'reason'='MANUAL'
                """, Integer.class, id)).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id=?", Integer.class, trade)).isZero();
        error(command(id, "publish", 4, key), 409, "LISTING_NOT_PUBLISHABLE", false);
    }

    @Test
    void neitherAnOfflineLabelNorAClosedTradeFromAnotherPublicationIsSufficient() throws Exception {
        var id = available();
        jdbc.update("UPDATE listings SET status='OFFLINE',offline_reason='COMPLETION_TIMEOUT',expires_at=NULL WHERE id=?", id);
        denied(id, 2);
        var trade = timeout(id);
        jdbc.update("UPDATE listings SET offline_reason='SELLER' WHERE id=?", id);
        denied(id, 3);
        jdbc.update("UPDATE listings SET offline_reason='COMPLETION_TIMEOUT',published_at=now() WHERE id=?", id);
        denied(id, 3);
        jdbc.update("UPDATE listings SET published_at=now()-interval '20 days' WHERE id=?", id);
        jdbc.update("UPDATE trades SET completion_due_at=now()+interval '1 day',ended_at=now()+interval '2 days' WHERE id=?", trade);
        denied(id, 3);
        jdbc.update("UPDATE trades SET completion_due_at=now()-interval '1 day',ended_at=now() WHERE id=?", trade);
        var later = offer(id, "ACCEPTED", false);
        jdbc.update("""
                INSERT INTO trades(id,listing_id,offer_id,buyer_id,seller_id,listing_version_no,amount_cents,accepted_round,
                    status,created_at,reservation_due_at,ended_at,end_reason)
                SELECT gen_random_uuid(),listing_id,id,buyer_id,seller_id,1,100,1,'CANCELLED',
                    now()-interval '1 hour',now()+interval '1 hour',now(),'CANCELLED' FROM offers WHERE id=?
                """, later);
        denied(id, 3);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id=?", Integer.class, id))
                .isEqualTo(2);
    }

    private void denied(UUID id, int version) throws Exception {
        error(command(id, "mark-sold", version, UUID.randomUUID().toString()), 409, "MANUAL_SALE_NOT_ALLOWED", false);
    }

    private Instant deadline(UUID id) {
        return jdbc.queryForObject("SELECT expires_at FROM listings WHERE id=?", Timestamp.class, id).toInstant();
    }

    @Test
    void onlyTheMatchingElapsedGenerationCanWinOnce() throws Exception {
        var id = available();
        var initial = deadline(id);
        var offer = offer(id, "PENDING_BUYER", true);
        assertThat(withdrawal.expireIfDue(id, 2, initial, "early")).isFalse();
        api.expect(command(id, "renew", 2, key), 200);
        assertThat(withdrawal.expireIfDue(id, 2, initial, "renewed")).isFalse();
        jdbc.update("UPDATE listings SET published_at=now()-interval '2 days',expires_at=clock_timestamp() WHERE id=?", id);
        var elapsed = deadline(id);
        assertThat(withdrawal.expireIfDue(id, 2, elapsed, "wrong-generation")).isFalse();
        assertThat(withdrawal.expireIfDue(id, 3, elapsed.plusNanos(1), "wrong-deadline")).isFalse();
        assertThat(jdbc.queryForObject("SELECT status FROM offers WHERE id=?", String.class, offer)).isEqualTo("PENDING_BUYER");
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = pool.submit(() -> withdrawal.expireIfDue(id, 3, elapsed, "expiry-a"));
            var b = pool.submit(() -> withdrawal.expireIfDue(id, 3, elapsed, "expiry-b"));
            assertThat(List.of(a.get(), b.get())).containsExactlyInAnyOrder(true, false);
        }
        assertThat(jdbc.queryForObject("SELECT status FROM offers WHERE id=?", String.class, offer)).isEqualTo("EXPIRED");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM outbox WHERE aggregate_id=? AND event_type='ListingOfflined'
                    AND aggregate_version=4 AND payload->>'reason'='EXPIRED'
                """, Integer.class, id)).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id=?", Integer.class, offer))
                .isEqualTo(2);
        api.expect(command(id, "publish", 4, key), 200);
        assertThat(withdrawal.expireIfDue(id, 3, elapsed, "republished")).isFalse();
        assertThat(jdbc.queryForObject("SELECT status FROM listings WHERE id=?", String.class, id)).isEqualTo("AVAILABLE");
    }

    @Test
    void anOfferLockCanMoveBothDeadlinesBeforeTheDecision() throws Exception {
        var id = available();
        var offer = offer(id, "PENDING_SELLER", false);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor();
             var c = jdbc.getDataSource().getConnection();
             var lock = c.prepareStatement("SELECT id FROM offers WHERE id=? FOR UPDATE")) {
            jdbc.update("""
                    WITH clock AS (UPDATE listings SET published_at=now()-interval '1 day',
                        expires_at=clock_timestamp()+interval '1 second' WHERE id=? RETURNING expires_at)
                    UPDATE offers SET expires_at=clock.expires_at FROM clock WHERE id=?
                    """, id, offer);
            c.setAutoCommit(false);
            lock.setObject(1, offer);
            lock.executeQuery().close();
            var pending = pool.submit(() -> command(id, "unpublish", 2, key));
            Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> jdbc.queryForObject("""
                    SELECT EXISTS(SELECT FROM pg_stat_activity WHERE datname=current_database()
                        AND wait_event_type='Lock' AND query LIKE '%FROM offers%FOR UPDATE%')
                    """, Boolean.class));
            Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> jdbc.queryForObject(
                    "SELECT clock_timestamp()>=expires_at FROM listings WHERE id=?", Boolean.class, id));
            c.commit();
            api.expect(pending.get(), 200);
        }
        assertThat(jdbc.queryForObject("""
                SELECT l.offline_reason='EXPIRED' AND o.status='EXPIRED' AND o.updated_at=l.updated_at
                  AND l.updated_at>=o.expires_at FROM listings l JOIN offers o ON o.listing_id=l.id WHERE o.id=?
                """, Boolean.class, offer)).isTrue();
    }

    @Test
    void lateFailureRestoresEveryOfferAndNotificationBeforeTheOriginalKeyRetries() throws Exception {
        var id = available();
        offer(id, "PENDING_SELLER", true);
        offer(id, "PENDING_BUYER", false);
        var snapshot = """
                SELECT row_to_json(l)::text, (SELECT json_agg(o ORDER BY id)::text FROM offers o WHERE listing_id=l.id),
                       (SELECT row_to_json(j)::text FROM reminder_jobs j WHERE subject_id=l.id) AS job
                FROM listings l WHERE l.id=?
                """;
        var before = jdbc.queryForMap(snapshot, id);
        jdbc.execute("""
                CREATE FUNCTION reject_withdrawal() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'withdrawal commit failure' USING ERRCODE='23514'; END; $$
                """);
        jdbc.execute("""
                CREATE CONSTRAINT TRIGGER reject_withdrawal AFTER UPDATE ON idempotency_keys
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.operation='unpublish' AND NEW.status='COMPLETED')
                EXECUTE FUNCTION reject_withdrawal()
                """);
        try {
            error(command(id, "unpublish", 2, key), 503, "DEPENDENCY_UNAVAILABLE", true);
        } finally {
            jdbc.execute("DROP TRIGGER reject_withdrawal ON idempotency_keys");
            jdbc.execute("DROP FUNCTION reject_withdrawal()");
        }
        assertThat(jdbc.queryForMap(snapshot, id)).isEqualTo(before);
        var count = """
                SELECT count(*) FROM outbox WHERE (aggregate_id=? AND event_type='ListingOfflined')
                    OR aggregate_id IN (SELECT id FROM offers WHERE listing_id=?)
                """;
        assertThat(jdbc.queryForObject(count, Integer.class, id, id)).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT status='IN_PROGRESS' AND lease_until<=clock_timestamp() AND resource_id IS NULL
                    AND response_code IS NULL AND response_body IS NULL FROM idempotency_keys
                WHERE user_id=? AND operation='unpublish' AND request_key=?
                """, Boolean.class, owner, key)).isTrue();
        result(id, "unpublish", 2, "OFFLINE");
        assertThat(jdbc.queryForObject(count, Integer.class, id, id)).isEqualTo(4);
    }

    @Test
    void reservedListingsIgnoreTheOldTimerAndRejectSellerCommands() throws Exception {
        var id = available();
        var initial = deadline(id);
        var accepted = offer(id, "ACCEPTED", false);
        jdbc.update("""
                WITH active AS (
                    INSERT INTO trades(id,listing_id,offer_id,buyer_id,seller_id,listing_version_no,amount_cents,
                        accepted_round,status,created_at,reservation_due_at,reserved_at)
                    SELECT gen_random_uuid(),listing_id,id,buyer_id,seller_id,1,100,1,'RESERVED',
                        now()-interval '1 minute',now()+interval '1 hour',now() FROM offers WHERE id=?
                    RETURNING id,listing_id
                )
                UPDATE listings SET status='RESERVED',active_trade_id=active.id,remaining_us=1000000,
                    expires_at=NULL,read_version=3 FROM active WHERE listings.id=active.listing_id
                """, accepted);
        var before = jdbc.queryForMap("SELECT * FROM listings WHERE id=?", id);
        assertThat(withdrawal.expireIfDue(id, 2, initial, "reserved")).isFalse();
        error(command(id, "unpublish", 3, key), 409, "LISTING_NOT_AVAILABLE", false);
        denied(id, 3);
        assertThat(jdbc.queryForMap("SELECT * FROM listings WHERE id=?", id)).isEqualTo(before);
    }
}
