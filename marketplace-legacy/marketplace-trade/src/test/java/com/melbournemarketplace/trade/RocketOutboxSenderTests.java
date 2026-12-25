package com.melbournemarketplace.trade;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.UUID;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.messaging.Message;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RocketOutboxSenderTests {
    @Test void expiryUsesExactDueAtAndStableMessageKey() throws Exception {
        var template=mock(RocketMQTemplate.class);
        var result=new SendResult(); result.setSendStatus(SendStatus.SEND_OK);
        when(template.syncSendDeliverTimeMills(anyString(),any(Message.class),anyLong())).thenReturn(result);
        UUID id=UUID.randomUUID(); long due=Instant.parse("2026-12-03T10:30:00Z").toEpochMilli();
        new RocketOutboxSender(template,new ObjectMapper(),new com.melbournemarketplace.common.MessageTelemetry(io.micrometer.tracing.Tracer.NOOP,io.micrometer.tracing.propagation.Propagator.NOOP),new io.micrometer.core.instrument.simple.SimpleMeterRegistry()).send(new OutboxEvent(id,"TradeExpirationCheckRequested","{\"dueAt\":\"2026-12-03T10:30:00Z\"}",1,"{}","test"));
        var message=ArgumentCaptor.forClass(Message.class);
        verify(template).syncSendDeliverTimeMills(eq("trade_expiration_v1:TradeExpirationCheckRequested"),message.capture(),eq(due));
        assertThat(message.getValue().getHeaders().get("KEYS")).isEqualTo(id.toString());
        verify(template,never()).syncSend(anyString(),any(Message.class));
    }
}
