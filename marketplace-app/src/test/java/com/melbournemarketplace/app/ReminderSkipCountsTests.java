package com.melbournemarketplace.app;

import static com.melbournemarketplace.app.ReminderSkipCounts.Path.*;
import static com.melbournemarketplace.app.ReminderSkipCounts.Reason.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import com.melbournemarketplace.app.ReminderSkipCounts.Path;
import com.melbournemarketplace.app.ReminderSkipCounts.Reason;
import com.melbournemarketplace.common.ReminderJobs;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ReminderSkipCountsTests extends ReservationHttpSupport {
    @Autowired ReminderJobs jobs;
    @Autowired ReminderDispatch dispatch;
    @Autowired EmailBatchFreezer freezer;
    @Autowired EmailDispatch email;
    @Autowired ReminderSkipCounts counts;
    @Autowired TransactionTemplate transaction;

    private long count(Path path, Reason reason) {
        return counts.snapshot().get(path).get(reason);
    }

    private UUID due() {
        return jdbc.queryForObject("""
                UPDATE reminder_jobs SET due_at=now(),next_attempt_at=now()
                WHERE subject_id=? AND node='RESERVATION_LAST_2H' RETURNING id
                """, UUID.class, trade);
    }

    @Test
    void signalOnlyCountsOnceAndDoesNotResetTheOriginalClock() {
        var before = count(SIGNAL, DEADLINE);
        var id = due();
        jdbc.update("UPDATE reminder_jobs SET valid_until=valid_until+interval '1 microsecond' WHERE id=?", id);
        var signal = jobs.find(id).orElseThrow().signal(UUID.randomUUID());
        assertThat(dispatch.deliver(signal)).isEqualTo(ReminderDispatch.Result.SKIPPED);
        assertThat(dispatch.deliver(signal)).isEqualTo(ReminderDispatch.Result.HANDLED);
        assertThat(dispatch.scan(id)).isEqualTo(ReminderDispatch.Result.HANDLED);
        assertThat(count(SIGNAL, DEADLINE)).isEqualTo(before + 1);
    }

    @Test
    void producerRetirementDoesNotCountAndOnlyOneReasonWinsOnRecheck() throws Exception {
        var before = counts.snapshot();
        var id = due();
        api.expect(confirm(buyer, request("PHONE"), fresh()), 200);
        assertThat(dispatch.scan(id)).isEqualTo(ReminderDispatch.Result.HANDLED);
        assertThat(counts.snapshot()).isEqualTo(before);
        jdbc.update("UPDATE reminder_jobs SET status='PENDING' WHERE id=?", id);
        assertThat(dispatch.scan(id)).isEqualTo(ReminderDispatch.Result.SKIPPED);
        assertThat(count(SCAN, VERSION)).isEqualTo(before.get(SCAN).get(VERSION) + 1);
        assertThat(count(SCAN, STATE)).isEqualTo(before.get(SCAN).get(STATE));
    }

    @Test
    void reminderEmailNeedsProofAndOwnershipBeforeCountingOneSkippedKey() throws Exception {
        var before = counts.snapshot();
        var id = due();
        assertThat(dispatch.scan(id)).isEqualTo(ReminderDispatch.Result.TRIGGERED);
        var notice = jdbc.queryForObject("SELECT id FROM notifications WHERE event_id=?", UUID.class, id);
        var key = freezer.freeze(notice);
        var token = email.claim(key).token();
        api.expect(confirm(buyer, request("PHONE"), fresh()), 200);
        assertThat(email.mark(key, token).outcome()).isEqualTo(EmailDispatch.Outcome.REVIEW_REQUIRED);
        assertThat(email.review(key, UUID.randomUUID()).outcome()).isEqualTo(EmailDispatch.Outcome.UNCHANGED);
        assertThat(counts.snapshot()).isEqualTo(before);
        assertThat(email.review(key, token).outcome()).isEqualTo(EmailDispatch.Outcome.SKIPPED);
        assertThat(email.review(key, token).outcome()).isEqualTo(EmailDispatch.Outcome.UNCHANGED);
        assertThat(count(EMAIL, VERSION)).isEqualTo(before.get(EMAIL).get(VERSION) + 1);
    }

    @Test
    void onlyTheCommitCallbackCanPublishAndMeterFailureCannotEscape() {
        var local = new ReminderSkipCounts();
        var initial = local.snapshot();
        transaction.executeWithoutResult(tx -> {
            ReminderSkipCounts.afterCommit(local, SIGNAL, STATE);
            assertThat(local.snapshot()).isEqualTo(initial);
            tx.setRollbackOnly();
        });
        assertThat(local.snapshot()).isEqualTo(initial);
        var broken = mock(ReminderSkipCounts.class);
        doThrow(new IllegalStateException("counter")).when(broken).increment(any(), any());
        for (var path : Path.values()) {
            transaction.executeWithoutResult(tx -> {
                ReminderSkipCounts.afterCommit(broken, path, STATE);
                ReminderSkipCounts.afterCommit(local, path, STATE);
                assertThat(local.snapshot().get(path).get(STATE)).isZero();
            });
            verify(broken).increment(path, STATE);
            assertThat(local.snapshot().get(path).get(STATE)).isOne();
        }
    }

    @Test
    void snapshotsAreFixedImmutableAndExactAfterConcurrentUpdates() {
        var local = new ReminderSkipCounts();
        var initial = local.snapshot();
        IntStream.range(0, 20_000).parallel().forEach(i -> local.increment(SCAN, ELAPSED));
        var current = local.snapshot();
        assertThat(initial.get(SCAN).get(ELAPSED)).isZero();
        assertThat(current.get(SCAN).get(ELAPSED)).isEqualTo(20_000);
        assertThat(current).hasSize(Path.values().length);
        assertThat(current.get(EMAIL)).hasSize(Reason.values().length);
        assertThatThrownBy(current::clear).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(current.get(SCAN)::clear).isInstanceOf(UnsupportedOperationException.class);
    }
}
