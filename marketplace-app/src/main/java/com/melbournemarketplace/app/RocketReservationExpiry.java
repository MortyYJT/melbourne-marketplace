package com.melbournemarketplace.app;

import java.util.Map;
import java.util.UUID;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "marketplace.mq.reservation-expiry.enabled", havingValue = "true")
class RocketReservationExpiry {
    @Bean(initMethod = "start", destroyMethod = "shutdown")
    DefaultMQPushConsumer reservationExpiryConsumer(ReservationExpiryInbox listener,
            @Value("${marketplace.mq.name-server}") String names, @Value("${marketplace.mq.topic}") String topic) {
        return consumer(names, topic, "reservation_expiry_v1_", "ReservationExpiryCheck", listener);
    }

    static DefaultMQPushConsumer consumer(String names, String topic, String group, String tag,
                                          MessageListenerConcurrently listener) {
        if (names.isBlank() || topic.isBlank()) throw new IllegalArgumentException("Missing RocketMQ configuration");
        var consumer = new DefaultMQPushConsumer(group + topic);
        consumer.setNamesrvAddr(names);
        consumer.setInstanceName(UUID.randomUUID().toString());
        consumer.setVipChannelEnabled(false);
        consumer.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        consumer.setSubscription(Map.of(topic, tag));
        consumer.setConsumeThreadMin(1);
        consumer.setConsumeThreadMax(2);
        consumer.setConsumeMessageBatchMaxSize(1);
        consumer.setMaxReconsumeTimes(3);
        consumer.registerMessageListener(listener);
        return consumer;
    }
}
