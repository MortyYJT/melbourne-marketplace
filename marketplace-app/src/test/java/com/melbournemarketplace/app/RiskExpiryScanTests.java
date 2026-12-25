package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "marketplace.risk.scan.enabled=true", "marketplace.risk.scan.interval=250ms"})
class RiskExpiryScanTests extends ReservationHttpSupport {
    @Test
    void timeAloneEndsTheRiskPeriodAndEmitsOneEvent() throws Exception {
        for (int i = 0; i < 6; i++) {
            if (i > 0) arrange();
            var command = json.createObjectNode().put("expectedTradeVersion", 1).put("reason", fresh());
            api.expect(call(access, "trades/" + trade + "/cancel", command, fresh()), 200);
        }
        jdbc.update("""
                UPDATE cancellation_events SET occurred_at=now()-interval '30 days'
                WHERE trade_id=(SELECT trade_id FROM cancellation_events WHERE actor_id=? ORDER BY occurred_at LIMIT 1)
                """, owner);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(jdbc.queryForObject("""
                        SELECT count(*) FROM risk_flag_periods p JOIN outbox e ON e.aggregate_id=p.user_id
                        WHERE p.user_id=? AND e.event_type='RiskFlagEnded' AND e.occurred_at=p.ended_at
                        """, Integer.class, owner)).isOne());
    }
}
