package com.melbournemarketplace.trade;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.MessageTelemetry;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name="marketplace.mq.enabled",havingValue="true")
class ExpiryInboxConfiguration {
    @Bean(initMethod="start",destroyMethod="shutdown")
    DefaultMQPushConsumer expiryConsumer(@Value("${marketplace.mq.name-server:localhost:9876}") String address,
                                        ExpiryInbox inbox,ObjectMapper json,MessageTelemetry telemetry) throws Exception {
        var consumer=new DefaultMQPushConsumer("trade-expiration-v1");
        consumer.setNamesrvAddr(address);
        consumer.setConsumeThreadMin(1);
        consumer.setConsumeThreadMax(2);
        consumer.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        consumer.setMaxReconsumeTimes(16);
        consumer.subscribe("trade_expiration_v1","TradeExpirationCheckRequested");
        consumer.registerMessageListener(new ExpiryListener(inbox,json,telemetry));
        return consumer;
    }
}
