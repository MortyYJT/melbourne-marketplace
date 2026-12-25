package com.melbournemarketplace.app;

import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** Requires the RocketMQ producer. The publisher never reopens failed rows. */
@Component
@ConditionalOnProperty(name = "marketplace.outbox.publisher.enabled", havingValue = "true")
final class OutboxPublisher {
    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().name("outbox-publisher").factory());
    private final RocketOutbox rocket;
    private final long idleMs;
    private int failures;

    OutboxPublisher(RocketOutbox rocket, @Value("${marketplace.outbox.publisher.idle:250ms}") Duration idle,
                    @Value("${marketplace.outbox.lease-seconds:30}") int leaseSeconds) {
        this.rocket = rocket;
        idleMs = idle.toMillis();
        if (idleMs < 1 || leaseSeconds * 1000L <= RocketOutbox.SEND_TIMEOUT_MS) {
            throw new IllegalArgumentException("Publisher needs a positive idle delay and a lease longer than the send timeout");
        }
        worker.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        schedule(0);
    }

    private synchronized void schedule(long delayMs) {
        if (!worker.isShutdown()) worker.schedule(this::publish, delayMs, TimeUnit.MILLISECONDS);
    }

    private void publish() {
        long delay;
        try {
            // Lease only the next call. No batch tail spends its lease waiting for transport.
            var batch = rocket.dispatch(1);
            if (batch.sent() == 1) {
                failures = 0;
                delay = 0;
            } else if (batch.claimed() == 0) {
                delay = idleMs;
            } else {
                delay = pause("unconfirmed or stale");
            }
        } catch (RuntimeException failure) {
            // Includes claim and write-back errors. Do not log SQL, message bodies or connection details.
            delay = pause(failure.getClass().getSimpleName());
        }
        schedule(delay);
    }

    private long pause(String reason) {
        // Pace probes across the whole backlog independently of each event's persisted retry clock.
        long delay = Math.max(idleMs, 1000L << failures);
        failures = Math.min(3, failures + 1);
        log.warn("Outbox publisher paused for {} ms ({})", delay, reason);
        return delay;
    }

    @EventListener(ContextClosedEvent.class)
    synchronized void stop() {
        worker.shutdown();
    }

    @PreDestroy
    void close() {
        stop();
        try {
            if (!worker.awaitTermination(5, TimeUnit.SECONDS)) worker.shutdownNow();
        } catch (InterruptedException interrupted) {
            worker.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
