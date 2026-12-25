package com.melbournemarketplace.app;

import static org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
import static org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus.RECONSUME_LATER;

import com.melbournemarketplace.common.NotificationGaps;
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
final class ImmediateListener implements MessageListenerConcurrently {
    private static final Logger log = LoggerFactory.getLogger(ImmediateListener.class);
    private final ImmediateNotifications notifications;

    ImmediateListener(ImmediateNotifications notifications) {
        this.notifications = notifications;
    }

    @Bean(initMethod = "start", destroyMethod = "shutdown")
    @ConditionalOnProperty(name = "marketplace.mq.immediate.enabled", havingValue = "true")
    DefaultMQPushConsumer immediateConsumer(@Value("${marketplace.mq.name-server}") String names,
                                            @Value("${marketplace.mq.topic}") String topic) {
        return RocketReservationExpiry.consumer(names, topic, "immediate_v1_",
                String.join(" || ", NotificationGaps.TYPES), this);
    }

    @Override
    public ConsumeConcurrentlyStatus consumeMessage(List<MessageExt> messages, ConsumeConcurrentlyContext context) {
        if (messages.size() != 1) return reject(context, "BATCH");
        var message = messages.getFirst();
        var tag = message.getTags();
        if (tag == null || !NotificationGaps.TYPES.contains(tag)) return reject(context, "TAG");
        try {
            var result = notifications.deliver(message.getKeys(), tag, message.getBody());
            return switch (result) {
                case APPLIED, DUPLICATE, IGNORED -> {
                    log.info("Immediate MQ event={} outcome={} retry={}", message.getKeys(), result,
                            message.getReconsumeTimes());
                    yield CONSUME_SUCCESS;
                }
                case INVALID, UNMATCHED -> reject(context, result.name());
            };
        } catch (RuntimeException failure) {
            log.warn("Immediate MQ deferred retry={} cause={}", message.getReconsumeTimes(),
                    failure.getClass().getSimpleName());
            return RECONSUME_LATER;
        }
    }

    private static ConsumeConcurrentlyStatus reject(ConsumeConcurrentlyContext context, String reason) {
        context.setDelayLevelWhenNextConsume(-1);
        log.warn("Immediate MQ dead letter reason={}", reason);
        return RECONSUME_LATER;
    }
}
