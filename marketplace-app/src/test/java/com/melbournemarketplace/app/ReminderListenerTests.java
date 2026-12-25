package com.melbournemarketplace.app;

import static org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
import static org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus.RECONSUME_LATER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.melbournemarketplace.common.OutboxSender;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyContext;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.common.message.MessageQueue;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ReminderListenerTests extends ReservationHttpSupport {
    @Autowired ReminderListener listener;
    private final UUID event = UUID.randomUUID();
    private ConsumeConcurrentlyContext context;

    @Test
    void earlyDeliveryRetriesThenOneCommittedReminderCanBeAcknowledged(@Autowired ApplicationContext app) {
        assertThat(app.getBeansOfType(DefaultMQPushConsumer.class)).isEmpty();
        assertThat(app.containsBean("reminderScan")).isFalse();
        assertThat(receive(envelope().toString())).isEqualTo(RECONSUME_LATER);
        assertThat(context.getDelayLevelWhenNextConsume()).isZero();
        assertEmpty();
        due();
        var message = envelope().toString();
        assertThat(receive(message)).isEqualTo(CONSUME_SUCCESS);
        assertThat(receive(message)).isEqualTo(CONSUME_SUCCESS);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM reminder_jobs j JOIN notifications n ON n.subject_id=j.subject_id
                JOIN email_deliveries e ON e.notification_id=n.id JOIN inbox i ON i.event_id=n.event_id
                WHERE j.subject_id=? AND j.status='TRIGGERED' AND i.consumer='reminder-v1' AND i.event_id=?
                  AND i.xmin=n.xmin AND e.xmin=n.xmin AND j.xmin=n.xmin
                """, Integer.class, trade, event)).isOne();
    }

    @Test
    void rejectBadKeysFieldsAndClockDriftWithoutBurningTheKey() {
        due();
        var root = envelope();
        var body = root.toString();
        var due = Instant.parse(root.path("dueAt").asText());
        var changed = root.deepCopy().put("dueAt", due.plusNanos(1000).toString());
        ((ObjectNode) changed.get("payload")).put("dueAt", changed.path("dueAt").textValue());
        var end = root.deepCopy();
        ((ObjectNode) end.get("payload")).put("validUntil", due.plusSeconds(1).toString());
        for (var invalid : List.of("{}", body + "{}", body.replaceFirst("\\{", "{\"schemaVersion\":1,"),
                changed.toString(), end.toString(), root.deepCopy().put("extra", 1).toString(),
                root.deepCopy().put("eventId", fresh()).toString(), root.deepCopy().put("node", "RESERVED_DAY_3").toString(),
                root.deepCopy().put("aggregateId", fresh()).toString(), root.deepCopy().put("generation", 2).toString(),
                root.deepCopy().put("dueAt", due.toString()).toString())) {
            assertThat(receive(invalid)).isEqualTo(RECONSUME_LATER);
            assertThat(context.getDelayLevelWhenNextConsume()).isNegative();
        }
        assertEmpty();
        assertThat(receive(body)).isEqualTo(CONSUME_SUCCESS);
    }

    @Test
    void theTwoOptInConsumersKeepSeparateGroupsAndSubscriptions(@Autowired OutboxSender sender,
            @Autowired ReminderDispatch dispatch, @Autowired ReservationExpiryInbox expiry) throws Exception {
        due();
        var body = envelope().toString();
        try (var fixture = new RocketFixture()) {
            fixture.start();
            new ApplicationContextRunner().withUserConfiguration(ReminderListener.class, RocketReservationExpiry.class)
                    .withBean(com.fasterxml.jackson.databind.ObjectMapper.class, () -> json)
                    .withBean(ReminderDispatch.class, () -> dispatch)
                    .withBean(ReservationExpiryInbox.class, () -> expiry)
                    .withPropertyValues("marketplace.mq.reservation-expiry.enabled=true", "marketplace.mq.reminders.enabled=true",
                            "marketplace.mq.name-server=" + fixture.address(), "marketplace.mq.topic=" + fixture.topic)
                    .run(app -> {
                        var reminders = app.getBean("reminderConsumer", DefaultMQPushConsumer.class);
                        var checks = app.getBean("reservationExpiryConsumer", DefaultMQPushConsumer.class);
                        assertThat(reminders.getConsumerGroup()).isNotEqualTo(checks.getConsumerGroup());
                        assertThat(reminders.getSubscription()).containsEntry(fixture.topic, "ReminderDue");
                        assertThat(checks.getSubscription()).containsEntry(fixture.topic, "ReservationExpiryCheck");
                        try (var producer = new RocketOutbox(sender, fixture.address(), fixture.topic, 120)) {
                            producer.start();
                            // A local queue assignment can precede the first broker pull. Both subscriptions
                            // must filter out the first record on this isolated, single-queue topic.
                            var marker = new OutboxSender.Delivery(UUID.randomUUID(), "ReadinessMarker", "{}", null);
                            assertThat(producer.send(marker)).isTrue();
                            await().alias("both consumers have advanced past the marker")
                                    .atMost(Duration.ofSeconds(40)).until(() ->
                                            pastMarker(reminders, fixture.topic) && pastMarker(checks, fixture.topic));
                            assertThat(producer.send(new OutboxSender.Delivery(event, "ReminderDue", body, null))).isTrue();
                            for (int i = 0; i < 150; i++) {
                                if (jdbc.queryForObject("SELECT count(*) FROM notifications WHERE event_id=?",
                                        Integer.class, event) == 1) break;
                                Thread.sleep(100);
                            }
                            assertThat(jdbc.queryForList("SELECT consumer FROM inbox WHERE event_id=?", String.class, event))
                                    .containsExactly("reminder-v1");
                            assertThat(jdbc.queryForObject("SELECT count(*) FROM notifications WHERE event_id=?",
                                    Integer.class, event)).isOne();
                        }
                    });
        }
    }

    private boolean pastMarker(DefaultMQPushConsumer consumer, String topic) {
        var client = consumer.getDefaultMQPushConsumerImpl();
        var queues = client.getRebalanceImpl().getProcessQueueTable();
        var offsets = client.getOffsetStore().cloneOffsetTable(topic);
        return queues.entrySet().stream().anyMatch(entry -> topic.equals(entry.getKey().getTopic())
                && !entry.getValue().isDropped() && offsets.getOrDefault(entry.getKey(), 0L) == 1L);
    }

    private void due() {
        jdbc.update("UPDATE reminder_jobs SET due_at=now(),next_attempt_at=now() WHERE subject_id=?", trade);
    }

    private void assertEmpty() {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inbox WHERE event_id=?", Integer.class, event)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notifications WHERE subject_id=?", Integer.class, trade)).isZero();
    }

    private ObjectNode envelope() {
        var root = json.createObjectNode().put("eventType", "ReminderDue").put("eventId", event.toString())
                .put("schemaVersion", 1).put("aggregateType", "TRADE").put("aggregateId", trade.toString())
                .put("aggregateVersion", 1).put("occurredAt", Instant.now().toString()).put("correlationId", fresh())
                .put("node", "RESERVATION_LAST_2H").put("generation", 1);
        var due = jdbc.queryForObject("SELECT due_at FROM reminder_jobs WHERE subject_id=?",
                java.sql.Timestamp.class, trade).toInstant().atOffset(ZoneOffset.ofHours(11)).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        root.put("dueAt", due).putObject("payload").put("subjectType", "TRADE").put("subjectId", trade.toString())
                .put("generation", 1).put("node", "RESERVATION_LAST_2H").put("dueAt", due)
                .put("validUntil", pending.path("reservationDueAt").asText());
        return root;
    }

    private ConsumeConcurrentlyStatus receive(String body) {
        var message = new MessageExt();
        message.setKeys(event.toString());
        message.setTags("ReminderDue");
        message.setBody(body.getBytes(StandardCharsets.UTF_8));
        context = new ConsumeConcurrentlyContext(new MessageQueue());
        return listener.consumeMessage(List.of(message), context);
    }
}
