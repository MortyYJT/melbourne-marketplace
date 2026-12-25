package com.melbournemarketplace.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.EventEnvelope;
import com.melbournemarketplace.common.NotificationGaps;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "marketplace.notifications.scan.enabled", havingValue = "true")
final class ImmediateScan {
    private static final Logger log = LoggerFactory.getLogger(ImmediateScan.class);
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().name("immediate-scan").factory());
    private final NotificationGaps gaps;
    private final ImmediateNotifications notifications;
    private final ObjectMapper json;
    private final long intervalMs;
    private final int pageSize;
    private UUID through;
    private UUID after;

    ImmediateScan(NotificationGaps gaps, ImmediateNotifications notifications, ObjectMapper json,
                  @Value("${marketplace.notifications.scan.interval:1s}") Duration interval,
                  @Value("${marketplace.notifications.scan.page-size:50}") int pageSize) {
        this.intervalMs = interval.toMillis();
        if (intervalMs < 25 || pageSize < 1 || pageSize > 200) {
            throw new IllegalArgumentException("Invalid immediate scan interval or page size");
        }
        this.gaps = gaps;
        this.notifications = notifications;
        this.json = json;
        this.pageSize = pageSize;
        worker.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        worker.schedule(this::wake, intervalMs, TimeUnit.MILLISECONDS);
    }

    private void wake() {
        boolean more = false;
        try {
            more = page();
        } catch (RuntimeException failure) {
            log.error("Immediate scan deferred cause={}", failure.getClass().getSimpleName());
        }
        if (!worker.isShutdown()) worker.schedule(this::wake, more ? 25 : intervalMs, TimeUnit.MILLISECONDS);
    }

    private boolean page() {
        // A finite pass cannot chase new arrivals forever. Start over for late commits and failed rows.
        if (through == null) through = gaps.ceiling();
        if (through == null) return false;
        var end = gaps.windowEnd(after, through);
        if (end == null) end = through;
        var page = gaps.missing(after, end, NotificationGaps.TYPES, pageSize);
        long started = System.nanoTime();
        for (var source : page) {
            if (worker.isShutdown()) return false;
            deliver(source);
            after = source.eventId();
            if (System.nanoTime() - started >= TimeUnit.SECONDS.toNanos(1)) return true;
        }
        if (page.size() < pageSize) after = end;
        if (!through.equals(after)) return true;
        through = null;
        after = null;
        return false;
    }

    private void deliver(NotificationGaps.Source source) {
        try {
            var result = notifications.deliver(source.eventId().toString(), source.eventType(), source.envelope(json));
            switch (result) {
                case APPLIED, DUPLICATE -> log.info("Immediate scan event={} outcome={}", source.eventId(), result);
                case INVALID, UNMATCHED -> log.warn("Immediate scan event={} rejected={}", source.eventId(), result);
                case IGNORED -> log.debug("Immediate scan event={} ignored", source.eventId());
            }
        } catch (EventEnvelope.Invalid invalid) {
            log.warn("Immediate scan event={} rejected=INVALID", source.eventId());
        } catch (RuntimeException failure) {
            log.warn("Immediate scan event={} deferred cause={}", source.eventId(), failure.getClass().getSimpleName());
        }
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
