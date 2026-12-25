package com.melbournemarketplace.app;

import static com.melbournemarketplace.app.ReminderRetirements.Cause.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.melbournemarketplace.app.ReminderRetirements.Cause;
import com.melbournemarketplace.common.ReminderJobs;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ReminderRetirementTests extends ReservationHttpSupport {
    @Autowired ReminderRetirements counts;
    @Autowired ReminderSkipCounts skips;
    @Autowired ReminderDispatch dispatch;
    @Autowired ReminderJobs jobs;
    @Autowired TransactionTemplate transaction;

    @Test
    void countsChangedRowsAcrossTheSaleAndExcludesReplays() throws Exception {
        var initial = counts.snapshot();
        var other = skips.snapshot();
        api.expect(confirm(buyer, request("PHONE"), key), 200);
        api.expect(confirm(buyer, request("PHONE"), key), 200);
        assertThat(counts.snapshot().get(RESERVATION_CONFIRMED)).isEqualTo(initial.get(RESERVATION_CONFIRMED) + 1);
        var path = "trades/" + trade + "/confirm-completion";
        api.expect(call(buyer, path, json.createObjectNode().put("expectedTradeVersion", 2), fresh()), 200);
        assertThat(counts.snapshot().get(COMPLETION_REPORTED)).isEqualTo(initial.get(COMPLETION_REPORTED) + 2);
        api.expect(call(access, path, json.createObjectNode().put("expectedTradeVersion", 3), fresh()), 200);
        assertThat(counts.snapshot().get(TRADE_COMPLETED)).isEqualTo(initial.get(TRADE_COMPLETED) + 1);
        assertThat(skips.snapshot()).isEqualTo(other);
    }

    @Test
    void committedTimeoutCountsEvenWhenTheCallerGetsAConflict() throws Exception {
        var before = counts.snapshot().get(RESERVATION_EXPIRED);
        jdbc.update("""
                UPDATE trades SET created_at=now()-interval '13 hours',reservation_due_at=now()-interval '1 hour'
                WHERE id=?
                """, trade);
        for (int i = 0; i < 2; i++) error(confirm(buyer, request("PHONE"), key), 409, "DEADLINE_PASSED", false);
        assertThat(counts.snapshot().get(RESERVATION_EXPIRED)).isEqualTo(before + 1);
    }

    @Test
    void dispatchWinnerLeavesNothingForRenewalToRetire() throws Exception {
        var id = draft(valid());
        var before = counts.snapshot();
        api.expect(command(id, "publish", 1, fresh()), 200);
        var job = jdbc.queryForObject("""
                UPDATE reminder_jobs SET due_at=now()-interval '1 second',next_attempt_at=NULL,valid_until=now()
                WHERE subject_id=? RETURNING id
                """, UUID.class, id);
        var signal = jobs.find(job).orElseThrow().signal(UUID.randomUUID());
        assertThat(dispatch.deliver(signal)).isEqualTo(ReminderDispatch.Result.SKIPPED);
        api.expect(command(id, "renew", 2, fresh()), 200);
        assertThat(counts.snapshot()).isEqualTo(before);
        api.expect(command(id, "renew", 3, fresh()), 200);
        assertThat(counts.snapshot().get(LISTING_RENEWED)).isEqualTo(before.get(LISTING_RENEWED) + 1);
    }

    @Test
    void rollbackAndMeasurementFailureCannotChangeTheOutcome() {
        var local = new ReminderRetirements();
        var initial = local.snapshot();
        transaction.executeWithoutResult(tx -> {
            local.afterCommit(LISTING_RENEWED, 2);
            assertThat(local.snapshot()).isEqualTo(initial);
            tx.setRollbackOnly();
        });
        assertThat(local.snapshot()).isEqualTo(initial);
        var broken = spy(new ReminderRetirements());
        doThrow(new IllegalStateException()).when(broken).add(LISTING_RENEWED, 1);
        transaction.executeWithoutResult(tx -> {
            broken.afterCommit(LISTING_RENEWED, 1);
            local.afterCommit(LISTING_RENEWED, 2);
            local.afterCommit(TRADE_COMPLETED, 0);
        });
        verify(broken).add(LISTING_RENEWED, 1);
        assertThat(local.snapshot()).containsEntry(LISTING_RENEWED, 2L).containsEntry(TRADE_COMPLETED, 0L);
    }

    @Test
    void concurrentRowsHaveFixedImmutableSnapshots() {
        var local = new ReminderRetirements();
        var initial = local.snapshot();
        IntStream.range(0, 10_000).parallel().forEach(i -> local.add(COMPLETION_REPORTED, 2));
        assertThat(initial).hasSize(Cause.values().length).containsEntry(COMPLETION_REPORTED, 0L);
        assertThat(local.snapshot()).containsEntry(COMPLETION_REPORTED, 20_000L);
        assertThatThrownBy(initial::clear).isInstanceOf(UnsupportedOperationException.class);
    }
}
