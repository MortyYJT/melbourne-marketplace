package com.melbournemarketplace.listing;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import com.melbournemarketplace.common.MessageTelemetry;
import io.micrometer.tracing.Span;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name="marketplace.mq.enabled",havingValue="true")
class InboxConfiguration {
    @Bean(initMethod="start",destroyMethod="shutdown")
    DefaultMQPushConsumer tradabilityConsumer(@Value("${marketplace.mq.name-server:localhost:9876}") String address,
            TradabilityInbox inbox,ObjectMapper json,MessageTelemetry telemetry) throws Exception {
        var consumer=new DefaultMQPushConsumer("listing-tradability-v1");
        consumer.setNamesrvAddr(address);
        consumer.setConsumeThreadMin(1);
        consumer.setConsumeThreadMax(2);
        consumer.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        consumer.subscribe("trade_listing_tradability_v1","ListingTradabilityChanged");
        consumer.registerMessageListener((MessageListenerConcurrently)(messages,context) -> {
            try {
                for(var message:messages) {
                    try(var scope=telemetry.start("listing inbox",message.getProperties(),message.getUserProperty("correlationId"),Span.Kind.CONSUMER)) {
                        inbox.accept(json.readValue(message.getBody(),TradabilityEvent.class));
                    }
                }
                return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
            } catch(IOException | RuntimeException exception) {
                LoggerFactory.getLogger(InboxConfiguration.class).error("Tradability delivery failed; broker will retry",exception);
                return ConsumeConcurrentlyStatus.RECONSUME_LATER;
            }
        });
        return consumer;
    }
}
