package com.melbournemarketplace.app;

import static com.melbournemarketplace.app.ReminderDispatch.Result.HANDLED;
import static com.melbournemarketplace.app.ReminderDispatch.Result.RETRY;
import static com.melbournemarketplace.app.ReminderDispatch.Result.SKIPPED;
import static com.melbournemarketplace.app.ReminderDispatch.Result.TRIGGERED;
import static com.melbournemarketplace.app.ReminderDispatch.Result.UNMATCHED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.melbournemarketplace.common.ReminderDue;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.TransactionSystemException;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ReminderDispatchTests extends ReservationHttpSupport {
    @Autowired ReminderDispatch dispatch;

    @Test
    void earlyOrMismatchedSignalCannotUseTheRealKey() {
        var id = job(trade, "RESERVATION_LAST_2H");
        var signal = signal(id, UUID.randomUUID());
        assertThat(dispatch.deliver(signal)).isEqualTo(RETRY);
        assertThat(inbox(signal)).isZero();
        makeDue(id);
        var ready = signal(id, signal.eventId());
        assertThat(dispatch.deliver(signal)).isEqualTo(UNMATCHED);
        assertThat(inbox(signal)).isZero();
        assertThat(dispatch.deliver(ready)).isEqualTo(TRIGGERED);
        assertThat(dispatch.deliver(ready)).isEqualTo(HANDLED);
        assertThat(dispatch.deliver(signal(id, UUID.randomUUID()))).isEqualTo(HANDLED);
        assertThat(dispatch.scan(id)).isEqualTo(HANDLED);
        assertThat(inbox(ready)).isOne();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM notifications n JOIN trades t ON t.id=n.subject_id
                JOIN email_deliveries e ON e.notification_id=n.id JOIN reminder_jobs j ON j.id=?
                JOIN inbox i ON i.event_id=n.event_id
                WHERE n.event_id=? AND n.user_id=t.buyer_id AND t.id=? AND t.status='PENDING_CONFIRMATION'
                  AND j.status='TRIGGERED' AND e.status='PENDING' AND e.batch_key IS NULL
                  AND j.xmin=n.xmin AND n.xmin=e.xmin AND i.xmin=n.xmin
                """, Integer.class, id, signal.eventId(), trade)).isOne();
        assertThat(records(trade)).isOne();
    }

    @Test
    void scanUsesTheRetainedJobIdAndDoesNotRecreateTheWake() throws Exception {
        api.expect(confirm(buyer, request("PHONE"), fresh()), 200);
        var three = job(trade, "RESERVED_DAY_3");
        var seven = job(trade, "RESERVED_DAY_7");
        jdbc.update("DELETE FROM outbox WHERE aggregate_id=? AND event_type='ReminderDue'", trade);
        for (var id : List.of(three, seven)) {
            makeDue(id);
            assertThat(dispatch.scan(id)).isEqualTo(TRIGGERED);
            assertThat(dispatch.scan(id)).isEqualTo(HANDLED);
            assertThat(jdbc.queryForObject("SELECT count(DISTINCT user_id) FROM notifications WHERE event_id=?",
                    Integer.class, id)).isEqualTo(2);
            assertThat(jdbc.queryForObject("""
                    SELECT count(*) FROM notifications n JOIN email_deliveries d ON d.notification_id=n.id
                    WHERE n.event_id=? AND d.status='PENDING'
                    """, Integer.class, id)).isEqualTo(id.equals(three) ? 0 : 2);
        }
        assertThat(records(trade)).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id=? AND event_type='ReminderDue'",
                Integer.class, trade)).isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void onlyTheOtherParticipantCanReceiveTheCompletionReminder(boolean buyerFirst) throws Exception {
        api.expect(confirm(buyer, request("PHONE"), fresh()), 200);
        api.expect(call(buyerFirst ? buyer : access, "trades/" + trade + "/confirm-completion",
                json.createObjectNode().put("expectedTradeVersion", 2), fresh()), 200);
        var id = job(trade, "COMPLETION_LAST_24H");
        makeDue(id);
        assertThat(dispatch.scan(id)).isEqualTo(TRIGGERED);
        assertThat(dispatch.scan(job(trade, "RESERVED_DAY_7"))).isEqualTo(HANDLED);
        assertThat(records(trade)).isOne();
        assertThat(jdbc.queryForObject("""
                SELECT n.user_id=CASE WHEN t.buyer_confirmed_at IS NULL THEN t.buyer_id ELSE t.seller_id END
                       AND t.version=3 AND t.status='PENDING_COMPLETION' AND e.status='PENDING'
                FROM notifications n JOIN trades t ON t.id=n.subject_id
                JOIN email_deliveries e ON e.notification_id=n.id WHERE t.id=?
                """, Boolean.class, trade)).isTrue();
    }

    @Test
    void sellerReminderUsesGenerationAndTheStoredExpiryInsteadOfReadVersion() throws Exception {
        var item = draft(valid());
        api.expect(command(item, "publish", 1, fresh()), 200);
        jdbc.update("UPDATE listings SET read_version=42 WHERE id=?", item);
        var id = job(item, "LISTING_LAST_3D");
        makeDue(id);
        assertThat(dispatch.scan(id)).isEqualTo(TRIGGERED);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM notifications n JOIN email_deliveries e ON e.notification_id=n.id
                WHERE n.subject_id=? AND n.user_id=? AND e.status='PENDING'
                """, Integer.class, item, owner)).isOne();
    }

    @Test
    void aMissingEventIdCannotFallThroughToTheScanSource() {
        var id = job(trade, "RESERVATION_LAST_2H");
        makeDue(id);
        assertThat(dispatch.deliver(signal(id, null))).isEqualTo(UNMATCHED);
        assertThat(records(trade)).isZero();
    }

    @Test
    void liveLeasesAndFutureRetryTimesDeferConsumptionWithoutTakingTheKey() {
        var id = job(trade, "RESERVATION_LAST_2H");
        makeDue(id);
        var event = signal(id, UUID.randomUUID());
        jdbc.update("""
                UPDATE reminder_jobs SET status='PROCESSING',lease_owner=?,lease_until=now()+interval '1 minute'
                WHERE id=?
                """, UUID.randomUUID(), id);
        assertThat(dispatch.deliver(event)).isEqualTo(RETRY);
        assertThat(dispatch.scan(id)).isEqualTo(RETRY);
        jdbc.update("""
                UPDATE reminder_jobs SET lease_until=now()-interval '1 minute',
                  next_attempt_at=now()+interval '1 minute' WHERE id=?
                """, id);
        assertThat(dispatch.deliver(event)).isEqualTo(RETRY);
        assertThat(inbox(event)).isZero();
        jdbc.update("UPDATE reminder_jobs SET next_attempt_at=now() WHERE id=?", id);
        assertThat(dispatch.deliver(event)).isEqualTo(TRIGGERED);
        assertThat(jdbc.queryForObject("""
                SELECT lease_owner IS NULL AND lease_until IS NULL AND next_attempt_at IS NULL
                FROM reminder_jobs WHERE id=?
                """, Boolean.class, id)).isTrue();
    }

    @Test
    void aNonRetiredJobStillRequiresTheOriginalReservationPhase() throws Exception {
        var id = job(trade, "RESERVATION_LAST_2H");
        api.expect(confirm(buyer, request("PHONE"), fresh()), 200);
        jdbc.update("UPDATE reminder_jobs SET status='PENDING' WHERE id=?", id);
        makeDue(id);
        assertThat(dispatch.scan(id)).isEqualTo(SKIPPED);
        assertThat(dispatch.scan(id)).isEqualTo(HANDLED);
        assertThat(records(trade)).isZero();
    }

    @Test
    void aDeferredEmailFailureRollsBackTheEntirePairAndInbox() throws Exception {
        api.expect(confirm(buyer, request("PHONE"), fresh()), 200);
        var id = job(trade, "RESERVED_DAY_7");
        makeDue(id);
        var event = signal(id, UUID.randomUUID());
        jdbc.execute("""
                CREATE FUNCTION fail_seller_email() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                  IF EXISTS (SELECT FROM notifications WHERE id=NEW.notification_id
                             AND user_id='%s' AND subject_id='%s') THEN
                    RAISE EXCEPTION 'test email commit failure';
                  END IF;
                  RETURN NEW;
                END $$
                """.formatted(owner, trade));
        try {
            jdbc.execute("""
                    CREATE CONSTRAINT TRIGGER reminder_failure AFTER INSERT ON email_deliveries
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION fail_seller_email()
                    """);
            assertThatThrownBy(() -> dispatch.deliver(event)).isInstanceOf(TransactionSystemException.class);
            assertThat(inbox(event)).isZero();
            assertThat(records(trade)).isZero();
            assertThat(jdbc.queryForObject("SELECT status FROM reminder_jobs WHERE id=?", String.class, id))
                    .isEqualTo("PENDING");
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS reminder_failure ON email_deliveries");
            jdbc.execute("DROP FUNCTION fail_seller_email()");
        }
        assertThat(dispatch.deliver(event)).isEqualTo(TRIGGERED);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM notifications n JOIN email_deliveries e ON e.notification_id=n.id
                JOIN reminder_jobs j ON j.id=? JOIN inbox i ON i.event_id=n.event_id
                WHERE n.event_id=? AND n.xmin=e.xmin AND n.xmin=j.xmin AND n.xmin=i.xmin
                """, Integer.class, id, event.eventId())).isEqualTo(2);
    }

    private int records(UUID subject) {
        return jdbc.queryForObject("SELECT count(*) FROM notifications WHERE subject_id=?", Integer.class, subject);
    }

    private int inbox(ReminderDue signal) {
        return jdbc.queryForObject("SELECT count(*) FROM inbox WHERE event_id=?", Integer.class, signal.eventId());
    }

    private UUID job(UUID subject, String node) {
        return jdbc.queryForObject("SELECT id FROM reminder_jobs WHERE subject_id=? AND node=?",
                UUID.class, subject, node);
    }

    private void makeDue(UUID id) {
        jdbc.update("UPDATE reminder_jobs SET due_at=now(),next_attempt_at=now() WHERE id=?", id);
    }

    private ReminderDue signal(UUID id, UUID event) {
        return jdbc.queryForObject("""
                SELECT subject_type,subject_id,node,generation,due_at,valid_until FROM reminder_jobs WHERE id=?
                """, (row, index) -> new ReminderDue(event, row.getString(1), row.getObject(2, UUID.class),
                row.getString(3), row.getLong(4), row.getTimestamp(5).toInstant(),
                row.getTimestamp(6) == null ? null : row.getTimestamp(6).toInstant()), id);
    }
}
