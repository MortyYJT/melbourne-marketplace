package com.melbournemarketplace.trade;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.MessageTelemetry;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name="marketplace.mq.enabled",havingValue="true")
class OutboxConfiguration {
    @Bean RocketMQTemplate outboxRocket(@Value("${marketplace.mq.name-server:localhost:9876}") String address) {
        var producer=new DefaultMQProducer("trade-outbox-v1");
        producer.setNamesrvAddr(address);
        producer.setSendMsgTimeout(3000);
        producer.setRetryTimesWhenSendFailed(0);
        producer.setRetryTimesWhenSendAsyncFailed(0);
        var template=new RocketMQTemplate();
        template.setProducer(producer);
        return template;
    }
    @Bean OutboxPublisher outboxPublisher(JdbcTemplate jdbc,PlatformTransactionManager manager,RocketMQTemplate outboxRocket,ObjectMapper json,MessageTelemetry telemetry,MeterRegistry meters) {
        return new OutboxPublisher(jdbc,manager,new RocketOutboxSender(outboxRocket,json,telemetry,meters));
    }
}
