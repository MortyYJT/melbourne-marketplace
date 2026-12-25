package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.melbournemarketplace.common.ListingCacheGaps;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

class ListingCacheDiagnosticsTests {
    @Test
    void repeatedInvalidFactsHaveOneInitialWarningAndLeaveValidProgressVisible() {
        var gaps = mock(ListingCacheGaps.class);
        var handler = mock(ListingInvalidation.class);
        var first = UUID.randomUUID();
        var valid = UUID.randomUUID();
        var last = UUID.randomUUID();
        when(gaps.ceiling()).thenReturn(last);
        when(gaps.missing(null, last, ListingCacheGaps.CONSUMER, 20)).thenReturn(List.of(first, valid, last));
        when(handler.apply(first)).thenReturn(ListingInvalidation.Result.INVALID);
        when(handler.apply(valid)).thenReturn(ListingInvalidation.Result.APPLIED, ListingInvalidation.Result.DUPLICATE);
        when(handler.apply(last)).thenReturn(ListingInvalidation.Result.INVALID);
        var scan = new ListingCacheScan(gaps, handler, Duration.ofSeconds(1), 20);
        var log = (Logger) LoggerFactory.getLogger(ListingCacheScan.class);
        var events = new ListAppender<ILoggingEvent>();
        events.start();
        log.addAppender(events);
        try {
            for (int i = 0; i < 6; i++) ReflectionTestUtils.invokeMethod(scan, "page");
            var warnings = events.list.stream().filter(e -> e.getLevel() == Level.WARN)
                    .map(ILoggingEvent::getFormattedMessage).toList();
            assertThat(warnings).singleElement().asString().contains(first.toString())
                    .doesNotContain(valid.toString(), last.toString());
            verify(handler, times(6)).apply(valid);
            assertThat(scan.rejectionTotals()).isEqualTo(new ListingScanDiagnostics.Totals(12, 11, 11));
        } finally {
            scan.stop();
            log.detachAppender(events);
            events.stop();
        }
    }

    private static final long MINUTE = TimeUnit.MINUTES.toNanos(1);

    @Test
    void aBoundaryRejectionReportsThePreviousSuppressionAndCountsItselfOnce() {
        var log = mock(org.slf4j.Logger.class);
        var diagnostics = new ListingScanDiagnostics(log);
        var first = UUID.randomUUID();
        var boundary = UUID.randomUUID();
        long start = Long.MAX_VALUE - MINUTE / 2;
        diagnostics.rejected(first, start);
        diagnostics.rejected(UUID.randomUUID(), start + MINUTE - 1);
        diagnostics.reportIfDue(start + MINUTE - 1);
        verify(log).warn("Listing cache scan rejected event={} suppressed={} total={}", first, 0L, 1L);
        verifyNoMoreInteractions(log);
        diagnostics.rejected(boundary, start + MINUTE);
        diagnostics.reportIfDue(start + MINUTE);
        verify(log).warn("Listing cache scan rejected event={} suppressed={} total={}", boundary, 1L, 3L);
        verifyNoMoreInteractions(log);
        assertThat(diagnostics.totals()).isEqualTo(new ListingScanDiagnostics.Totals(3, 1, 0));
    }

    @Test
    void quietWakeReportsOnceAndRestartHasAnIndependentBudget() {
        var log = mock(org.slf4j.Logger.class);
        var diagnostics = new ListingScanDiagnostics(log);
        var first = UUID.randomUUID();
        for (int i = 0; i < 66; i++) diagnostics.rejected(first, i);
        diagnostics.reportIfDue(MINUTE);
        diagnostics.reportIfDue(MINUTE * 5);
        verify(log).warn("Listing cache scan rejected event={} suppressed={} total={}", first, 0L, 1L);
        verify(log).warn("Listing cache scan rejection summary suppressed={} total={}", 65L, 66L);
        verifyNoMoreInteractions(log);
        assertThat(diagnostics.totals()).isEqualTo(new ListingScanDiagnostics.Totals(66, 65, 0));
        var next = UUID.randomUUID();
        diagnostics.rejected(next, MINUTE * 6);
        verify(log).warn("Listing cache scan rejected event={} suppressed={} total={}", next, 0L, 67L);
        var restarted = new ListingScanDiagnostics(log);
        assertThat(restarted.totals()).isEqualTo(new ListingScanDiagnostics.Totals(0, 0, 0));
        restarted.rejected(next, MINUTE * 6);
        verify(log).warn("Listing cache scan rejected event={} suppressed={} total={}", next, 0L, 1L);
    }

    @Test
    void sustainedDistinctEventsShareOneBudgetWithoutRetainingIds() {
        var log = mock(org.slf4j.Logger.class);
        var diagnostics = new ListingScanDiagnostics(log);
        for (int window = 0; window < 5; window++) {
            for (int i = 0; i < 100_000; i++) {
                diagnostics.rejected(new UUID(window, i), window * MINUTE + i);
            }
            verify(log).warn("Listing cache scan rejected event={} suppressed={} total={}",
                    new UUID(window, 0), window == 0 ? 0L : 99_999L, window * 100_000L + 1);
        }
        verifyNoMoreInteractions(log);
        assertThat(diagnostics.totals()).isEqualTo(new ListingScanDiagnostics.Totals(500_000, 499_995, 99_999));
    }

    @Test
    void failedWarningAndSummaryDoNotInterruptAccountingOrOpenTheGate() {
        var log = mock(org.slf4j.Logger.class, call -> { throw new IllegalStateException("Unavailable logger"); });
        var diagnostics = new ListingScanDiagnostics(log);
        diagnostics.rejected(UUID.randomUUID(), 0);
        diagnostics.rejected(UUID.randomUUID(), 1);
        diagnostics.reportIfDue(MINUTE);
        diagnostics.rejected(UUID.randomUUID(), MINUTE);
        assertThat(diagnostics.totals()).isEqualTo(new ListingScanDiagnostics.Totals(3, 2, 1));
    }
}
