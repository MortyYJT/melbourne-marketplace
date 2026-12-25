package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
class ContactDeadlineUpgradeTests extends AppInfrastructure {
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transactions;

    @Test
    void upgradeKeepsBothExistingClocksAndBackfillsElapsedHoursAcrossDst() {
        var previous = Flyway.configure().dataSource(jdbc.getDataSource()).schemas("contact_v7").target("7").load();
        assertThat(previous.migrate().migrationsExecuted).isEqualTo(7);
        var autumn = Instant.parse("2026-04-01T12:34:56.123456Z");
        var spring = Instant.parse("2026-10-01T12:34:56.654321Z");
        seed(autumn);
        seed(spring);
        var before = jdbc.queryForList("SELECT to_jsonb(t)::text FROM contact_v7.trades t ORDER BY id", String.class);
        var current = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .initSql("SET TIME ZONE 'Australia/Melbourne'").schemas("contact_v7").load();
        assertThat(current.migrate().migrationsExecuted).isEqualTo(2);
        assertThat(current.migrate().migrationsExecuted).isZero();
        assertThat(jdbc.queryForList("""
                SELECT (to_jsonb(t)-'contact_until')::text FROM contact_v7.trades t ORDER BY id
                """, String.class)).isEqualTo(before);
        assertThat(jdbc.queryForList("SELECT contact_until FROM contact_v7.trades ORDER BY completed_at", Timestamp.class))
                .containsExactly(Timestamp.from(autumn.plus(Duration.ofHours(168))),
                        Timestamp.from(spring.plus(Duration.ofHours(168))));
        for (var expression : new String[]{"NULL", "completed_at", "completed_at-interval '1 microsecond'"}) {
            assertThatThrownBy(() -> jdbc.update("UPDATE contact_v7.trades SET contact_until=" + expression))
                    .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("trade_contact_deadline");
        }
    }

    private void seed(Instant completedAt) {
        var seller = UUID.randomUUID();
        var buyer = UUID.randomUUID();
        var listing = UUID.randomUUID();
        var offer = UUID.randomUUID();
        transactions.executeWithoutResult(tx -> {
            jdbc.execute("SET LOCAL search_path TO contact_v7");
            for (var user : new UUID[]{buyer, seller}) {
                jdbc.update("INSERT INTO users(id,email,password_hash,display_name) VALUES (?,?,'fixture','Test')",
                        user, user + "@example.invalid");
            }
            jdbc.update("INSERT INTO listings(id,seller_id,status,sale_source) VALUES (?,?,'SOLD','TRADE')", listing, seller);
            jdbc.update("INSERT INTO listing_versions(listing_id,version_no,price_mode,price_cents) VALUES (?,1,'FIXED',100)",
                    listing);
            jdbc.update("""
                    INSERT INTO offers(id,listing_id,listing_version_no,buyer_id,seller_id,status,expires_at)
                    VALUES (?,?,1,?,?,'ACCEPTED',now()+interval '72 hours')
                    """, offer, listing, buyer, seller);
            jdbc.update("""
                    INSERT INTO offer_rounds(offer_id,actor_id,round_no,action,amount_cents,expires_at)
                    VALUES (?,?,1,'SUBMIT',100,now()+interval '72 hours')
                    """, offer, buyer);
            jdbc.update("""
                    INSERT INTO trades(id,listing_id,offer_id,buyer_id,seller_id,listing_version_no,amount_cents,
                      accepted_round,version,status,created_at,reservation_due_at,reserved_at,buyer_confirmed_at,
                      seller_confirmed_at,completion_due_at,completed_at,ended_at)
                    SELECT gen_random_uuid(),?,?,?,?,1,100,1,4,'COMPLETED',sale-interval '4 hours',sale+interval '8 hours',
                      sale-interval '3 hours',sale-interval '2 hours',sale,sale+interval '166 hours',sale,sale
                    FROM (SELECT ?::timestamptz AS sale) input
                    """, listing, offer, buyer, seller, Timestamp.from(completedAt));
        });
    }
}
