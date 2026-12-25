package com.melbournemarketplace.app;

import static com.melbournemarketplace.app.EmailDispatch.Outcome.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.melbournemarketplace.common.Outbox;
import com.melbournemarketplace.common.ReminderJobs;
import com.melbournemarketplace.listing.ReservationListings;
import com.melbournemarketplace.notification.ReminderNotifications;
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
    @Autowired ReminderNotifications notices;
    @Autowired Outbox events;
    @Autowired ReservationListings stocks;
    @Autowired ReminderDispatch reminders;
    @Autowired EmailBatchFreezer freezer;
    @Autowired EmailDispatch email;

    private List<String> trigger(UUID subject, String node, boolean message) {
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
    void missingProofIsNotAnInvalidation() {
        var key = trigger(trade, "RESERVATION_LAST_2H", true).getFirst();
        var token = email.claim(key).token();
        jdbc.update("""
                DELETE FROM inbox WHERE consumer='reminder-v1'
                  AND event_id=(SELECT event_id FROM notifications WHERE id=?::uuid)
                """, key);
        assertThat(email.review(key, token).outcome()).isEqualTo(INVALID);
        assertThat(email.inspect(key)).isEqualTo(new EmailDispatch.Snapshot("SENDING", 0, null));
    }

    @Test
    void aRetainedEventMustMatchTheOriginalCutoff() {
        var key = trigger(trade, "RESERVATION_LAST_2H", true).getFirst();
        var token = email.claim(key).token();
        var source = notices.route(key).orElseThrow().source();
        var job = jdbc.queryForObject("SELECT id FROM reminder_jobs WHERE subject_id=?", UUID.class, trade);
        assertThat(events.reminderDue(source, job, 1, fresh())).isOne();
        jdbc.update("""
                UPDATE outbox SET payload=jsonb_set(payload,'{validUntil}',
                   to_jsonb((payload->>'validUntil')::timestamptz+interval '1 microsecond')) WHERE event_id=?
                """, source);
        assertThat(email.review(key, token).outcome()).isEqualTo(INVALID);
        jdbc.update("""
                UPDATE outbox SET payload=jsonb_set(payload,'{validUntil}',
                   to_jsonb((payload->>'validUntil')::timestamptz-interval '1 microsecond')) WHERE event_id=?
                """, source);
        assertThat(email.review(key, token).outcome()).isEqualTo(MARKED);
    }

    @Test
    void swappingTwoRecordedEventIdsAfterRetentionDoesNotProveTheSource() throws Exception {
        var key = trigger(trade, "RESERVATION_LAST_2H", true).getFirst();
        var item = draft(valid());
        api.expect(command(item, "publish", 1, fresh()), 200);
        var other = trigger(item, "LISTING_LAST_3D", true).getFirst();
        jdbc.update("UPDATE notifications SET event_id=? WHERE id=?::uuid",
                notices.route(key).orElseThrow().source(), other);
        assertThat(email.review(other, email.claim(other).token()).outcome()).isEqualTo(INVALID);
    }

    @Test
    void eligibilityIncludesDueAndExcludesExpiryToTheMicrosecond() throws Exception {
        var item = draft(valid());
        api.expect(command(item, "publish", 1, fresh()), 200);
        var key = trigger(item, "LISTING_LAST_3D", false).getFirst();
        var notice = notices.route(key).orElseThrow();
        var job = jobs.find(notice.source()).orElseThrow();
        var check = new ReminderEmailReview.Review(notice, job, stocks.lock(item).orElseThrow(), null);
        assertThat(check.eligible(job.dueAt().minusNanos(1000))).isFalse();
        assertThat(check.eligible(job.dueAt())).isTrue();
        assertThat(check.eligible(job.dueAt().plusNanos(1000))).isTrue();
        assertThat(check.eligible(job.validUntil().minusNanos(1000))).isTrue();
        assertThat(check.eligible(job.validUntil())).isFalse();
        assertThat(check.eligible(job.validUntil().plusNanos(1000))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anotherInboxRecordInTheSameTimeRangeCannotStandInForTheOriginalTrigger(boolean legacy) throws Exception {
        var item = draft(valid());
        api.expect(command(item, "publish", 1, fresh()), 200);
        var earlier = trigger(trade, "RESERVATION_LAST_2H", true).getFirst();
        var later = trigger(item, "LISTING_LAST_3D", true).getFirst();
        if (legacy) stripTrigger(later);
        jdbc.update("UPDATE notifications SET event_id=? WHERE id=?::uuid",
                notices.route(earlier).orElseThrow().source(), later);
        assertThat(email.review(later, email.claim(later).token()).outcome()).isEqualTo(INVALID);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void previouslyTriggeredNoticesRemainUsableWithoutTheNewMetadata(boolean message) throws Exception {
        api.expect(confirm(buyer, request("PHONE"), fresh()), 200);
        var keys = trigger(trade, "RESERVED_DAY_7", message);
        assertThat(keys).hasSize(2);
        for (var key : keys) {
            stripTrigger(key);
            assertThat(email.review(key, email.claim(key).token()).outcome()).isEqualTo(MARKED);
        }
    }

    private void stripTrigger(String key) {
        jdbc.update("UPDATE notifications SET payload=payload-'jobId'-'sourceId' WHERE id=?::uuid", key);
    }
}
