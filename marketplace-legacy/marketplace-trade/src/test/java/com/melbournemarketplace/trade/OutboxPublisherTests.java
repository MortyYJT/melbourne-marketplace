package com.melbournemarketplace.trade;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest
class OutboxPublisherTests extends TradeInfrastructureTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;

    @org.junit.jupiter.api.BeforeEach void clearOutbox() { jdbc.update("DELETE FROM outbox"); }

    UUID pending() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO outbox(event_id,aggregate_type,aggregate_id,aggregate_version,event_type,schema_version,payload,occurred_at,correlation_id) VALUES (?,'Trade',?,1,'TradeReserved',1,'{}',clock_timestamp(),'test')", id, id);
        return id;
    }
    @Test void sendsPendingAndRetriesFailureWithoutChangingEventId() {
        UUID id = pending();
        var publisher = new OutboxPublisher(jdbc, transactions, event -> { throw new IllegalStateException("broker down"); });
        publisher.poll();
        assertThat(jdbc.queryForObject("SELECT status FROM outbox WHERE event_id=?", String.class,id)).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT next_attempt_at>clock_timestamp() FROM outbox WHERE event_id=?", Boolean.class,id)).isTrue();
        jdbc.update("UPDATE outbox SET next_attempt_at=clock_timestamp() WHERE event_id=?",id);
        new OutboxPublisher(jdbc,transactions,event -> assertThat(event.eventId()).isEqualTo(id)).poll();
        assertThat(jdbc.queryForObject("SELECT status FROM outbox WHERE event_id=?",String.class,id)).isEqualTo("SENT");
    }
    @Test void expiredLeaseIsReclaimedAndOldOwnerCannotFinish() {
        UUID id=pending();
        jdbc.update("UPDATE outbox SET status='SENDING',lease_owner='dead',lease_until=clock_timestamp()-interval '1 second' WHERE event_id=?",id);
        new OutboxPublisher(jdbc,transactions,event -> {}).poll();
        assertThat(jdbc.queryForObject("SELECT status FROM outbox WHERE event_id=?",String.class,id)).isEqualTo("SENT");
    }

    @Test void failedRowsAreTerminalAfterTenAttemptsAndFencedOwnersCannotMarkSent() {
        UUID id=pending();
        jdbc.update("UPDATE outbox SET attempts=9 WHERE event_id=?",id);
        new OutboxPublisher(jdbc,transactions,event -> { throw new IllegalStateException("down"); }).poll();
        assertThat(jdbc.queryForObject("SELECT status FROM outbox WHERE event_id=?",String.class,id)).isEqualTo("FAILED");
        jdbc.update("DELETE FROM outbox");
        UUID fenced=pending();
        new OutboxPublisher(jdbc,transactions,event -> jdbc.update("UPDATE outbox SET lease_owner='new-owner' WHERE event_id=?",event.eventId())).poll();
        assertThat(jdbc.queryForObject("SELECT status FROM outbox WHERE event_id=?",String.class,fenced)).isEqualTo("SENDING");
    }
    @Test void lockedRowsAreSkippedRatherThanBlockingAnotherPublisher() throws Exception {
        UUID locked=pending(),free=pending();
        try(var connection=jdbc.getDataSource().getConnection()) {
            connection.setAutoCommit(false);
            try(var statement=connection.prepareStatement("SELECT event_id FROM outbox WHERE event_id=? FOR UPDATE")) {
                statement.setObject(1,locked);statement.executeQuery();
                new OutboxPublisher(jdbc,transactions,event -> assertThat(event.eventId()).isEqualTo(free)).poll();
                assertThat(jdbc.queryForObject("SELECT status FROM outbox WHERE event_id=?",String.class,free)).isEqualTo("SENT");
            } finally {connection.rollback();}
        }
    }
}
