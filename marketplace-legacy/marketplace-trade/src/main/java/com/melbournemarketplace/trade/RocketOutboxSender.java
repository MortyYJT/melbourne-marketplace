package com.melbournemarketplace.trade;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.Map;
import com.fasterxml.jackson.core.type.TypeReference;
import com.melbournemarketplace.common.MessageTelemetry;
import io.micrometer.tracing.Span;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.apache.rocketmq.spring.support.RocketMQHeaders;
import org.springframework.messaging.support.MessageBuilder;

class RocketOutboxSender implements OutboxSender {
    private final RocketMQTemplate rocket;
    private final ObjectMapper json;
    private final MessageTelemetry telemetry;
    private final MeterRegistry meters;
    RocketOutboxSender(RocketMQTemplate rocket,ObjectMapper json,MessageTelemetry telemetry,MeterRegistry meters) {
        this.rocket=rocket; this.json=json; this.telemetry=telemetry; this.meters=meters;
    }
    public void send(OutboxEvent event) throws Exception {
        String topic=switch(event.eventType()) {
            case "ListingTradabilityChanged" -> "trade_listing_tradability_v1";
            case "TradeExpirationCheckRequested" -> "trade_expiration_v1";
            case "TradeReserved","TradePaymentSimulated","TradeHandoverConfirmed","TradeCompleted","TradeCancelled" -> "trade_lifecycle_v1";
            default -> throw new IllegalArgumentException("Unknown outbox event type: "+event.eventType());
        };
        var sample=Timer.start(meters);
        String outcome="failed";
        Map<String,String> parent=json.readValue(event.traceContext(),new TypeReference<>() {});
        try(var scope=telemetry.start("outbox publish",parent,event.correlationId(),Span.Kind.PRODUCER)) {
            try {
                var builder=MessageBuilder.withPayload(event.payload()).setHeader(RocketMQHeaders.KEYS,event.eventId().toString());
                telemetry.capture().forEach(builder::setHeader);
                builder.setHeader("correlationId",event.correlationId());
                var message=builder.build();
                var result=event.eventType().equals("TradeExpirationCheckRequested")
                        ? rocket.syncSendDeliverTimeMills(topic+":"+event.eventType(),message,
                            Instant.parse(json.readTree(event.payload()).required("dueAt").asText()).toEpochMilli())
                        : rocket.syncSend(topic+":"+event.eventType(),message);
                if(result.getSendStatus()!=SendStatus.SEND_OK) throw new IllegalStateException("Broker did not confirm durable send: "+result.getSendStatus());
                outcome="sent";
            } catch (Exception failure) {
                scope.error(failure);
                throw failure;
            }
        } finally {
            sample.stop(meters.timer("marketplace.outbox.publish", "outcome",outcome));
        }
    }
}
