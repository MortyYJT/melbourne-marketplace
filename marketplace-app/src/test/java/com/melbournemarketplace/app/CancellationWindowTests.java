package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.melbournemarketplace.user.CancellationRisk;
import com.melbournemarketplace.user.UserAccounts;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"marketplace.risk.cancellation-window=PT90.000001S",
                "spring.datasource.hikari.minimum-idle=1", "spring.datasource.hikari.maximum-pool-size=4"})
@DirtiesContext
class CancellationWindowTests extends ReservationHttpSupport {
    @Autowired CancellationRisk risk;
    @Autowired TransactionTemplate transactions;

    @Test
    void aNewCancellationUsesTheWriterWindowAndReplaysItsOriginalDecision() throws Exception {
        var body = json.createObjectNode().put("expectedTradeVersion", 1).put("reason", fresh());
        var path = "trades/" + trade + "/cancel";
        var result = api.expect(call(access, path, body, key), 200);
        var expiry = Instant.parse(result.required("endedAt").asText()).plusSeconds(90).plusNanos(1_000);
        var summary = api.expect(api.profile("GET", "/risk", access, null, owner), 200);
        assertThat(Instant.parse(summary.required("nextExpiryAt").asText())).isEqualTo(expiry);
        assertThat(api.expect(call(access, path, body, key), 200)).isEqualTo(result);
        assertThat(jdbc.queryForList("SELECT window_us FROM cancellation_events WHERE actor_id=?", Long.class, owner))
                .containsExactly(90_000_001L);
        assertThat(risk.countAt(owner, expiry.minusNanos(1_000)).total()).isOne();
        assertThat(risk.countAt(owner, expiry).total()).isZero();
        assertThat(risk.countAt(owner, expiry).nextExpiryAt()).isNull();
    }

    @Test
    void expiryOrderControlsClearanceEvenWithTiesAndLateRepair() throws Exception {
        var start = Instant.parse("2026-09-24T00:00:00Z");
        for (int n = 1; n <= 7; n++) {
            if (n > 1) arrange();
            var at = start.plusSeconds(n * 3600L);
            long micros = switch (n) {
                case 1 -> 5_184_000_000_000L;
                case 7 -> 4_000_001L;
                default -> 2_592_000_000_000L;
            };
            jdbc.update("""
                    INSERT INTO cancellation_events(trade_id,actor_id,actor_role,occurred_at,window_us)
                    VALUES (?,?,'SELLER',?,?)
                    """, trade, owner, Timestamp.from(at), micros);
        }
        transactions.executeWithoutResult(tx -> {
            jdbc.execute("SET LOCAL TIME ZONE 'Australia/Melbourne'");
            assertThat(risk.countAt(owner, start).total()).isZero();
            var seventh = start.plusSeconds(7 * 3600);
            assertThat(risk.countAt(owner, seventh).total()).isEqualTo(7);
            assertThat(risk.countAt(owner, seventh).nextExpiryAt()).isEqualTo(seventh.plusNanos(4_000_001_000L));
            boundary(Instant.parse("2026-10-24T02:00:00Z"), 5);
        });
        var exit = Instant.parse("2026-10-24T03:00:00Z");
        setHours(start.plusSeconds(2 * 3600), 1440);
        boundary(exit, 5);
        setHours(start.plusSeconds(4 * 3600), 719);
        boundary(exit, 4);
    }

    @Test
    void aNewSixthCancellationAtTheExactExitClosesBeforeReopening(
            @Autowired RiskPeriods periods, @Autowired UserAccounts users) throws Exception {
        var start = Instant.parse("2026-04-04T15:59:30Z");
        var exit = start.plusSeconds(90).plusNanos(1_000);
        for (int i = 0; i < 7; i++) {
            if (i > 0) arrange();
            // Isolate the risk transaction with controlled decision instants and real trade references.
            var now = i == 6 ? exit : start.plusSeconds(i);
            transactions.executeWithoutResult(tx -> {
                users.lock(owner).orElseThrow();
                periods.recordLocked(owner, trade, "SELLER", periods.lockCurrent(owner), now, "boundary");
            });
        }
        assertThat(risk.countAt(owner, exit).total()).isEqualTo(6);
        assertThat(jdbc.queryForList("""
                SELECT event_type FROM outbox WHERE aggregate_id=? AND aggregate_type='RISK'
                ORDER BY aggregate_version
                """, String.class, owner)).containsExactly("RiskFlagStarted", "RiskFlagEnded", "RiskFlagStarted");
        assertThat(jdbc.queryForList("""
                SELECT occurred_at FROM outbox WHERE aggregate_id=? AND aggregate_type='RISK'
                ORDER BY aggregate_version
                """, Timestamp.class, owner)).containsExactly(Timestamp.from(start.plusSeconds(5)),
                        Timestamp.from(exit), Timestamp.from(exit));
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM risk_flag_periods old JOIN risk_flag_periods current_period
                  ON old.user_id=current_period.user_id AND old.ended_at=current_period.started_at
                WHERE old.user_id=? AND old.ended_at=? AND current_period.ended_at IS NULL
                """, Integer.class, owner, Timestamp.from(exit))).isOne();
    }

    private void setHours(Instant at, int hours) {
        jdbc.update("UPDATE cancellation_events SET window_us=? WHERE actor_id=? AND occurred_at=?",
                hours * 3_600_000_000L, owner, Timestamp.from(at));
    }

    private void boundary(Instant at, int remaining) {
        var before = at.minusNanos(1_000);
        assertThat(risk.countAt(owner, before).total()).isEqualTo(6);
        assertThat(risk.countAt(owner, before).nextExpiryAt()).isEqualTo(at);
        assertThat(risk.countAt(owner, at).total()).isEqualTo(remaining);
        assertThat(risk.countAt(owner, at.plusNanos(1_000)).total()).isEqualTo(remaining);
        assertThat(risk.flagged(List.of(owner), before)).containsExactly(owner);
        assertThat(risk.flagged(List.of(owner), at)).isEmpty();
        assertThat(risk.sixthLatestExpiry(owner, at.plusSeconds(10_000_000))).isEqualTo(at);
    }
}
