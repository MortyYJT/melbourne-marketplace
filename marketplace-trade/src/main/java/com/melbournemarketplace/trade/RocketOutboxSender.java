package com.melbournemarketplace.trade;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.apache.rocketmq.spring.support.RocketMQHeaders;
import org.springframework.messaging.support.MessageBuilder;

class RocketOutboxSender implements OutboxSender {
    private final RocketMQTemplate rocket;
    private final ObjectMapper json;
    RocketOutboxSender(RocketMQTemplate rocket,ObjectMapper json) { this.rocket=rocket; this.json=json; }
    public void send(OutboxEvent event) throws Exception {
        String topic=switch(event.eventType()) {
            case "ListingTradabilityChanged" -> "trade_listing_tradability_v1";
            case "TradeExpirationCheckRequested" -> "trade_expiration_v1";
            case "TradeReserved","TradePaymentSimulated","TradeHandoverConfirmed","TradeCompleted","TradeCancelled" -> "trade_lifecycle_v1";
            default -> throw new IllegalArgumentException("Unknown outbox event type: "+event.eventType());
        };
        var message=MessageBuilder.withPayload(event.payload()).setHeader(RocketMQHeaders.KEYS,event.eventId().toString()).build();
        var result=event.eventType().equals("TradeExpirationCheckRequested")
                ? rocket.syncSendDeliverTimeMills(topic+":"+event.eventType(),message,
                    Instant.parse(json.readTree(event.payload()).required("dueAt").asText()).toEpochMilli())
                : rocket.syncSend(topic+":"+event.eventType(),message);
        if(result.getSendStatus()!=SendStatus.SEND_OK) throw new IllegalStateException("Broker did not confirm durable send: "+result.getSendStatus());
    }
}
