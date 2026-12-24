package com.melbournemarketplace.trade;

import com.melbournemarketplace.common.Ids;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TradeMigrationTests extends TradeInfrastructureTest {
    @Test
    void upgradePreservesEveryAuthorityStateAndExistingCommandReceipts() {
        var source = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        var jdbc = new JdbcTemplate(source);
        String schema = "upgrade_test";
        Flyway.configure().dataSource(source).schemas(schema).target("1").load().migrate();
        UUID seller = Ids.newId();
        for (String status : new String[]{"ELIGIBLE", "INELIGIBLE", "RESERVED", "SOLD"}) {
            jdbc.update("INSERT INTO upgrade_test.tradable_listings VALUES (?,?,?,?,17,'2026-12-01T10:00:00Z')",
                    Ids.newId(), seller, status, status.equals("RESERVED") ? Ids.newId() : null);
        }
        UUID command = UUID.randomUUID();
        jdbc.update("INSERT INTO upgrade_test.tradability_commands VALUES (?,repeat('a',64),200,'{}','2026-12-01T10:00:00Z')", command);
        var authorities = jdbc.queryForList("SELECT * FROM upgrade_test.tradable_listings ORDER BY listing_id");
        var receipts = jdbc.queryForList("SELECT * FROM upgrade_test.tradability_commands");
        var flyway = Flyway.configure().dataSource(source).schemas(schema).load();
        assertThat(flyway.migrate().migrationsExecuted).isEqualTo(3);
        assertThat(jdbc.queryForList("SELECT * FROM upgrade_test.tradable_listings ORDER BY listing_id")).isEqualTo(authorities);
        assertThat(jdbc.queryForList("SELECT * FROM upgrade_test.tradability_commands")).isEqualTo(receipts);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM upgrade_test.outbox", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM upgrade_test.inbox", Integer.class)).isZero();
        assertThat(flyway.migrate().migrationsExecuted).isZero();
    }

    @Test
    void partialIndexesAndAuditConstraintsGuardBusinessUniqueness() {
        var source = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        var jdbc = new JdbcTemplate(source);
        Flyway.configure().dataSource(source).schemas("constraints_test").load().migrate();
        UUID listing = Ids.newId(), seller = Ids.newId(), buyer = Ids.newId(), offer = Ids.newId(), trade = Ids.newId();
        jdbc.update("INSERT INTO constraints_test.tradable_listings VALUES (?,?,'ELIGIBLE',NULL,1,clock_timestamp())", listing, seller);
        String insertOffer = """
                INSERT INTO constraints_test.offers (id,listing_id,buyer_id,seller_id,amount_cents,status,version,created_at,updated_at)
                VALUES (?,?,?,?,1000,'OPEN',1,clock_timestamp(),clock_timestamp())
                """;
        jdbc.update(insertOffer, offer, listing, buyer, seller);
        assertThatThrownBy(() -> jdbc.update(insertOffer, Ids.newId(), listing, buyer, seller))
                .hasMessageContaining("one_open_offer_per_buyer_listing");
        jdbc.update("UPDATE constraints_test.offers SET status='WITHDRAWN' WHERE id=?", offer);
        jdbc.update(insertOffer, Ids.newId(), listing, buyer, seller);
        String insertTrade = """
                INSERT INTO constraints_test.trades (id,listing_id,offer_id,buyer_id,seller_id,amount_cents,status,version,payment_due_at,created_at,updated_at)
                VALUES (?,?,?,?,?,1000,'RESERVED',1,clock_timestamp()+interval '30 minutes',clock_timestamp(),clock_timestamp())
                """;
        jdbc.update(insertTrade, trade, listing, offer, buyer, seller);
        UUID otherOffer = jdbc.queryForObject("SELECT id FROM constraints_test.offers WHERE status='OPEN'", UUID.class);
        assertThatThrownBy(() -> jdbc.update(insertTrade, Ids.newId(), listing, otherOffer, buyer, seller))
                .hasMessageContaining("one_active_trade_per_listing");
        jdbc.update("UPDATE constraints_test.trades SET status='CANCELLED',cancellation_reason='BUYER_CANCELLED',cancelled_at=clock_timestamp() WHERE id=?", trade);
        jdbc.update(insertTrade, Ids.newId(), listing, otherOffer, buyer, seller);
        UUID payment = Ids.newId();
        jdbc.update("INSERT INTO constraints_test.simulated_payments VALUES (?,?,1000,'AUD',clock_timestamp())", payment, trade);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO constraints_test.simulated_payments VALUES (?,?,1000,'AUD',clock_timestamp())", Ids.newId(), trade))
                .hasMessageContaining("unique");
        jdbc.update("INSERT INTO constraints_test.simulated_refunds VALUES (?,?,?,1000,'AUD',clock_timestamp())", Ids.newId(), trade, payment);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO constraints_test.simulated_refunds VALUES (?,?,?,1000,'AUD',clock_timestamp())", Ids.newId(), trade, payment))
                .hasMessageContaining("unique");
        assertThatThrownBy(() -> jdbc.update("UPDATE constraints_test.offers SET amount_cents=-1 WHERE id=?", offer))
                .hasMessageContaining("check constraint");
    }
}
