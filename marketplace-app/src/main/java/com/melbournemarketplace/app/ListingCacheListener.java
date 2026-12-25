package com.melbournemarketplace.app;

import static org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
import static org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus.RECONSUME_LATER;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.app.ListingInvalidation.Result;
import com.melbournemarketplace.common.EventEnvelope;
import com.melbournemarketplace.common.ListingCacheGaps;
import java.io.IOException;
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
final class ListingCacheListener implements MessageListenerConcurrently {
    private static final Logger log = LoggerFactory.getLogger(ListingCacheListener.class);
    private static final List<String> TAGS = List.of("ListingChanged", "ListingRenewed", "ListingOfflined");
    private final ObjectMapper json;
    private final ListingCacheGaps gaps;
    private final ListingInvalidation invalidation;
    private final ListingInvalidationCounts counts;

    ListingCacheListener(ObjectMapper json, ListingCacheGaps gaps, ListingInvalidation invalidation,
                         ListingInvalidationCounts counts) {
        this.counts = counts;
        this.json = json;
        this.gaps = gaps;
        this.invalidation = invalidation;
    }

    @Bean(initMethod = "start", destroyMethod = "shutdown")
    @ConditionalOnProperty(name = "marketplace.mq.listing-cache.enabled", havingValue = "true")
    DefaultMQPushConsumer listingCacheConsumer(@Value("${marketplace.mq.name-server}") String names,
                                               @Value("${marketplace.mq.topic}") String topic) {
        return RocketReservationExpiry.consumer(names, topic, "listing_cache_v1_", String.join(" || ", TAGS), this);
    }

    @Override
    public ConsumeConcurrentlyStatus consumeMessage(List<MessageExt> messages, ConsumeConcurrentlyContext context) {
        if (messages.size() != 1) {
            reject(context, "BATCH");
            ListingInvalidationCounts.observe(counts::rejectedBatch);
            return RECONSUME_LATER;
        }
        var message = messages.getFirst();
        var result = handle(message, context);
        ListingInvalidationCounts.observe(() -> counts.delivery(message.getReconsumeTimes() > 0, result));
        return switch (result) {
            case APPLIED, DUPLICATE -> CONSUME_SUCCESS;
            case UNAVAILABLE, INVALID -> RECONSUME_LATER;
        };
    }

    private Result handle(MessageExt message, ConsumeConcurrentlyContext context) {
        var tag = message.getTags();
        if (tag == null || !TAGS.contains(tag)) return reject(context, "TAG");
        try {
            var fact = EventEnvelope.fact(json, message.getKeys(), message.getBody());
            if (!tag.equals(fact.eventType())) return reject(context, "TAG");
            // An Inbox ID alone cannot prove that a redelivered body is the original fact.
            var source = gaps.source(fact.eventId(), ListingCacheGaps.CONSUMER);
            if (source == null) return reject(context, "MISSING_SOURCE");
            if (!matches(source, fact, message.getBody())) return reject(context, "MISMATCH");

            var result = invalidation.apply(fact.eventId());
            log.info("Listing cache MQ event={} outcome={} retry={}", fact.eventId(), result, message.getReconsumeTimes());
            return result == Result.INVALID ? reject(context, "INVALID_SOURCE") : result;
        } catch (EventEnvelope.Invalid | IOException invalid) {
            return reject(context, "INVALID");
        } catch (RuntimeException failure) {
            log.warn("Listing cache MQ deferred retry={} cause={}", message.getReconsumeTimes(),
                    failure.getClass().getSimpleName());
            return Result.UNAVAILABLE;
        }
    }

    private boolean matches(ListingCacheGaps.Source source, EventEnvelope.Fact fact, byte[] body) throws IOException {
        return source.schemaVersion() == 1 && source.deliverAt() == null
                && source.eventType().equals(fact.eventType()) && source.aggregateType().equals(fact.aggregateType())
                && source.aggregateId().equals(fact.aggregateId()) && source.aggregateVersion() == fact.aggregateVersion()
                && source.occurredAt().equals(fact.occurredAt()) && json.readTree(source.payload()).equals(fact.payload())
                && source.correlationId().equals(json.readTree(body).path("correlationId").textValue());
    }

    private static Result reject(ConsumeConcurrentlyContext context, String reason) {
        context.setDelayLevelWhenNextConsume(-1);
        log.warn("Listing cache MQ dead letter reason={}", reason);
        return Result.INVALID;
    }
}
