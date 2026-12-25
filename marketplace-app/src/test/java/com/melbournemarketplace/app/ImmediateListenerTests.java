package com.melbournemarketplace.app;

import static org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
import static org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus.RECONSUME_LATER;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.node.ObjectNode;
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
import org.springframework.context.ApplicationContext;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ImmediateListenerTests extends ReservationHttpSupport {
    @Autowired ImmediateListener listener;

    private ObjectNode envelope(UUID subject, String type) throws Exception {
        return (ObjectNode) json.readTree(jdbc.queryForObject("""
                SELECT jsonb_build_object('eventId',event_id,'aggregateId',aggregate_id,'aggregateType',aggregate_type,
                    'eventType',event_type,'aggregateVersion',aggregate_version,'schemaVersion',schema_version,
                    'occurredAt',occurred_at,'correlationId',correlation_id,'payload',payload)::text
                FROM outbox WHERE aggregate_id=? AND event_type=?
                """, String.class, subject, type));
    }

    private void receive(String tag, String key, ObjectNode fact, ConsumeConcurrentlyStatus status, int delay)
            throws Exception {
        var context = new ConsumeConcurrentlyContext(new MessageQueue());
        var message = new MessageExt();
        message.setTags(tag);
        message.setKeys(key);
        message.setBody(json.writeValueAsBytes(fact));
        assertThat(listener.consumeMessage(List.of(message), context)).isEqualTo(status);
        assertThat(context.getDelayLevelWhenNextConsume()).isEqualTo(delay);
    }

    @Test
    void independentSwitchesAreOffAndPoisonsCannotConsumeTheRealKey(@Autowired ApplicationContext app) throws Exception {
        assertThat(app.getBeansOfType(DefaultMQPushConsumer.class)).isEmpty();
        assertThat(app.containsBean("immediateScan")).isFalse();
        var type = "ReservationCreated";
        var event = envelope(trade, type);
        var key = event.get("eventId").asText();
        receive("ReservationConfirmed", key, event, RECONSUME_LATER, -1);
        receive(type, fresh(), event, RECONSUME_LATER, -1);
        receive(type, key, event.deepCopy().put("schemaVersion", 2), RECONSUME_LATER, -1);
        var wrong = event.deepCopy();
        wrong.withObject("/payload").put("listingId", fresh());
        receive(type, key, wrong, RECONSUME_LATER, -1);
        jdbc.update("UPDATE outbox SET status='FAILED',last_error='INVALID_ENVELOPE' WHERE event_id=?::uuid", key);
        receive(type, key, event, RECONSUME_LATER, -1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inbox WHERE event_id=?::uuid", Integer.class, key)).isZero();
        jdbc.update("DELETE FROM outbox WHERE event_id=?::uuid", key);
        receive(type, key, event, CONSUME_SUCCESS, 0);
        receive(type, key, event, CONSUME_SUCCESS, 0);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM notifications n JOIN email_deliveries e ON e.notification_id=n.id
                JOIN inbox i ON i.event_id=n.event_id AND i.consumer='immediate-v1'
                WHERE i.event_id=?::uuid AND n.type='N08' AND i.xmin=n.xmin AND n.xmin=e.xmin
                """, Integer.class, key)).isOne();
    }

    @Test
    void manualOfflineIsAcknowledgedWithoutAnInboxOrNotice() throws Exception {
        var item = draft(valid());
        api.expect(command(item, "publish", 1, fresh()), 200);
        api.expect(command(item, "unpublish", 2, fresh()), 200);
        var type = "ListingOfflined";
        var event = envelope(item, type);
        var key = event.get("eventId").asText();
        receive(type, key, event, CONSUME_SUCCESS, 0);
        var fake = event.deepCopy();
        fake.withObject("/payload").put("reason", "OTHER");
        receive(type, key, fake, RECONSUME_LATER, -1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inbox WHERE event_id=?::uuid", Integer.class, key)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notifications WHERE subject_id=?", Integer.class, item)).isZero();
    }
}
