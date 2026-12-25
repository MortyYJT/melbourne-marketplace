package com.melbournemarketplace.app;

import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;

/** One budget per scanner lifetime. No event identifiers are retained between calls. */
final class ListingScanDiagnostics {
    private static final long INTERVAL = TimeUnit.MINUTES.toNanos(1);

    record Totals(long rejected, long suppressed, long pending) {}

    private final Logger log;
    private long rejected;
    private long suppressed;
    private long pending;
    private long lastReport;

    ListingScanDiagnostics(Logger log) {
        this.log = log;
    }

    synchronized void rejected(UUID event, long now) {
        rejected++;
        if (rejected == 1 || now - lastReport >= INTERVAL) {
            report(now, event);
        } else {
            suppressed++;
            pending++;
        }
    }

    // A quiet scan can close the last interval without another rejection.
    synchronized void reportIfDue(long now) {
        if (pending > 0 && now - lastReport >= INTERVAL) report(now, null);
    }

    private void report(long now, UUID example) {
        lastReport = now;
        long count = pending;
        pending = 0;
        try {
            if (example == null) {
                log.warn("Listing cache scan rejection summary suppressed={} total={}", count, rejected);
            } else {
                log.warn("Listing cache scan rejected event={} suppressed={} total={}", example, count, rejected);
            }
        } catch (RuntimeException ignored) {
            // Logging is best effort. Preserve counters and cadence without deferring unrelated deliveries.
        }
    }

    synchronized Totals totals() {
        return new Totals(rejected, suppressed, pending);
    }
}
