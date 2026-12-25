package com.melbournemarketplace.app;

import com.melbournemarketplace.common.ListingCacheGaps;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "marketplace.listings.cache.scan.enabled", havingValue = "true")
final class ListingCacheScan {
    private static final Logger log = LoggerFactory.getLogger(ListingCacheScan.class);
    private final ListingScanDiagnostics diagnostics = new ListingScanDiagnostics(log);
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().name("listing-cache-scan").factory());
    private final ListingCacheGaps gaps;
    private final ListingInvalidation invalidation;
    private final ListingInvalidationCounts counts;
    private final long intervalMs;
    private final int pageSize;
    private UUID through;
    private UUID after;
    private int failures;

    ListingCacheScan(ListingCacheGaps gaps, ListingInvalidation invalidation, Duration interval, int pageSize) {
        this(gaps, invalidation, interval, pageSize, new ListingInvalidationCounts());
    }

    @Autowired
    ListingCacheScan(ListingCacheGaps gaps, ListingInvalidation invalidation,
                     @Value("${marketplace.listings.cache.scan.interval:1s}") Duration interval,
                     @Value("${marketplace.listings.cache.scan.page-size:20}") int pageSize,
                     ListingInvalidationCounts counts) {
        this.counts = counts;
        intervalMs = interval.toMillis();
        if (intervalMs < 100 || pageSize < 1 || pageSize > 200) {
            throw new IllegalArgumentException("Invalid listing cache scan interval or page size");
        }
        this.gaps = gaps;
        this.invalidation = invalidation;
        this.pageSize = pageSize;
        worker.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        schedule(intervalMs);
    }

    private synchronized void schedule(long delayMs) {
        if (!worker.isShutdown()) worker.schedule(this::wake, delayMs, TimeUnit.MILLISECONDS);
    }

    private void wake() {
        long delay;
        try {
            delay = page();
        } catch (RuntimeException failure) {
            delay = pause(failure.getClass().getSimpleName());
        }
        diagnostics.reportIfDue(System.nanoTime());
        schedule(delay);
    }

    private long page() {
        // Freeze the tail for this pass. Wrap for late commits and work deferred by a previous pass.
        UUID end;
        List<UUID> events;
        try {
            if (through == null) through = gaps.ceiling();
            if (through == null) return intervalMs;
            end = gaps.windowEnd(after, through);
            if (end == null) end = through;
            events = gaps.missing(after, end, ListingCacheGaps.CONSUMER, pageSize);
        } catch (RuntimeException failure) {
            ListingInvalidationCounts.observe(counts::pageDeferred);
            throw failure;
        }
        for (var event : events) {
            if (worker.isShutdown()) return intervalMs;
            // Advance before delivery so a single blocked Inbox key cannot starve the next page.
            after = event;
            ListingInvalidation.Result result;
            try {
                result = invalidation.apply(event);
            } catch (RuntimeException failure) {
                ListingInvalidationCounts.observe(() -> counts.scan(ListingInvalidation.Result.UNAVAILABLE));
                throw failure;
            }
            ListingInvalidationCounts.observe(() -> counts.scan(result));
            switch (result) {
                case UNAVAILABLE -> { return pause(result.name()); }
                case INVALID -> diagnostics.rejected(event, System.nanoTime());
                case APPLIED -> {
                    failures = 0;
                    log.debug("Listing cache scan applied event={}", event);
                }
                case DUPLICATE -> { }
            }
        }
        if (events.size() < pageSize) after = end;
        if (!through.equals(after)) return 25;
        through = null;
        after = null;
        return intervalMs;
    }

    // Pace this entire replica during an outage. No command retry loop or publisher state changes.
    private long pause(String reason) {
        long delay = Math.max(intervalMs, 1000L << failures) + ThreadLocalRandom.current().nextLong(250);
        failures = Math.min(3, failures + 1);
        log.warn("Listing cache scan deferred cursor={} cause={} delayMs={}", after, reason, delay);
        return delay;
    }

    // A process-local snapshot for collection between scans. Restart resets both totals and cadence.
    ListingScanDiagnostics.Totals rejectionTotals() {
        return diagnostics.totals();
    }

    @PreDestroy
    void stop() {
        synchronized (this) {
            worker.shutdown();
        }
        try {
            if (!worker.awaitTermination(5, TimeUnit.SECONDS)) worker.shutdownNow();
        } catch (InterruptedException interrupted) {
            worker.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
