package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.melbournemarketplace.notification.BusinessNotifications;
import com.melbournemarketplace.notification.EmailBatches;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class EmailBatchTests extends DraftHttpSupport {
    @Autowired BusinessNotifications writer;
    @Autowired EmailBatchFreezer freezer;
    @Autowired EmailBatches batches;
    final UUID listing = UUID.randomUUID();

    private UUID task(String node, UUID item, String at, long micros) {
        var notice = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO notifications(id,user_id,event_id,subject_id,business_key,type,created_at,payload)
                VALUES (?,?,gen_random_uuid(),gen_random_uuid(),?,?,?::timestamptz,
                        jsonb_build_object('listingId',?::uuid,'windowMicros',?::bigint))
                """, notice, owner, notice.toString(), node, at, item, micros);
        writer.queueEmail(UUID.randomUUID(), notice);
        return notice;
    }

    private UUID offer() {
        return task("N01", listing, "2025-01-01T00:01:59.999999Z", 120_000_000);
    }

    @Test
    void freezesOnlyMatchingVisibleMembersAndNeverReopensTheirKey() {
        var first = offer();
        var second = offer();
        var atClose = task("N01", listing, "2025-01-01T00:02:00Z", 120_000_000);
        var after = task("N01", listing, "2025-01-01T00:02:00.000001Z", 120_000_000);
        var otherWidth = task("N01", listing, "2025-01-01T00:01:59Z", 60_000_000);
        var counter = task("N02", listing, "2025-01-01T00:01:59Z", 120_000_000);
        var other = task("N01", UUID.randomUUID(), "2025-01-01T00:01:59Z", 120_000_000);
        var future = task("N01", listing, "2100-01-01T00:00:00Z", 120_000_000);
        var key = freezer.freeze(first);
        assertThat(key).isNotNull();
        assertThat(freezer.members(key)).containsExactlyInAnyOrder(first, second);
        var late = offer();
        assertThat(freezer.freeze(second)).isEqualTo(key);
        assertThat(freezer.members(key)).containsExactlyInAnyOrder(first, second);
        assertThat(freezer.members(freezer.freeze(after))).containsExactlyInAnyOrder(after, atClose);
        for (var single : List.of(late, counter, other, otherWidth)) {
            assertThat(freezer.freeze(single)).isEqualTo(single.toString());
        }
        assertThat(freezer.freeze(future)).isNull();
    }

    @Test
    void aBusyMemberDefersItsEntireGroupWithoutBlockingImmediateTasks() throws Exception {
        var first = offer();
        var second = offer();
        var single = task("N08", listing, "2025-01-01T00:00:00Z", 120_000_000);
        try (var lock = jdbc.getDataSource().getConnection()) {
            lock.setAutoCommit(false);
            try (var statement = lock.prepareStatement(
                    "SELECT id FROM email_deliveries WHERE notification_id=? FOR UPDATE")) {
                statement.setObject(1, second);
                assertThat(statement.executeQuery().next()).isTrue();
                assertThat(freezer.freeze(first)).isNull();
                assertThat(freezer.freeze(single)).isEqualTo(single.toString());
                assertThat(jdbc.queryForObject("""
                        SELECT count(*) FROM email_deliveries WHERE notification_id IN (?,?) AND batch_key IS NULL
                        """, Integer.class, first, second)).isEqualTo(2);
            } finally {
                lock.rollback();
            }
        }
        assertThat(freezer.members(freezer.freeze(second))).containsExactlyInAnyOrder(first, second);
    }

    @Test
    void pagesPastTiesAndFreezesPreWindowTasksIndividually() {
        var first = offer();
        var second = offer();
        jdbc.update("""
                UPDATE notifications SET payload='{}' WHERE id IN (?,?)
                """, first, second);
        var start = new EmailBatches.Candidate(Instant.parse("2025-01-01T00:02:00Z"), new UUID(0, 0), first);
        var head = batches.due(start, 1).getFirst();
        var tail = batches.due(head, 1).getFirst();
        assertThat(List.of(head.notification(), tail.notification())).containsExactlyInAnyOrder(first, second);
        assertThat(freezer.freeze(first)).isEqualTo(first.toString());
        assertThat(freezer.freeze(second)).isEqualTo(second.toString());
        jdbc.update("UPDATE email_deliveries SET status='UNKNOWN',attempts=1 WHERE notification_id=?", first);
        assertThat(freezer.freeze(first)).isEqualTo(first.toString());
        assertThat(freezer.members(first.toString())).containsExactly(first);
    }
}
