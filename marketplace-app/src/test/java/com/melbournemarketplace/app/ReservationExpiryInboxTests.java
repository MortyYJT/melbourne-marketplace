package com.melbournemarketplace.app;

import static org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
import static org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus.RECONSUME_LATER;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.melbournemarketplace.common.OutboxSender;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.common.message.MessageExt;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ReservationExpiryInboxTests extends ReservationHttpSupport {
    @Autowired ReservationExpiryInbox listener;
    private final UUID event = UUID.randomUUID();

    @Test
    void enabledConsumerHandlesOnlyReservationChecksFromTheBroker(@Autowired OutboxSender sender) throws Exception {
        var check = envelope(event, 1, elapse());
        try (var fixture = new RocketFixture()) {
            fixture.start();
            new ApplicationContextRunner().withUserConfiguration(RocketReservationExpiry.class)
                    .withBean(ReservationExpiryInbox.class, () -> listener)
                    .withPropertyValues("marketplace.mq.reservation-expiry.enabled=true",
                            "marketplace.mq.name-server=" + fixture.address(), "marketplace.mq.topic=" + fixture.topic)
                    .run(context -> {
                        assertThat(context).hasSingleBean(DefaultMQPushConsumer.class);
                        var consumer = context.getBean(DefaultMQPushConsumer.class);
                        assertThat(consumer.getSubscription()).containsEntry(fixture.topic, "ReservationExpiryCheck");
                        try (var rocket = new RocketOutbox(sender, fixture.address(), fixture.topic, 120)) {
                            rocket.start();
                            var delivery = new OutboxSender.Delivery(event, "ReservationExpiryCheck", check.toString(), null);
                            assertThat(rocket.send(delivery)).isTrue();
                            for (int i = 0; i < 150 && keys() == 0; i++) Thread.sleep(100);
                            assertThat(keys()).isOne();
                            assertThat(status()).isEqualTo("EXPIRED");
                        }
                    });
        }
    }

    @Test
    void earlyDeliveryLeavesTheKeyAvailableAndTheDeadlineIntact(@Autowired ApplicationContext context) throws Exception {
        assertThat(context.getBeansOfType(DefaultMQPushConsumer.class)).isEmpty();
        var due = Instant.parse(pending.get("reservationDueAt").asText());
        var check = envelope(event, 1, due);
        assertThat(deliver(check)).isEqualTo(RECONSUME_LATER);
        assertThat(keys()).isZero();
        assertThat(jdbc.queryForObject("SELECT reservation_due_at FROM trades WHERE id=?", Timestamp.class, trade)
                .toInstant()).isEqualTo(due);
        api.expect(confirm(buyer, request("PHONE"), fresh()), 200);
        assertThat(deliver(check)).isEqualTo(CONSUME_SUCCESS);
        assertThat(keys()).isOne();
        assertThat(status()).isEqualTo("RESERVED");
    }

    @Test
    void onlyAnExactPendingVersionCanExpireOnceAcrossConsumersAndEventIds() throws Exception {
        var due = elapse();
        assertThat(deliver(envelope(UUID.randomUUID(), 2, due))).isEqualTo(CONSUME_SUCCESS);
        assertThat(deliver(envelope(UUID.randomUUID(), 1, due.minusNanos(1000)))).isEqualTo(CONSUME_SUCCESS);
        assertThat(status()).isEqualTo("PENDING_CONFIRMATION");
        jdbc.update("INSERT INTO inbox(consumer,event_id) VALUES('another-consumer',?)", event);
        var check = envelope(event, 1, due);
        assertThat(deliver(check)).isEqualTo(CONSUME_SUCCESS);
        assertThat(deliver(check)).isEqualTo(CONSUME_SUCCESS);
        assertThat(deliver(envelope(UUID.randomUUID(), 1, due))).isEqualTo(CONSUME_SUCCESS);
        assertThat(keys()).isEqualTo(2);
        assertThat(status()).isEqualTo("EXPIRED");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM trade_status_history h JOIN listings l ON l.id=?
                WHERE h.trade_id=? AND h.action='EXPIRE' AND l.active_trade_id IS NULL
                  AND l.status='AVAILABLE' AND l.read_version=4 AND l.expiry_generation=4
                """, Integer.class, listing, trade)).isOne();
    }

    @Test
    void busySellerRollsBackTheKeyUntilTheSameDeliveryCanCommit(@Autowired DataSource dataSource) throws Exception {
        var check = envelope(event, 1, elapse());
        try (var connection = dataSource.getConnection();
             var lock = connection.prepareStatement("SELECT id FROM users WHERE id=? FOR UPDATE")) {
            connection.setAutoCommit(false);
            lock.setObject(1, owner);
            try (var rows = lock.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(deliver(check)).isEqualTo(RECONSUME_LATER);
                assertThat(keys()).isZero();
                assertThat(status()).isEqualTo("PENDING_CONFIRMATION");
            }
            connection.rollback();
        }
        assertThat(deliver(check)).isEqualTo(CONSUME_SUCCESS);
        assertThat(keys()).isOne();
        assertThat(status()).isEqualTo("EXPIRED");
    }

    @Test
    void unrelatedAndMalformedDeliveriesCannotUseTheKey() throws Exception {
        var check = envelope(event, 1, elapse());
        for (var invalid : List.of(check.deepCopy().put("eventId", fresh()),
                check.deepCopy().put("eventType", "ReminderDue"), check.deepCopy().put("schemaVersion", 2),
                check.deepCopy().put("node", "RESERVATION_LAST_2H"), check.deepCopy().put("generation", 2),
                check.deepCopy().put("aggregateId", fresh()), check.deepCopy().put("dueAt", Instant.EPOCH.toString()),
                check.deepCopy().put("extra", "unexpected"))) {
            assertThat(receive(message(invalid, event.toString()))).isEqualTo(RECONSUME_LATER);
        }
        var other = message(check, event.toString());
        other.setTags("ReminderDue");
        assertThat(receive(other)).isEqualTo(RECONSUME_LATER);
        assertThat(keys()).isZero();
        assertThat(status()).isEqualTo("PENDING_CONFIRMATION");
        assertThat(deliver(check)).isEqualTo(CONSUME_SUCCESS);
        assertThat(status()).isEqualTo("EXPIRED");
    }

    private Instant elapse() {
        return jdbc.queryForObject("""
                UPDATE trades SET created_at=now()-interval '750 minutes',reservation_due_at=now()-interval '30 minutes'
                WHERE id=? RETURNING reservation_due_at
                """, Timestamp.class, trade).toInstant();
    }

    private String status() {
        return jdbc.queryForObject("SELECT status FROM trades WHERE id=?", String.class, trade);
    }

    private int keys() {
        return jdbc.queryForObject("SELECT count(*) FROM inbox WHERE event_id=?", Integer.class, event);
    }

    private ObjectNode envelope(UUID id, long version, Instant due) {
        var root = json.createObjectNode().put("eventId", id.toString()).put("eventType", "ReservationExpiryCheck")
                .put("schemaVersion", 1).put("aggregateType", "TRADE").put("aggregateId", trade.toString())
                .put("aggregateVersion", 3).put("occurredAt", Instant.EPOCH.toString()).put("correlationId", "test")
                .put("node", "RESERVATION_EXPIRE").put("generation", version).put("dueAt", due.toString());
        root.putObject("payload").put("tradeId", trade.toString()).put("listingId", listing.toString())
                .put("expectedVersion", version).put("dueAt", due.toString());
        return root;
    }

    private MessageExt message(ObjectNode check, String key) throws Exception {
        var message = new MessageExt();
        message.setTags("ReservationExpiryCheck");
        message.setKeys(key);
        message.setBody(json.writeValueAsBytes(check));
        return message;
    }

    private ConsumeConcurrentlyStatus deliver(ObjectNode check) throws Exception {
        return receive(message(check, check.get("eventId").asText()));
    }

    private ConsumeConcurrentlyStatus receive(MessageExt message) {
        return listener.consumeMessage(List.of(message), null);
    }
}
