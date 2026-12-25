package com.melbournemarketplace.app;

import static com.melbournemarketplace.app.EmailDispatch.Outcome.INVALID;
import static com.melbournemarketplace.app.EmailDispatch.Outcome.MARKED;
import static com.melbournemarketplace.app.ReminderDispatch.Result.HANDLED;
import static com.melbournemarketplace.app.ReminderDispatch.Result.TRIGGERED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.melbournemarketplace.common.ReminderJobs;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.TransactionSystemException;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ReminderSourceTests extends ReservationHttpSupport {
    @Autowired ReminderJobs jobs;
    @Autowired ReminderDispatch reminders;
    @Autowired EmailBatchFreezer freezer;
    @Autowired EmailDispatch email;

    private UUID due(String node) {
        return jdbc.queryForObject("""
                UPDATE reminder_jobs SET due_at=statement_timestamp(),next_attempt_at=statement_timestamp()
                WHERE subject_id=? AND node=? RETURNING id
                """, UUID.class, trade, node);
    }

    private UUID source(UUID id) {
        return jdbc.queryForObject("SELECT trigger_source_id FROM reminder_jobs WHERE id=?", UUID.class, id);
    }

    private void held(UUID notice) {
        var key = freezer.freeze(notice);
        var token = email.claim(key).token();
        assertThat(email.review(key, token).outcome()).isEqualTo(INVALID);
        assertThat(email.inspect(key)).isEqualTo(new EmailDispatch.Snapshot("SENDING", 0, null));
        assertThat(jdbc.queryForObject("""
                SELECT last_error='CLAIMED' AND lease_owner=? FROM email_deliveries WHERE notification_id=?
                """, Boolean.class, token, notice)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aNoticeCannotReclassifyAnEventWinnerAsAScanAfterRetention(boolean legacy) {
        var id = due("RESERVATION_LAST_2H");
        var event = jobs.find(id).orElseThrow().signal(UUID.randomUUID());
        assertThat(reminders.deliver(event)).isEqualTo(TRIGGERED);
        assertThat(reminders.scan(id)).isEqualTo(HANDLED);
        jdbc.update("DELETE FROM outbox WHERE aggregate_id=? AND event_type='ReminderDue'", trade);
        var notice = jdbc.queryForObject("""
                UPDATE notifications SET event_id=?,payload=CASE WHEN ? THEN payload-'jobId'-'sourceId'
                    ELSE jsonb_set(payload,'{sourceId}',to_jsonb(?::uuid)) END
                WHERE event_id=? RETURNING id
                """, UUID.class, id, legacy, id, event.eventId());
        held(notice);
        assertThat(source(id)).isEqualTo(event.eventId());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void bothRecipientsKeepOnlyTheWinnersSourceEvenWithLateInboxEntries(boolean message) throws Exception {
        api.expect(confirm(buyer, request("PHONE"), fresh()), 200);
        var id = due("RESERVED_DAY_7");
        var job = jobs.find(id).orElseThrow();
        var first = job.signal(UUID.randomUUID());
        var late = job.signal(UUID.randomUUID());
        var winner = message ? first.eventId() : id;
        assertThat(message ? reminders.deliver(first) : reminders.scan(id)).isEqualTo(TRIGGERED);
        assertThat(source(id)).isEqualTo(winner);
        assertThat(reminders.deliver(first)).isEqualTo(HANDLED);
        assertThat(reminders.deliver(late)).isEqualTo(HANDLED);
        assertThat(reminders.scan(id)).isEqualTo(HANDLED);
        assertThat(source(id)).isEqualTo(winner);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inbox WHERE consumer='reminder-v1' AND event_id=?",
                Integer.class, late.eventId())).isOne();
        jdbc.update("DELETE FROM outbox WHERE aggregate_id=? AND event_type='ReminderDue'", trade);
        var members = jdbc.queryForList("""
                UPDATE notifications SET payload=payload-'sourceId'-'jobId' WHERE event_id=? RETURNING id
                """, UUID.class, winner);
        assertThat(members).hasSize(2);
        for (var member : members) {
            var key = freezer.freeze(member);
            assertThat(email.review(key, email.claim(key).token()).outcome()).isEqualTo(MARKED);
        }
    }

    @Test
    void missingOriginalSourceCannotAuthorizeOrInvalidateEvenAfterConfirmation() throws Exception {
        var id = due("RESERVATION_LAST_2H");
        assertThat(reminders.scan(id)).isEqualTo(TRIGGERED);
        jdbc.update("UPDATE reminder_jobs SET trigger_source_id=NULL WHERE id=?", id);
        api.expect(confirm(buyer, request("PHONE"), fresh()), 200);
        assertThat(reminders.deliver(jobs.find(id).orElseThrow().signal(UUID.randomUUID()))).isEqualTo(HANDLED);
        assertThat(source(id)).isNull();
        held(jdbc.queryForObject("SELECT id FROM notifications WHERE event_id=?", UUID.class, id));
    }

    @Test
    void rejectedPairCommitLeavesNoSourceAndAllowsAnotherWinner() throws Exception {
        api.expect(confirm(buyer, request("PHONE"), fresh()), 200);
        var id = due("RESERVED_DAY_7");
        var event = jobs.find(id).orElseThrow().signal(UUID.randomUUID());
        jdbc.execute("""
                CREATE FUNCTION reject_pair() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF NEW.event_id='%s' AND (SELECT count(*) FROM notifications WHERE event_id=NEW.event_id)=2
                    THEN RAISE EXCEPTION 'pair commit refused'; END IF;
                    RETURN NEW;
                END $$
                """.formatted(event.eventId()));
        try {
            jdbc.execute("""
                    CREATE CONSTRAINT TRIGGER reject_pair AFTER INSERT ON notifications
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION reject_pair()
                    """);
            assertThatThrownBy(() -> reminders.deliver(event)).isInstanceOf(TransactionSystemException.class);
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS reject_pair ON notifications");
            jdbc.execute("DROP FUNCTION reject_pair()");
        }
        assertThat(source(id)).isNull();
        assertThat(jobs.find(id).orElseThrow().status()).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inbox WHERE event_id=?", Integer.class, event.eventId())).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notifications WHERE subject_id=?", Integer.class, trade)).isZero();
        assertThat(reminders.scan(id)).isEqualTo(TRIGGERED);
        assertThat(reminders.deliver(event)).isEqualTo(HANDLED);
        assertThat(source(id)).isEqualTo(id);
    }

    @Test
    void v9TriggeredJobsKeepTheirHistoryWithoutInferredSources() {
        var old = Flyway.configure().dataSource(jdbc.getDataSource()).schemas("source_v9").target("9").load();
        assertThat(old.migrate().migrationsExecuted).isEqualTo(9);
        jdbc.update("""
                INSERT INTO source_v9.reminder_jobs(id,subject_type,subject_id,node,generation,status,due_at)
                VALUES (gen_random_uuid(),'TRADE',?,'RESERVED_DAY_7',2,'TRIGGERED',now())
                """, trade);
        String history = "SELECT (to_jsonb(j)-'trigger_source_id')::text FROM source_v9.reminder_jobs j";
        var original = jdbc.queryForObject(history, String.class);
        var latest = Flyway.configure().dataSource(jdbc.getDataSource()).schemas("source_v9").load();
        assertThat(latest.migrate().migrationsExecuted).isOne();
        assertThat(latest.migrate().migrationsExecuted).isZero();
        assertThat(jdbc.queryForObject(history, String.class)).isEqualTo(original);
        assertThat(jdbc.queryForObject("SELECT trigger_source_id FROM source_v9.reminder_jobs", UUID.class)).isNull();
    }
}
