package com.melbournemarketplace.app;

import static com.melbournemarketplace.app.ListingInvalidation.Result.*;
import static org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
import static org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus.RECONSUME_LATER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.app.ListingInvalidationCounts.Outcomes;
import com.melbournemarketplace.common.ListingCacheGaps;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyContext;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.common.message.MessageQueue;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class ListingInvalidationCountsTests {
    private final ListingCacheGaps gaps = mock(ListingCacheGaps.class);
    private final ListingInvalidation handler = mock(ListingInvalidation.class);
    private final ListingInvalidationCounts counts = new ListingInvalidationCounts();
    private final UUID event = UUID.randomUUID();

    private MessageExt message() {
        var id = UUID.randomUUID();
        var payload = """
                {"listingId":"%s","contentVersion":1,"readVersion":2,"expiryGeneration":1,"reason":"EDITED"}
                """.formatted(id);
        var source = new ListingCacheGaps.Source(event, "ListingChanged", 1, id, "LISTING", 2,
                Instant.EPOCH, null, "test", payload, false);
        when(gaps.source(event, ListingCacheGaps.CONSUMER)).thenReturn(source);
        var message = new MessageExt();
        message.setTags("ListingChanged");
        message.setKeys(event.toString());
        message.setBody("""
                {"eventId":"%s","aggregateId":"%s","eventType":"ListingChanged","schemaVersion":1,
                 "aggregateType":"LISTING","aggregateVersion":2,"occurredAt":"1970-01-01T00:00:00Z",
                 "correlationId":"test","payload":%s}
                """.formatted(event, id, payload).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return message;
    }

    @Test
    void retriesFollowBrokerMetadataAndNotPreviousAttemptsOrKeys() {
        var listener = new ListingCacheListener(new ObjectMapper(), gaps, handler, counts);
        var message = message();
        var context = new ConsumeConcurrentlyContext(new MessageQueue());
        when(handler.apply(event)).thenReturn(UNAVAILABLE, APPLIED, DUPLICATE).thenThrow(new IllegalStateException());
        assertThat(listener.consumeMessage(List.of(message), context)).isEqualTo(RECONSUME_LATER);
        assertThat(counts.snapshot().reconsumed()).isEqualTo(new Outcomes(0, 0, 0, 0));
        message.setReconsumeTimes(1);
        assertThat(listener.consumeMessage(List.of(message), context)).isEqualTo(CONSUME_SUCCESS);
        message.setReconsumeTimes(0);
        assertThat(listener.consumeMessage(List.of(message), context)).isEqualTo(CONSUME_SUCCESS);
        message.setReconsumeTimes(3);
        assertThat(listener.consumeMessage(List.of(message), context)).isEqualTo(RECONSUME_LATER);
        assertThat(context.getDelayLevelWhenNextConsume()).isZero();
        message.setBody(new byte[0]);
        assertThat(listener.consumeMessage(List.of(message), context)).isEqualTo(RECONSUME_LATER);
        assertThat(context.getDelayLevelWhenNextConsume()).isEqualTo(-1);
        assertThat(listener.consumeMessage(List.of(), context)).isEqualTo(RECONSUME_LATER);
        var result = counts.snapshot();
        assertThat(result.first()).isEqualTo(new Outcomes(0, 1, 0, 1));
        assertThat(result.reconsumed()).isEqualTo(new Outcomes(1, 0, 1, 1));
        assertThat(result.rejectedBatches()).isOne();
        verify(gaps, times(4)).source(event, ListingCacheGaps.CONSUMER);
        verify(handler, times(4)).apply(event);
        verifyNoMoreInteractions(gaps, handler);
    }

    @Test
    void scanVisitsAndFailedPageReadsHaveSeparateDenominators() {
        var scan = new ListingCacheScan(gaps, handler, Duration.ofSeconds(1), 20, counts);
        var failure = new IllegalStateException("private");
        when(gaps.ceiling()).thenReturn(null).thenThrow(failure).thenReturn(event);
        when(gaps.missing(null, event, ListingCacheGaps.CONSUMER, 20)).thenReturn(List.of(event));
        when(handler.apply(event)).thenReturn(APPLIED, DUPLICATE, INVALID, UNAVAILABLE).thenThrow(failure);
        try {
            page(scan);
            assertThat(counts.snapshot().pageDeferrals()).isZero();
            assertThatThrownBy(() -> page(scan)).isSameAs(failure);
            for (int i = 0; i < 4; i++) page(scan);
            // The deferred candidate already moved the cursor. Finish that pass and revisit it.
            page(scan);
            assertThatThrownBy(() -> page(scan)).isSameAs(failure);
            assertThat(counts.snapshot().scan()).isEqualTo(new Outcomes(1, 1, 1, 2));
            assertThat(counts.snapshot().pageDeferrals()).isOne();
            assertThat(scan.rejectionTotals()).isEqualTo(new ListingScanDiagnostics.Totals(1, 0, 0));
            assertThat(counts.snapshot().toString()).doesNotContain("private", event.toString());
        } finally {
            scan.stop();
        }
    }

    private long page(ListingCacheScan scan) {
        return ReflectionTestUtils.invokeMethod(scan, "page");
    }

    @Test
    void brokenMeasurementsNeverChangeAcknowledgementBackoffOrOriginalFailure() {
        var broken = mock(ListingInvalidationCounts.class, call -> { throw new IllegalStateException("meter"); });
        var listener = new ListingCacheListener(new ObjectMapper(), gaps, handler, broken);
        var context = new ConsumeConcurrentlyContext(new MessageQueue());
        var message = message();
        var cause = new IllegalStateException("database");
        when(handler.apply(event)).thenReturn(APPLIED, UNAVAILABLE, INVALID, UNAVAILABLE).thenThrow(cause);
        assertThat(listener.consumeMessage(List.of(message), context)).isEqualTo(CONSUME_SUCCESS);
        assertThat(listener.consumeMessage(List.of(message), context)).isEqualTo(RECONSUME_LATER);
        assertThat(context.getDelayLevelWhenNextConsume()).isZero();
        assertThat(listener.consumeMessage(List.of(message), context)).isEqualTo(RECONSUME_LATER);
        assertThat(context.getDelayLevelWhenNextConsume()).isEqualTo(-1);

        var scan = new ListingCacheScan(gaps, handler, Duration.ofMillis(100), 20, broken);
        when(gaps.ceiling()).thenThrow(cause).thenReturn(event);
        when(gaps.missing(null, event, ListingCacheGaps.CONSUMER, 20)).thenReturn(List.of(event));
        try {
            assertThatThrownBy(() -> page(scan)).isSameAs(cause);
            assertThat(page(scan)).isBetween(1000L, 1249L);
            page(scan);
            assertThatThrownBy(() -> page(scan)).isSameAs(cause);
        } finally {
            scan.stop();
        }
    }

    @Test
    void parallelUpdatesAreExactAndSnapshotsRemainIndependent() {
        var before = counts.snapshot();
        IntStream.range(0, 20_000).parallel().forEach(i -> {
            counts.delivery(i % 2 == 0, DUPLICATE);
            counts.scan(APPLIED);
        });
        var after = counts.snapshot();
        assertThat(before.scan().applied()).isZero();
        assertThat(after.scan().applied()).isEqualTo(20_000);
        assertThat(after.first().duplicate()).isEqualTo(10_000);
        assertThat(after.reconsumed().duplicate()).isEqualTo(10_000);
    }
}
