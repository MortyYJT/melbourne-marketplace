package com.melbournemarketplace.app;

import static com.melbournemarketplace.app.EmailDispatch.Outcome.*;
import static com.melbournemarketplace.app.EmailDispatch.Verdict.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.melbournemarketplace.app.EmailDispatch.Proof;
import com.melbournemarketplace.notification.EmailDeliveries;
import com.melbournemarketplace.notification.EmailDeliveries.Candidate;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class EmailDispatchTests extends DraftHttpSupport {
    @Autowired EmailBatchFreezer freezer;
    @Autowired EmailDispatch dispatch;
    @Autowired EmailDeliveries deliveries;
    final UUID listing = UUID.randomUUID();

    private UUID task(String type) {
        var notice = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO notifications(id,user_id,event_id,subject_id,business_key,type,created_at,payload)
                VALUES (?,?,gen_random_uuid(),gen_random_uuid(),?,?,'2025-01-01T00:00:00Z',
                        jsonb_build_object('listingId',?::uuid,'windowMicros',120000000))
                """, notice, owner, notice.toString(), type, listing);
        jdbc.update("""
                INSERT INTO email_deliveries(id,notification_id,status,next_attempt_at)
                VALUES (gen_random_uuid(),?,'PENDING','2025-01-01T00:02:00Z')
                """, notice);
        return notice;
    }

    private String pair() {
        var a = task("N01");
        var b = task("N01");
        var key = freezer.freeze(b);
        assertThat(freezer.members(key)).containsExactlyInAnyOrder(a, b);
        return key;
    }

    private void expire(String key) {
        jdbc.update("UPDATE email_deliveries SET lease_until=statement_timestamp() WHERE batch_key=?", key);
    }

    @Test
    void anUnstartedLeaseCanBeRecoveredButAStartedOneRequiresProof() {
        var key = pair();
        var claim = dispatch.claim(key);
        assertThat(claim.outcome()).isEqualTo(CLAIMED);
        assertThat(claim.attempts()).isZero();
        assertThat(dispatch.claim(key).outcome()).isEqualTo(UNCHANGED);
        expire(key);
        assertThat(dispatch.recover(key).outcome()).isEqualTo(RECOVERED);
        var next = dispatch.claim(key);
        assertThat(next.token()).isNotNull().isNotEqualTo(claim.token());
        assertThat(dispatch.mark(key, claim.token()).outcome()).isEqualTo(UNCHANGED);
        assertThat(dispatch.mark(key, next.token()).outcome()).isEqualTo(MARKED);
        assertThat(dispatch.mark(key, next.token()).outcome()).isEqualTo(UNCHANGED);
        expire(key);
        var acceptance = new Proof(key, 1, ACCEPTED, UUID.randomUUID());
        assertThat(dispatch.finish(key, next.token(), acceptance).outcome()).isEqualTo(UNCHANGED);
        assertThat(dispatch.recover(key).outcome()).isEqualTo(UNKNOWN);
        assertThat(dispatch.skip(key, next.token()).outcome()).isEqualTo(UNCHANGED);
        assertThat(dispatch.claim(key).outcome()).isEqualTo(UNCHANGED);
        assertThat(dispatch.reconcile(key, List.of(acceptance)).outcome()).isEqualTo(SENT);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM email_deliveries WHERE batch_key=? AND status='SENT' AND provider_id=?
                   AND attempts=1 AND sent_at IS NOT NULL AND lease_owner IS NULL AND last_error IS NULL
                """, Integer.class, key, acceptance.reference().toString())).isEqualTo(2);
    }

    @Test
    void evidenceMustBeUnambiguousAndBoundToThisKeyAndAttempt() {
        var key = pair();
        var token = dispatch.claim(key).token();
        assertThat(dispatch.mark(key, token).attempts()).isOne();
        assertThat(dispatch.finish(key, token, new Proof(key, 1, UNCERTAIN, null)).outcome()).isEqualTo(UNKNOWN);
        var absent = new Proof(key, 1, TRANSIENT_REFUSAL, null);
        var accepted = new Proof(key, 1, ACCEPTED, UUID.randomUUID());
        assertThat(dispatch.reconcile(key, List.of(accepted, absent)).outcome()).isEqualTo(UNCHANGED);
        assertThat(dispatch.reconcile(key, List.of(new Proof("other", 1, ACCEPTED, UUID.randomUUID()))).outcome())
                .isEqualTo(UNCHANGED);
        assertThat(dispatch.reconcile(key, List.of()).outcome()).isEqualTo(UNCHANGED);
        assertThat(dispatch.reconcile(key, List.of(absent)).outcome()).isEqualTo(RETRY);
        assertThat(dispatch.claim(key).outcome()).isEqualTo(UNCHANGED);
        jdbc.update("UPDATE email_deliveries SET next_attempt_at=statement_timestamp() WHERE batch_key=?", key);
        token = dispatch.claim(key).token();
        assertThat(dispatch.mark(key, token).attempts()).isEqualTo(2);
        assertThat(dispatch.finish(key, token, new Proof(key, 2, UNCERTAIN, null)).outcome()).isEqualTo(UNKNOWN);
        assertThat(dispatch.reconcile(key, List.of(absent)).outcome()).isEqualTo(UNCHANGED);
    }

    @Test
    void unreviewedRemindersCannotReachHandoffOrConsumeAnAttempt() {
        for (var node : List.of("RESERVATION_LAST_2H", "RESERVED_DAY_7", "COMPLETION_LAST_24H", "LISTING_LAST_3D")) {
            var key = freezer.freeze(task(node));
            var token = dispatch.claim(key).token();
            assertThat(dispatch.mark(key, token).outcome()).isEqualTo(REVIEW_REQUIRED);
            assertThat(dispatch.skip(key, token).outcome()).isEqualTo(SKIPPED);
            assertThat(dispatch.inspect(key).attempts()).isZero();
        }
    }

    @Test
    void inconsistentStateOrUnknownTypeFailsClosed() {
        var key = pair();
        jdbc.update("UPDATE email_deliveries SET attempts=1 WHERE notification_id=?", freezer.members(key).getFirst());
        assertThat(dispatch.claim(key).outcome()).isEqualTo(INVALID);
        assertThat(dispatch.claim(freezer.freeze(task("N03"))).outcome()).isEqualTo(INVALID);
        assertThat(dispatch.claim(freezer.freeze(task("UNRECOGNIZED"))).outcome()).isEqualTo(INVALID);
    }

    @Test
    void candidatePagesCountKeysAndUseSeparateClocks() {
        var group = pair();
        var single = freezer.freeze(task("N08"));
        var due = Instant.parse("2001-01-01T00:00:00.000001Z");
        jdbc.update("UPDATE email_deliveries SET next_attempt_at=? WHERE batch_key IN (?,?)",
                java.sql.Timestamp.from(due), group, single);
        var first = deliveries.due(new Candidate(due, ""), 1).getFirst();
        var second = deliveries.due(first, 1).getFirst();
        assertThat(List.of(first.key(), second.key())).containsExactlyInAnyOrder(group, single);
        for (var key : List.of(group, single)) {
            assertThat(dispatch.claim(key).outcome()).isEqualTo(CLAIMED);
            assertThat(dispatch.recover(key).outcome()).isEqualTo(UNCHANGED);
        }
        jdbc.update("UPDATE email_deliveries SET lease_until=? WHERE batch_key IN (?,?)",
                java.sql.Timestamp.from(due), group, single);
        first = deliveries.expired(new Candidate(due, ""), 1).getFirst();
        second = deliveries.expired(first, 1).getFirst();
        assertThat(List.of(first.key(), second.key())).containsExactlyInAnyOrder(group, single);
    }

    @Test
    void leaseEndsAtTheExactMicrosecond() {
        var token = UUID.randomUUID();
        var until = Instant.parse("2030-01-01T00:00:00.000001Z");
        var state = new EmailDeliveries.State("SENDING", 1, null, token, until, "HANDOFF", null, null);
        assertThat(state.ownedBy(token, until.minusNanos(1000))).isTrue();
        assertThat(state.ownedBy(token, until)).isFalse();
        assertThat(state.ownedBy(token, until.plusNanos(1000))).isFalse();
    }

    @Test
    void refusalBudgetIsSharedAndHardFailuresNeverRequeue() {
        var key = pair();
        for (int attempt = 1; attempt <= 4; attempt++) {
            var claim = dispatch.claim(key);
            assertThat(claim.outcome()).isEqualTo(CLAIMED);
            assertThat(dispatch.mark(key, claim.token()).attempts()).isEqualTo(attempt);
            var proof = new Proof(key, attempt, TRANSIENT_REFUSAL, null);
            assertThat(dispatch.finish(key, claim.token(), proof).outcome()).isEqualTo(attempt == 4 ? FAILED : RETRY);
            assertThat(dispatch.claim(key).outcome()).isEqualTo(UNCHANGED);
            if (attempt < 4) {
                assertThat(jdbc.queryForObject("""
                        SELECT count(DISTINCT next_attempt_at) FROM email_deliveries WHERE batch_key=?
                        """, Integer.class, key)).isOne();
                jdbc.update("UPDATE email_deliveries SET next_attempt_at=statement_timestamp() WHERE batch_key=?", key);
            }
        }
        assertThat(dispatch.inspect(key).attempts()).isEqualTo(4);
        var single = freezer.freeze(task("N08"));
        var token = dispatch.claim(single).token();
        assertThat(dispatch.mark(single, token).outcome()).isEqualTo(MARKED);
        assertThat(dispatch.finish(single, token, new Proof(single, 1, PERMANENT_REFUSAL, null)).outcome())
                .isEqualTo(FAILED);
        assertThat(dispatch.claim(single).outcome()).isEqualTo(UNCHANGED);
    }
}
