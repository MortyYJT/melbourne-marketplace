package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.schemas=reminder_scan",
        "spring.datasource.hikari.minimum-idle=1",
        "spring.datasource.hikari.maximum-pool-size=6",
        "spring.datasource.hikari.connection-init-sql=SET search_path TO reminder_scan",
        "marketplace.reminders.scan.enabled=true",
        "marketplace.reminders.scan.interval=100ms",
        "marketplace.reminders.scan.page-size=1"
})
class ReminderScanTests extends ReservationHttpSupport {
    @Test
    void skipBusyHeadAndFindPendingFailedAndExpiredLeasesWithoutTheBroker(@Autowired DataSource source) throws Exception {
        var next = publish();
        var failed = publish();
        var expired = publish();
        jdbc.update("DELETE FROM outbox WHERE event_type='ReminderDue'");
        try (var connection = source.getConnection();
             var lock = connection.prepareStatement("SELECT id FROM listings WHERE id=? FOR UPDATE")) {
            connection.setAutoCommit(false);
            lock.setObject(1, listing);
            try (var rows = lock.executeQuery()) {
                assertThat(rows.next()).isTrue();
                jdbc.update("""
                        UPDATE reminder_jobs SET due_at=now()-interval '1 minute',next_attempt_at=NULL
                        WHERE subject_id=?
                        """, trade);
                jdbc.update("UPDATE reminder_jobs SET due_at=now(),next_attempt_at=NULL WHERE subject_id=?", next);
                jdbc.update("""
                        UPDATE reminder_jobs SET status='FAILED',due_at=now(),next_attempt_at=now() WHERE subject_id=?
                        """, failed);
                jdbc.update("""
                        UPDATE reminder_jobs SET status='PROCESSING',due_at=now(),next_attempt_at=NULL,
                        lease_owner=gen_random_uuid(),lease_until=now() WHERE subject_id=?
                        """, expired);
                await(next, failed, expired);
                assertThat(count(trade)).isZero();
            }
            connection.rollback();
        }
        await(trade);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE event_type='ReminderDue'", Integer.class)).isZero();
    }

    @Test
    void parkedFailedAndLiveOwnersRemainUntouchedUntilEligible() throws Exception {
        var parked = publish();
        var live = publish();
        var delayed = publish();
        jdbc.update("UPDATE reminder_jobs SET status='FAILED',due_at=now(),next_attempt_at=NULL WHERE subject_id=?", parked);
        jdbc.update("""
                UPDATE reminder_jobs SET status='PROCESSING',due_at=now(),next_attempt_at=NULL,
                  lease_owner=gen_random_uuid(),lease_until=now()+interval '1 hour' WHERE subject_id=?
                """, live);
        jdbc.update("""
                UPDATE reminder_jobs SET due_at=now(),next_attempt_at=now()+interval '1 hour' WHERE subject_id=?
                """, delayed);
        jdbc.update("UPDATE reminder_jobs SET due_at=now(),next_attempt_at=now() WHERE subject_id=?", trade);
        await(trade);
        assertThat(count(parked) + count(live) + count(delayed)).isZero();
        jdbc.update("UPDATE reminder_jobs SET lease_until=now() WHERE subject_id=?", live);
        jdbc.update("UPDATE reminder_jobs SET next_attempt_at=now() WHERE subject_id IN (?,?)", parked, delayed);
        await(parked, live, delayed);
    }

    private UUID publish() throws Exception {
        var item = draft(valid());
        api.expect(command(item, "publish", 1, fresh()), 200);
        return item;
    }

    private int count(UUID subject) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM reminder_jobs j JOIN notifications n ON n.event_id=j.id
                WHERE j.subject_id=? AND j.status='TRIGGERED' AND j.xmin=n.xmin
                """, Integer.class, subject);
    }

    private void await(UUID... subjects) throws Exception {
        for (var subject : subjects) {
            for (int i = 0; i < 80 && count(subject) == 0; i++) Thread.sleep(50);
            assertThat(count(subject)).isOne();
        }
    }
}
