package com.melbournemarketplace.app;

import com.melbournemarketplace.common.ReminderJobs;
import com.melbournemarketplace.common.ReminderJobs.Candidate;
import com.melbournemarketplace.listing.DraftListings;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "marketplace.reminders.scan.enabled", havingValue = "true")
final class ReminderScan {
    private static final Logger log = LoggerFactory.getLogger(ReminderScan.class);
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("reminder-scan").factory());
    private final DraftListings clock;
    private final ReminderJobs jobs;
    private final ReminderDispatch dispatch;
    private final long intervalMs;
    private final int pageSize;

    ReminderScan(DraftListings clock, ReminderJobs jobs, ReminderDispatch dispatch,
                 @Value("${marketplace.reminders.scan.interval:30s}") Duration interval,
                 @Value("${marketplace.reminders.scan.page-size:100}") int pageSize) {
        intervalMs = interval.toMillis();
        if (intervalMs < 1 || pageSize < 1 || pageSize > 1000) {
            throw new IllegalArgumentException("Invalid reminder scan interval or page size");
        }
        this.pageSize = pageSize;
        this.clock = clock;
        this.jobs = jobs;
        this.dispatch = dispatch;
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        worker.scheduleWithFixedDelay(this::wake, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
    }

    @FunctionalInterface
    private interface Page {
        List<Candidate> read(Instant cutoff, Candidate after, int limit);
    }

    private record Cursor(Page query, Candidate after) {}

    private void wake() {
        try {
            drain(clock.decisionTime());
        } catch (RuntimeException failure) {
            log.error("Reminder scan interrupted ({})", failure.getClass().getSimpleName());
        }
    }

    private void drain(Instant cutoff) {
        // Give every source a turn before reading another page of the backlog.
        var cursors = new ArrayList<>(List.of(new Cursor(jobs::pending, null),
                new Cursor(jobs::abandoned, null), new Cursor(jobs::retryable, null)));
        int pages = 0, triggered = 0, skipped = 0, retry = 0, failed = 0;
        while (!cursors.isEmpty() && !worker.isShutdown()) {
            var cursor = cursors.removeFirst();
            var page = cursor.query().read(cutoff, cursor.after(), pageSize);
            if (page.isEmpty()) continue;
            pages++;
            for (var row : page) {
                if (worker.isShutdown()) return;
                try {
                    switch (dispatch.scan(row.id())) {
                        case TRIGGERED -> triggered++;
                        case RETRY -> retry++;
                        case HANDLED, SKIPPED, UNMATCHED -> skipped++;
                    }
                } catch (RuntimeException failure) {
                    failed++;
                    log.warn("Reminder job={} deferred ({})", row.id(), failure.getClass().getSimpleName());
                }
            }
            // A busy or failed candidate can be retried on the next wake, even at page size one.
            if (page.size() == pageSize) cursors.add(new Cursor(cursor.query(), page.getLast()));
        }
        log.info("Reminder scan cutoff={} pages={} triggered={} skipped={} retry={} failed={}",
                cutoff, pages, triggered, skipped, retry, failed);
    }

    @PreDestroy
    void stop() {
        worker.shutdown();
        try {
            if (!worker.awaitTermination(5, TimeUnit.SECONDS)) worker.shutdownNow();
        } catch (InterruptedException interrupted) {
            worker.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
