package com.melbournemarketplace.app;

import com.melbournemarketplace.common.OutboxSender;
import com.melbournemarketplace.common.OutboxSender.Delivery;
import jakarta.annotation.PostConstruct;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.apache.rocketmq.client.exception.MQBrokerException;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.remoting.exception.RemotingException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "marketplace.mq.enabled", havingValue = "true")
final class RocketOutbox implements AutoCloseable {
    static final int SEND_TIMEOUT_MS = 1500;
    private final OutboxSender sender;
    private final DefaultMQProducer producer;
    private final String topic;
    private final int lookaheadSeconds;

    RocketOutbox(OutboxSender sender, @Value("${marketplace.mq.name-server}") String names,
                 @Value("${marketplace.mq.topic}") String topic,
                 @Value("${marketplace.mq.lookahead-seconds:43200}") int lookaheadSeconds) {
        if (names.isBlank() || topic.isBlank()) throw new IllegalArgumentException("Missing RocketMQ configuration");
        if (lookaheadSeconds < 1 || lookaheadSeconds > 43200) {
            throw new IllegalArgumentException("Timer window must be between one second and twelve hours");
        }
        this.sender = sender;
        this.topic = topic;
        this.lookaheadSeconds = lookaheadSeconds;
        producer = new DefaultMQProducer("marketplace_" + topic);
        producer.setNamesrvAddr(names);
        producer.setInstanceName(UUID.randomUUID().toString());
        producer.setVipChannelEnabled(false);
        producer.setSendMsgTimeout(SEND_TIMEOUT_MS);
        producer.setMqClientApiTimeout(SEND_TIMEOUT_MS);
        // The outbox owns the entire retry budget, including lost acknowledgements.
        producer.setRetryTimesWhenSendFailed(0);
        producer.setRetryAnotherBrokerWhenNotStoreOK(false);
    }

    @PostConstruct
    void start() throws MQClientException {
        producer.start();
    }

    OutboxSender.Batch dispatch(int limit) {
        return sender.dispatchWithTimers(limit, lookaheadSeconds, this::send);
    }

    boolean send(Delivery delivery) {
        var message = new Message(topic, delivery.eventType(), delivery.eventId().toString(),
                delivery.envelope().getBytes(StandardCharsets.UTF_8));
        if (delivery.timerTarget() != null) {
            // Broker targets are epoch milliseconds. Keep the original microseconds in the envelope.
            message.setDeliverTimeMs(delivery.timerTarget().plusNanos(999_999).toEpochMilli());
        }
        try {
            return producer.send(message).getSendStatus() == SendStatus.SEND_OK;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (MQClientException | RemotingException | MQBrokerException unavailable) {
            return false;
        }
    }

    @Override
    public void close() {
        producer.shutdown();
    }
}
