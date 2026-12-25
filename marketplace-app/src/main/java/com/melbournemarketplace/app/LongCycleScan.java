package com.melbournemarketplace.app;

import com.melbournemarketplace.listing.DraftListings;
import com.melbournemarketplace.listing.ListingDeadlines;
import com.melbournemarketplace.trade.TradeDeadlines;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Enable with marketplace.expiry.scan.enabled=true. The interval (30s) is the delay after each
 * drain, and page-size (100) bounds each query. Each clock uses at most one connection at a time.
 */
@Component
@ConditionalOnProperty(name = "marketplace.expiry.scan.enabled", havingValue = "true")
final class LongCycleScan {
    private static final Logger log = LoggerFactory.getLogger(LongCycleScan.class);
    private final ScheduledExecutorService workers = Executors.newScheduledThreadPool(3,
            Thread.ofPlatform().name("expiry-scan-", 1).factory());
    private final DraftListings clock;
    private final ListingDeadlines listings;
    private final TradeDeadlines trades;
    private final OfferExpiry offers;
    private final ListingWithdrawal withdrawal;
    private final TradeCompletion completion;
    private final TransactionTemplate transaction;
    private final long intervalMs;
    private final int pageSize;

    LongCycleScan(DraftListings clock, ListingDeadlines listings, TradeDeadlines trades, OfferExpiry offers,
                  ListingWithdrawal withdrawal, TradeCompletion completion, PlatformTransactionManager manager,
                  @Value("${marketplace.expiry.scan.interval:30s}") Duration interval,
                  @Value("${marketplace.expiry.scan.page-size:100}") int pageSize) {
        this.intervalMs = interval.toMillis();
        if (intervalMs < 1 || pageSize < 1 || pageSize > 1000) {
            throw new IllegalArgumentException("Invalid expiry scan interval or page size");
        }
        this.pageSize = pageSize;
        this.clock = clock;
        this.listings = listings;
        this.trades = trades;
        this.offers = offers;
        this.withdrawal = withdrawal;
        this.completion = completion;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        schedule("offer", trades::offers, TradeDeadlines.Offer::expiresAt,
                o -> offers.expireIfDue(o.id(), o.currentRound(), o.expiresAt(), trace()));
        schedule("listing", listings::page, ListingDeadlines.Due::expiresAt,
                l -> withdrawal.expireIfDue(l.id(), l.expiryGeneration(), l.expiresAt(), trace()));
        schedule("completion", trades::completions, TradeDeadlines.Completion::completionDueAt,
                t -> completion.expireIfDue(t.listingId(), t.id(), t.version(), t.completionDueAt(), trace()));
    }

    private static String trace() {
        return UUID.randomUUID().toString();
    }

    @FunctionalInterface
    private interface Page<T> {
        List<T> read(Instant cutoff, T after, int limit);
    }

    private <T> void schedule(String kind, Page<T> query, Function<T, Instant> deadline, Predicate<T> expire) {
        workers.scheduleWithFixedDelay(() -> {
            try {
                drain(kind, query, deadline, expire);
            } catch (RuntimeException failure) {
                // Keep the next wake scheduled if discovery fails.
                log.error("Expiry scan {} interrupted ({})", kind, failure.getClass().getSimpleName());
            }
        }, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
    }

    private <T> void drain(String kind, Page<T> query, Function<T, Instant> deadline, Predicate<T> expire) {
        var cutoff = clock.decisionTime();
        T after = null;
        int pages = 0;
        int expired = 0;
        int skipped = 0;
        int busy = 0;
        int failed = 0;
        long oldestLagMs = 0;
        while (!workers.isShutdown()) {
            var page = query.read(cutoff, after, pageSize);
            if (page.isEmpty()) break;
            if (pages == 0) oldestLagMs = Duration.between(deadline.apply(page.getFirst()), cutoff).toMillis();
            pages++;
            for (var row : page) {
                if (workers.isShutdown()) return;
                try {
                    boolean changed = transaction.execute(tx -> {
                        trades.limitLockWait();
                        return expire.test(row);
                    });
                    if (changed) expired++;
                    else skipped++;
                } catch (CannotAcquireLockException locked) {
                    busy++;
                } catch (RuntimeException failure) {
                    failed++;
                    log.warn("Expiry scan {} candidate failed ({})", kind, failure.getClass().getSimpleName());
                }
            }
            // Skip even a failed tail row until the next wake. Never retry in the same page.
            after = page.getLast();
            if (page.size() < pageSize) break;
        }
        log.info("Expiry scan {} cutoff={} pages={} expired={} skipped={} busy={} failed={} oldestLagMs={}",
                kind, cutoff, pages, expired, skipped, busy, failed, oldestLagMs);
    }

    @PreDestroy
    void stop() {
        workers.shutdown();
        try {
            if (!workers.awaitTermination(5, TimeUnit.SECONDS)) workers.shutdownNow();
        } catch (InterruptedException interrupted) {
            workers.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
