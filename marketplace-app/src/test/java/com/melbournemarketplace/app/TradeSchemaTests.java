package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TradeSchemaTests extends AppInfrastructure {
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transactions;
    private final UUID seller = UUID.randomUUID();
    private final UUID buyer = UUID.randomUUID();
    private final UUID listing = UUID.randomUUID();
    private final UUID offer = UUID.randomUUID();
    private final UUID trade = UUID.randomUUID();

    @BeforeEach
    void prepareOffer() {
        transactions.executeWithoutResult(tx -> {
            for (var user : new UUID[]{seller, buyer}) {
                jdbc.update("INSERT INTO users(id, email, display_name, password_hash) VALUES (?, ?, 'Test', 'fixture')",
                        user, user + "@example.invalid");
            }
            jdbc.update("""
                    INSERT INTO listings(id, seller_id, status, published_at, expires_at)
                    VALUES (?, ?, 'AVAILABLE', now(), now() + interval '30 days')
                    """, listing, seller);
            jdbc.update("""
                    INSERT INTO listing_versions(listing_id, version_no, price_mode, price_cents)
                    VALUES (?, 1, 'FIXED', 1200)
                    """, listing);
            submit(offer);
        });
    }

    private void submit(UUID id) {
        jdbc.update("""
                INSERT INTO offers(id, listing_id, listing_version_no, buyer_id, seller_id, current_round, status, expires_at)
                VALUES (?, ?, 1, ?, ?, 1, 'PENDING_SELLER', now() + interval '72 hours')
                """, id, listing, buyer, seller);
        jdbc.update("""
                INSERT INTO offer_rounds(offer_id, round_no, actor_id, action, amount_cents, expires_at)
                VALUES (?, 1, ?, 'SUBMIT', 1200, now() + interval '72 hours')
                """, id, buyer);
    }

    private void insertTrade(UUID id, UUID offerId) {
        jdbc.update("""
                INSERT INTO trades(id, listing_id, listing_version_no, offer_id, accepted_round, buyer_id,
                    seller_id, amount_cents, status, reservation_due_at)
                VALUES (?, ?, 1, ?, 1, ?, ?, 1200, 'PENDING_CONFIRMATION', now() + interval '12 hours')
                """, id, listing, offerId, buyer, seller);
    }

    private void accept(UUID pointer) {
        transactions.executeWithoutResult(tx -> {
            jdbc.update("""
                    UPDATE listings SET status='RESERVED', active_trade_id=?, remaining_us=600000000,
                        expires_at=NULL, read_version=read_version+1 WHERE id=?
                    """, pointer, listing);
            jdbc.update("UPDATE offers SET status='ACCEPTED', version=version+1 WHERE id=?", offer);
            insertTrade(trade, offer);
            jdbc.update("""
                    INSERT INTO trade_status_history(trade_id, trade_version, to_status, action, actor_type,
                        actor_id, trigger_source, correlation_id)
                    VALUES (?, 1, 'PENDING_CONFIRMATION', 'ACCEPT', 'SELLER', ?, 'HTTP', 'test')
                    """, trade, seller);
            jdbc.update("INSERT INTO trade_contact_grants(trade_id, owner_id, channel) VALUES (?, ?, 'PHONE')",
                    trade, seller);
            jdbc.update("""
                    INSERT INTO idempotency_keys(user_id, operation, request_key, request_hash,
                        status, resource_id, response_code, response_body, expires_at)
                    VALUES (?, 'ACCEPT', 'sample', 'hash', 'COMPLETED', ?, 201, '{}', now() + interval '1 day')
                    """, seller, trade);
            jdbc.update("""
                    INSERT INTO outbox(event_id, aggregate_type, aggregate_id, aggregate_version, event_type,
                        schema_version, payload, correlation_id, status)
                    VALUES (?, 'TRADE', ?, 1, 'ReservationCreated', 1, '{}', 'test', 'PENDING')
                    """, UUID.randomUUID(), trade);
            assertState(true);
        });
    }

    private void assertState(boolean accepted) {
        Map<String, Object> row = jdbc.queryForMap("""
                SELECT l.status AS listing, l.active_trade_id AS pointer, l.read_version, o.status AS offer,
                       (SELECT count(*) FROM trades WHERE listing_id=l.id) AS trades,
                       (SELECT count(*) FROM trade_status_history WHERE trade_id=?) AS history,
                       (SELECT count(*) FROM trade_contact_grants WHERE trade_id=?) AS grants,
                       (SELECT count(*) FROM idempotency_keys WHERE user_id=l.seller_id) AS receipts,
                       (SELECT count(*) FROM outbox WHERE aggregate_id=?) AS events
                  FROM listings l JOIN offers o ON o.listing_id=l.id WHERE l.id=? AND o.id=?
                """, trade, trade, trade, listing, offer);
        System.out.printf("Trade %s inTransaction=%s %s%n", trade,
                TransactionSynchronizationManager.isActualTransactionActive(), row);
        assertThat(row).containsEntry("listing", accepted ? "RESERVED" : "AVAILABLE")
                .containsEntry("offer", accepted ? "ACCEPTED" : "PENDING_SELLER")
                .containsEntry("read_version", accepted ? 2L : 1L);
        for (String key : new String[]{"trades", "history", "grants", "receipts", "events"}) {
            assertThat(row).containsEntry(key, accepted ? 1L : 0L);
        }
        if (!accepted) assertThat(row.get("pointer")).isNull();
    }

    @Test
    void aValidPointerCommitsTheTradeAndEverySideEffect() {
        accept(trade);
        assertState(true);
        assertThat(jdbc.queryForObject("SELECT active_trade_id FROM listings WHERE id=?", UUID.class, listing))
                .isEqualTo(trade);
    }

    @Test
    void deferredPointerFailureAtCommitRollsBackEverySideEffect() {
        assertThatThrownBy(() -> accept(UUID.randomUUID())).rootCause()
                .isInstanceOfSatisfying(SQLException.class, error -> {
                    System.out.printf("Trade %s commit failure %s %s%n", trade, error.getSQLState(), error.getMessage());
                    assertThat(error.getSQLState()).isEqualTo("23503");
                    assertThat(error.getMessage()).contains("fk_listing_active_trade");
                });
        assertState(false);
    }

    @Test
    void waitingAndActiveUniquenessAreScopedToTheListing() {
        var next = UUID.randomUUID();
        assertThatThrownBy(() -> transactions.executeWithoutResult(tx -> submit(next)))
                .isInstanceOf(DuplicateKeyException.class).hasMessageContaining("uq_waiting_offer");
        accept(trade);
        transactions.executeWithoutResult(tx -> submit(next));
        assertThatThrownBy(() -> insertTrade(UUID.randomUUID(), next))
                .isInstanceOf(DuplicateKeyException.class).hasMessageContaining("uq_active_trade_per_listing");
    }

    @Test
    void currentVersionCurrentRoundSellerAndParticipantsCannotDrift() {
        assertThatThrownBy(() -> jdbc.update("UPDATE listings SET content_version=2 WHERE id=?", listing))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE offers SET current_round=2 WHERE id=?", offer))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE offers SET buyer_id=seller_id WHERE id=?", offer))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE offers SET seller_id=?, buyer_id=? WHERE id=?", buyer, seller, offer))
                .isInstanceOf(DataIntegrityViolationException.class);
        accept(trade);
        assertThatThrownBy(() -> jdbc.update("UPDATE trades SET buyer_id=?, seller_id=? WHERE id=?", seller, buyer, trade))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE trades SET accepted_round=2 WHERE id=?", trade))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void onlyOneCompletedTradeIsPossibleEvenAfterReleasingTheActiveIndex() {
        accept(trade);
        String complete = """
                UPDATE trades SET status='COMPLETED', reserved_at=now(), buyer_confirmed_at=now(),
                    seller_confirmed_at=now(), completed_at=now(), ended_at=now(),
                    contact_until=now()+interval '168 hours', completion_due_at=now()+interval '7 days' WHERE id=?
                """;
        jdbc.update(complete, trade);
        var nextOffer = UUID.randomUUID();
        var nextTrade = UUID.randomUUID();
        transactions.executeWithoutResult(tx -> submit(nextOffer));
        insertTrade(nextTrade, nextOffer);
        assertThatThrownBy(() -> jdbc.update(complete, nextTrade))
                .isInstanceOf(DuplicateKeyException.class).hasMessageContaining("uq_completed_trade_per_listing");
    }

    @Test
    void invalidMoneyAndMissingStateReasonsAreRejected() {
        assertThatThrownBy(() -> jdbc.update("UPDATE listing_versions SET price_mode='FREE' WHERE listing_id=?", listing))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE offer_rounds SET amount_cents=-1 WHERE offer_id=?", offer))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("""
                UPDATE listings SET status='OFFLINE', expires_at=NULL, offline_reason=' ' WHERE id=?
                """, listing)).isInstanceOf(DataIntegrityViolationException.class);
        accept(trade);
        assertThatThrownBy(() -> jdbc.update("UPDATE trades SET amount_cents=-1 WHERE id=?", trade))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void confirmationAndCompletionClocksRespectTheState() {
        accept(trade);
        assertThatThrownBy(() -> jdbc.update("UPDATE trades SET status='RESERVED', reserved_at=reservation_due_at WHERE id=?", trade))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE trades SET contact_until=now() WHERE id=?", trade))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("trade_contact_deadline");
        jdbc.update("UPDATE trades SET status='RESERVED', reserved_at=clock_timestamp() WHERE id=?", trade);
        jdbc.update("""
                UPDATE trades SET status='PENDING_COMPLETION', buyer_confirmed_at=clock_timestamp(),
                    completion_due_at=clock_timestamp()+interval '7 days' WHERE id=?
                """, trade);
        assertThatThrownBy(() -> jdbc.update("""
                UPDATE trades SET status='CANCELLED', end_reason='cancel', ended_at=clock_timestamp(),
                    end_actor_id=buyer_id WHERE id=?
                """, trade)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("""
                UPDATE trades SET status='COMPLETED', completed_at=clock_timestamp(), ended_at=clock_timestamp(),
                    contact_until=now()+interval '168 hours'
                 WHERE id=?
                """, trade)).isInstanceOf(DataIntegrityViolationException.class);
        jdbc.update("""
                UPDATE trades SET status='COMPLETED', seller_confirmed_at=now(), completed_at=now(), ended_at=now(),
                    contact_until=now()+interval '168 hours'
                 WHERE id=?
                """, trade);
        assertThatThrownBy(() -> jdbc.update("UPDATE trades SET seller_confirmed_at=completion_due_at WHERE id=?", trade))
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}
