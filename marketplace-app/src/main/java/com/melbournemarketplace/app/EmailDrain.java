package com.melbournemarketplace.app;

import com.melbournemarketplace.app.EmailDispatch.Outcome;
import com.melbournemarketplace.app.EmailDispatch.Proof;
import com.melbournemarketplace.app.EmailReceiver.Envelope;
import com.melbournemarketplace.app.EmailReceiver.Observation;
import com.melbournemarketplace.notification.EmailDeliveries;
import com.melbournemarketplace.notification.EmailWork;
import com.melbournemarketplace.notification.EmailWork.Slot;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "marketplace.email.drain.enabled", havingValue = "true")
final class EmailDrain {
    private static final Logger log = LoggerFactory.getLogger(EmailDrain.class);
    private enum Lane { IMMEDIATE, EXPIRED, UNKNOWN, OFFERS }

    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().name("email-drain").factory());
    private final EmailDeliveries clock;
    private final EmailWork work;
    private final EmailBatchFreezer freezer;
    private final EmailDispatch dispatch;
    private final EmailReceiver receiver;
    private final long intervalMs;
    private final int pageSize;
    private final List<Pass> passes;

    EmailDrain(EmailDeliveries clock, EmailWork work, EmailBatchFreezer freezer, EmailDispatch dispatch,
               ObjectProvider<EmailReceiver> receivers,
               @Value("${marketplace.email.drain.interval:250ms}") Duration interval,
               @Value("${marketplace.email.drain.page-size:8}") int pageSize) {
        this.clock = clock;
        this.work = work;
        this.freezer = freezer;
        this.dispatch = dispatch;
        this.receiver = receivers.getIfUnique();
        this.intervalMs = interval.toMillis();
        this.pageSize = pageSize;
        if (intervalMs < 25 || pageSize < 1 || pageSize > 50) {
            throw new IllegalArgumentException("Invalid email drain interval or page size");
        }
        passes = List.of(new Pass(Lane.IMMEDIATE), new Pass(Lane.EXPIRED), new Pass(Lane.UNKNOWN), new Pass(Lane.OFFERS));
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        if (receiver == null) {
            log.warn("Email drain disabled without a unique receiver");
            return;
        }
        worker.scheduleWithFixedDelay(this::cycle, 0, intervalMs, TimeUnit.MILLISECONDS);
    }

    private void cycle() {
        for (var pass : passes) {
            if (worker.isShutdown()) return;
            try {
                pass.page();
            } catch (RuntimeException failure) {
                log.warn("Email work deferred lane={} cause={}", pass.lane, failure.getClass().getSimpleName());
            }
        }
    }

    // A fixed horizon gives each lane a finite pass. Advance even on a failed or busy key.
    private final class Pass {
        private final Lane lane;
        private Instant through;
        private Slot after;

        Pass(Lane lane) {
            this.lane = lane;
        }

        void page() {
            if (through == null) through = clock.now();
            var page = switch (lane) {
                case EXPIRED -> work.expired(through, after, pageSize);
                case UNKNOWN -> work.uncertain(through, after, pageSize);
                case IMMEDIATE, OFFERS -> work.pending(lane == Lane.OFFERS, through, after, pageSize);
            };
            long started = System.nanoTime();
            for (var slot : page) {
                if (worker.isShutdown()) return;
                after = slot;
                switch (lane) {
                    case EXPIRED -> dispatch.recover(slot.key());
                    case UNKNOWN -> reconcile(slot.key());
                    case IMMEDIATE, OFFERS -> deliver(slot);
                }
                if (System.nanoTime() - started >= TimeUnit.MILLISECONDS.toNanos(150)) return;
            }
            if (page.size() < pageSize) {
                through = null;
                after = null;
            }
        }
    }

    private void deliver(Slot slot) {
        String key = slot.freeze() ? freezer.freeze(UUID.fromString(slot.key())) : slot.key();
        if (key == null) return;
        var claim = dispatch.claim(key);
        if (claim.outcome() != Outcome.CLAIMED) return;
        var envelope = claim.envelope();
        if (dispatch.authorize(claim).outcome() != Outcome.MARKED) return;
        Proof proof;
        try {
            proof = proof(envelope, receiver.submit(envelope));
        } catch (RuntimeException uncertain) {
            proof = null;
        }
        dispatch.finish(key, claim.token(), proof);
    }

    private void reconcile(String key) {
        var reservation = dispatch.reserveLookup(key);
        if (reservation.outcome() != Outcome.LOOKUP) return;
        var expected = reservation.envelope();
        var observations = receiver.lookup(key, expected.attempt()).stream().distinct().toList();
        if (observations.size() != 1) return;
        var proof = proof(expected, observations.getFirst());
        if (proof != null) dispatch.reconcile(key, List.of(proof));
    }

    private Proof proof(Envelope expected, Observation observed) {
        if (observed == null || !expected.equals(observed.envelope())) return null;
        return new Proof(expected.key(), expected.attempt(), observed.verdict(), observed.reference());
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
