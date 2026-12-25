package com.melbournemarketplace.app;

import com.melbournemarketplace.listing.DraftListings;
import com.melbournemarketplace.trade.ReservationCandidates;
import com.melbournemarketplace.trade.ReservationCandidates.Candidate;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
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

@Component
@ConditionalOnProperty(name = "marketplace.reservations.scan.enabled", havingValue = "true")
final class ReservationScan {
    private static final Logger log = LoggerFactory.getLogger(ReservationScan.class);
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("reservation-scan").factory());
    private final DraftListings clock;
    private final ReservationCandidates candidates;
    private final ReservationExpiry expiry;
    private final TransactionTemplate transaction;
    private final Duration interval;
    private final int pageSize;

    ReservationScan(DraftListings clock, ReservationCandidates candidates, ReservationExpiry expiry,
                    PlatformTransactionManager manager,
                    @Value("${marketplace.reservations.scan.interval:10s}") Duration interval,
                    @Value("${marketplace.reservations.scan.page-size:100}") int pageSize) {
        if (interval.toMillis() < 1 || pageSize < 1 || pageSize > 1000) {
            throw new IllegalArgumentException("Invalid reservation scan interval or page size");
        }
        this.clock = clock;
        this.candidates = candidates;
        this.expiry = expiry;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.interval = interval;
        this.pageSize = pageSize;
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        worker.scheduleWithFixedDelay(this::wake, interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void stop() {
        worker.shutdownNow();
    }

    private void wake() {
        try {
            drain(clock.decisionTime());
        } catch (RuntimeException failure) {
            // An uncaught exception would suppress all subsequent scheduled executions.
            log.error("Reservation scan interrupted ({})", failure.getClass().getSimpleName());
        }
    }

    private void drain(Instant cutoff) {
        long start = System.nanoTime();
        Candidate after = null;
        int pages = 0;
        int expired = 0;
        int skipped = 0;
        int busy = 0;
        int failed = 0;
        long oldestLagMs = 0;
        while (!worker.isShutdown()) {
            var page = candidates.page(cutoff, after, pageSize);
            if (page.isEmpty()) break;
            if (pages == 0) oldestLagMs = Duration.between(page.getFirst().reservationDueAt(), cutoff).toMillis();
            pages++;
            log.debug("Reservation scan selection cutoff={} page={} candidates={}", cutoff, pages, page.size());
            for (var candidate : page) {
                if (worker.isShutdown()) return;
                try {
                    if (process(candidate) == ReservationExpiry.Outcome.EXPIRED) expired++;
                    else skipped++;
                } catch (CannotAcquireLockException locked) {
                    busy++;
                } catch (RuntimeException failure) {
                    failed++;
                    log.warn("Reservation scan candidate failed ({})", failure.getClass().getSimpleName());
                }
            }
            // Move past failed rows too. A new wake starts at the head with a new cutoff.
            after = page.getLast();
            if (page.size() < pageSize) break;
        }
        log.info("Reservation scan cutoff={} pages={} expired={} skipped={} busy={} failed={} oldestLagMs={} elapsedMs={}",
                cutoff, pages, expired, skipped, busy, failed, oldestLagMs,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
    }

    private ReservationExpiry.Outcome process(Candidate candidate) {
        return transaction.execute(tx -> {
            candidates.limitLockWait();
            return expiry.check(candidate.listingId(), candidate.id(), candidate.version(),
                    candidate.reservationDueAt(), UUID.randomUUID().toString(), "SCAN");
        });
    }
}
