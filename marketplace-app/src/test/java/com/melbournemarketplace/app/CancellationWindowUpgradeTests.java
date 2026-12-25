package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.melbournemarketplace.user.CancellationRisk;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CancellationWindowUpgradeTests extends AppInfrastructure {
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transactions;
    @Autowired CancellationRisk risk;

    @Test
    void v8RowsKeepTheirInstantsAndExpireAfter720ElapsedHoursAcrossBothDstChanges() {
        var old = Flyway.configure().dataSource(jdbc.getDataSource()).schemas("risk_v8").target("8").load();
        assertThat(old.migrate().migrationsExecuted).isEqualTo(8);
        var autumn = seed(Instant.parse("2026-04-01T03:00:00.123456Z"));
        var spring = seed(Instant.parse("2026-09-24T03:00:00.654321Z"));
        String history = "SELECT to_jsonb(p)::text FROM risk_v8.risk_flag_periods p ORDER BY id";
        String events = "SELECT (to_jsonb(c)-'window_us')::text FROM risk_v8.cancellation_events c ORDER BY trade_id";
        var original = jdbc.queryForList(events, String.class);
        var periods = jdbc.queryForList(history, String.class);
        var latest = Flyway.configure().dataSource(jdbc.getDataSource()).schemas("risk_v8").load();
        assertThat(latest.migrate().migrationsExecuted).isEqualTo(2);
        assertThat(latest.migrate().migrationsExecuted).isZero();
        assertThat(jdbc.queryForList(events, String.class)).isEqualTo(original);
        assertThat(jdbc.queryForList(history, String.class)).isEqualTo(periods);
        assertThat(jdbc.queryForList("SELECT window_us FROM risk_v8.cancellation_events", Long.class))
                .hasSize(12).containsOnly(2_592_000_000_000L);
        transactions.executeWithoutResult(tx -> {
            jdbc.execute("SET LOCAL search_path TO risk_v8");
            jdbc.execute("SET LOCAL TIME ZONE 'Australia/Melbourne'");
            for (var actor : new UUID[]{autumn, spring}) {
                var at = jdbc.queryForObject("SELECT min(occurred_at) FROM cancellation_events WHERE actor_id=?",
                        Timestamp.class, actor).toInstant();
                var expiry = at.plus(Duration.ofHours(720));
                assertThat(risk.countAt(actor, at).nextExpiryAt()).isEqualTo(expiry);
                assertThat(risk.countAt(actor, expiry.minusNanos(1_000)).total()).isEqualTo(6);
                assertThat(risk.countAt(actor, expiry).total()).isZero();
            }
        });
        for (var invalid : new String[]{"NULL", "0", "-1", "9007199254740993"}) {
            assertThatThrownBy(() -> jdbc.update("UPDATE risk_v8.cancellation_events SET window_us=" + invalid))
                    .isInstanceOf(DataIntegrityViolationException.class);
        }
    }

    private UUID seed(Instant at) {
        var seller = UUID.randomUUID();
        var buyer = UUID.randomUUID();
        var listing = UUID.randomUUID();
        transactions.executeWithoutResult(tx -> {
            jdbc.execute("SET LOCAL search_path TO risk_v8");
            for (var actor : new UUID[]{seller, buyer}) {
                jdbc.update("INSERT INTO users(id,email,password_hash,display_name) VALUES (?,?,'fixture','Test')",
                        actor, actor + "@example.invalid");
            }
            jdbc.update("INSERT INTO listings(id,seller_id,status) VALUES (?,?,'DRAFT')", listing, seller);
            jdbc.update("INSERT INTO listing_versions(listing_id,version_no) VALUES (?,1)", listing);
            jdbc.update("""
                    WITH accepted AS (
                        INSERT INTO offers(id,listing_id,listing_version_no,buyer_id,seller_id,status,created_at,expires_at)
                        SELECT gen_random_uuid(),?,1,?,?,'ACCEPTED',at-interval '2 hours',at+interval '1 hour'
                        FROM generate_series(1,6), (SELECT ?::timestamptz AS at) input RETURNING *
                    ), rounds AS (
                        INSERT INTO offer_rounds(offer_id,actor_id,round_no,action,amount_cents,occurred_at,expires_at)
                        SELECT id,buyer_id,1,'SUBMIT',50,created_at,expires_at FROM accepted RETURNING offer_id
                    ), cancelled AS (
                        INSERT INTO trades(id,listing_id,offer_id,buyer_id,seller_id,end_actor_id,listing_version_no,
                            amount_cents,accepted_round,status,end_reason,created_at,reservation_due_at,ended_at)
                        SELECT gen_random_uuid(),a.listing_id,a.id,a.buyer_id,a.seller_id,a.seller_id,1,50,1,
                            'CANCELLED','SELLER_CANCELLED',a.created_at,a.created_at+interval '12 hours',?
                        FROM accepted a JOIN rounds r ON r.offer_id=a.id RETURNING id,seller_id,ended_at
                    )
                    INSERT INTO cancellation_events SELECT id,seller_id,'SELLER',ended_at FROM cancelled
                    """, listing, buyer, seller, Timestamp.from(at), Timestamp.from(at));
            jdbc.update("""
                    INSERT INTO risk_flag_periods(id,user_id,started_at,trigger_count,threshold)
                    VALUES(gen_random_uuid(),?,?,6,6)
                    """, seller, Timestamp.from(at));
        });
        return seller;
    }
}
