package com.melbournemarketplace.app;

import static com.melbournemarketplace.app.EmailDispatch.Outcome.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.melbournemarketplace.common.ReminderJobs;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ReminderEmailTests extends ReservationHttpSupport {
    @Autowired ReminderJobs jobs;
    @Autowired ReminderDispatch reminders;
    @Autowired EmailBatchFreezer freezer;
    @Autowired EmailDispatch email;

    private List<String> trigger(UUID subject, String node, boolean message) throws Exception {
        var job = jdbc.queryForObject("""
                UPDATE reminder_jobs SET due_at=statement_timestamp(),next_attempt_at=statement_timestamp()
                WHERE subject_id=? AND node=? RETURNING id
                """, UUID.class, subject, node);
        var event = UUID.randomUUID();
        jdbc.update("DELETE FROM outbox WHERE aggregate_id=? AND event_type='ReminderDue'", subject);
        var result = message ? reminders.deliver(jobs.find(job).orElseThrow().signal(event)) : reminders.scan(job);
        assertThat(result).isEqualTo(ReminderDispatch.Result.TRIGGERED);
        return jdbc.queryForList("""
                SELECT n.id FROM notifications n JOIN email_deliveries d ON d.notification_id=n.id
                WHERE n.event_id=? ORDER BY n.id
                """, UUID.class, message ? event : job).stream().map(freezer::freeze).toList();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void bothSourcesCanAuthorizeAPendingBuyerAfterOutboxRetention(boolean message) throws Exception {
        var key = trigger(trade, "RESERVATION_LAST_2H", message).getFirst();
        var token = email.claim(key).token();
        assertThat(email.mark(key, token).outcome()).isEqualTo(REVIEW_REQUIRED);
        assertThat(email.review(key, token).outcome()).isEqualTo(MARKED);
        assertThat(email.review(key, token).outcome()).isEqualTo(UNCHANGED);
        api.expect(confirm(buyer, request("PHONE"), fresh()), 200);
        assertThat(email.finish(key, token, null).outcome()).isEqualTo(UNKNOWN);
        assertThat(email.review(key, token).outcome()).isEqualTo(UNCHANGED);
    }

    @Test
    void firstReportInvalidatesBothSeventhDayTasksButAllowsTheOtherParticipantReminder() throws Exception {
        api.expect(confirm(buyer, request("PHONE"), fresh()), 200);
        assertThat(trigger(trade, "RESERVED_DAY_3", false)).isEmpty();
        var keys = trigger(trade, "RESERVED_DAY_7", false);
        assertThat(keys).hasSize(2);
        api.expect(call(buyer, "trades/" + trade + "/confirm-completion",
                json.createObjectNode().put("expectedTradeVersion", 2), fresh()), 200);
        for (var key : keys) {
            var change = email.review(key, email.claim(key).token());
            assertThat(change.outcome()).isEqualTo(SKIPPED);
            assertThat(change.attempts()).isZero();
        }
        var key = trigger(trade, "COMPLETION_LAST_24H", true).getFirst();
        assertThat(email.review(key, email.claim(key).token()).outcome()).isEqualTo(MARKED);
    }

    @Test
    void renewalDoesNotRetargetAnAlreadyTriggeredEmail() throws Exception {
        var item = draft(valid());
        api.expect(command(item, "publish", 1, fresh()), 200);
        var key = trigger(item, "LISTING_LAST_3D", false).getFirst();
        var token = email.claim(key).token();
        api.expect(command(item, "renew", 2, fresh()), 200);
        assertThat(email.review(key, token).outcome()).isEqualTo(SKIPPED);
    }

    @Test
    void missingProofIsNotAnInvalidation() throws Exception {
        var key = trigger(trade, "RESERVATION_LAST_2H", true).getFirst();
        var token = email.claim(key).token();
        jdbc.update("""
                DELETE FROM inbox WHERE consumer='reminder-v1'
                  AND event_id=(SELECT event_id FROM notifications WHERE id=?::uuid)
                """, key);
        assertThat(email.review(key, token).outcome()).isEqualTo(INVALID);
        assertThat(email.inspect(key)).isEqualTo(new EmailDispatch.Snapshot("SENDING", 0, null));
    }
}
