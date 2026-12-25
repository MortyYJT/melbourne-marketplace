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
        "spring.flyway.schemas=immediate_scan",
        "spring.datasource.hikari.connection-init-sql=SET search_path TO immediate_scan",
        "marketplace.notifications.scan.enabled=true",
        "marketplace.notifications.scan.interval=100ms",
        "marketplace.notifications.scan.page-size=1"
})
class ImmediateScanTests extends ReservationHttpSupport {
    @Test
    void aLateSmallIdAndInvalidHeadDoNotStarveLaterWorkOrTouchTransport(@Autowired DataSource source)
            throws Exception {
        var late = new UUID(0, 1);
        var parked = new UUID(0, 2);
        var mismatch = new UUID(0, 3);
        var valid = new UUID(0, 4);
        var template = """
                INSERT INTO outbox(event_id,aggregate_id,aggregate_type,aggregate_version,event_type,payload,
                                   correlation_id,status,attempts,last_error,occurred_at)
                SELECT ?,aggregate_id,aggregate_type,aggregate_version,event_type,%s,
                       correlation_id,'FAILED',4,?,occurred_at FROM outbox
                WHERE aggregate_id=? AND event_type='ReservationCreated' ORDER BY event_id DESC LIMIT 1
                """;
        var copy = template.formatted("payload");
        try (var connection = source.getConnection(); var insert = connection.prepareStatement(copy)) {
            connection.setAutoCommit(false);
            insert.setObject(1, late);
            insert.setString(2, "RETRY_EXHAUSTED");
            insert.setObject(3, trade);
            assertThat(insert.executeUpdate()).isOne();
            jdbc.update(copy, parked, "INVALID_ENVELOPE", trade);
            jdbc.update(template.formatted("payload-'tradeId'"), mismatch, "RETRY_EXHAUSTED", trade);
            jdbc.update(copy, valid, "RETRY_EXHAUSTED", trade);
            await(valid);
            connection.commit();
        }
        await(late);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM inbox WHERE consumer='immediate-v1' AND event_id IN (?,?)
                """, Integer.class, parked, mismatch)).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM outbox WHERE event_id IN (?,?,?,?) AND status='FAILED' AND attempts=4
                """, Integer.class, late, parked, mismatch, valid)).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notifications WHERE subject_id=? AND type='N08'",
                Integer.class, trade)).isOne();
    }

    private void await(UUID id) throws InterruptedException {
        for (int i = 0; i < 50; i++) {
            if (jdbc.queryForObject("SELECT count(*) FROM inbox WHERE consumer='immediate-v1' AND event_id=?",
                    Integer.class, id) == 1) return;
            Thread.sleep(50);
        }
        throw new AssertionError("Missing recovery " + id);
    }
}
