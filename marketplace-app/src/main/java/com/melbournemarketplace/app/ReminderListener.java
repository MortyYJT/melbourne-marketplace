package com.melbournemarketplace.app;

import static org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
import static org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus.RECONSUME_LATER;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.EventEnvelope;
import java.util.List;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyContext;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.common.message.MessageExt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Service;

@Service
final class ReminderListener implements MessageListenerConcurrently {
    private static final Logger log = LoggerFactory.getLogger(ReminderListener.class);
    private final ObjectMapper json;
    private final ReminderDispatch dispatch;

    ReminderListener(ObjectMapper json, ReminderDispatch dispatch) {
        this.json = json;
        this.dispatch = dispatch;
    }

    @Bean(initMethod = "start", destroyMethod = "shutdown")
    @ConditionalOnProperty(name = "marketplace.mq.reminders.enabled", havingValue = "true")
    DefaultMQPushConsumer reminderConsumer(@Value("${marketplace.mq.name-server}") String names,
                                          @Value("${marketplace.mq.topic}") String topic) {
        return RocketReservationExpiry.consumer(names, topic, "reminder_v1_", "ReminderDue", this);
    }

    @Override
    public ConsumeConcurrentlyStatus consumeMessage(List<MessageExt> messages, ConsumeConcurrentlyContext context) {
        if (messages.size() != 1 || !"ReminderDue".equals(messages.getFirst().getTags())) return reject(context);
        var message = messages.getFirst();
        try {
            var signal = EventEnvelope.reminder(json, message.getKeys(), message.getBody());
            var result = dispatch.deliver(signal);
            log.info("Reminder event={} outcome={} retry={}", signal.eventId(), result, message.getReconsumeTimes());
            return switch (result) {
                case TRIGGERED, SKIPPED, HANDLED -> CONSUME_SUCCESS;
                case RETRY -> RECONSUME_LATER;
                case UNMATCHED -> reject(context);
            };
        } catch (EventEnvelope.Invalid invalid) {
            return reject(context);
        } catch (RuntimeException failure) {
            log.warn("Reminder delivery deferred ({})", failure.getClass().getSimpleName());
            return RECONSUME_LATER;
        }
    }

    private static ConsumeConcurrentlyStatus reject(ConsumeConcurrentlyContext context) {
        // A negative delay asks RocketMQ to dead-letter permanent failures on the first send-back.
        context.setDelayLevelWhenNextConsume(-1);
        log.warn("Reminder rejected without retry");
        return RECONSUME_LATER;
    }
}
