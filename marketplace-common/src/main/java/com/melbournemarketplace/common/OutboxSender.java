package com.melbournemarketplace.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.OutboxQueue.Claim;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class OutboxSender {
    private static final Logger LOG = LoggerFactory.getLogger(OutboxSender.class);
    private static final int MAX_ATTEMPTS = 4;
    private final OutboxQueue queue;
    private final TransactionTemplate transaction;
    private final ObjectMapper json;
    private final int leaseSeconds;

    OutboxSender(OutboxQueue queue, PlatformTransactionManager manager, ObjectMapper json,
                 @Value("${marketplace.outbox.lease-seconds:30}") int leaseSeconds) {
        this.queue = queue;
        this.transaction = new TransactionTemplate(manager);
        this.json = json;
        if (leaseSeconds <= 0) throw new IllegalArgumentException("Lease must be positive");
        this.leaseSeconds = leaseSeconds;
    }

    public record Batch(int claimed, int sent, int pending, int failed, int stale) {}

    @FunctionalInterface
    public interface Transport {
        /** Return true only for an acknowledged delivery. A lost reply can cause redelivery. */
        boolean send(String envelope);
    }

    public record Delivery(UUID eventId, String eventType, String envelope, Instant timerTarget) {}

    @FunctionalInterface
    public interface BrokerTransport {
        boolean send(Delivery delivery);
    }

    @Transactional(propagation = Propagation.NEVER)
    public Batch dispatchWithTimers(int limit, int lookaheadSeconds, BrokerTransport broker) {
        if (lookaheadSeconds < 1 || lookaheadSeconds > 43200) {
            throw new IllegalArgumentException("Timer window must be between one second and twelve hours");
        }
        return run(limit, lookaheadSeconds, broker);
    }

    private enum Result { SENT, PENDING, FAILED, STALE }

    @Transactional(propagation = Propagation.NEVER)
    public Batch dispatch(int limit, Transport transport) {
        return run(limit, 0, delivery -> transport.send(delivery.envelope()));
    }

    private Batch run(int limit, int lookaheadSeconds, BrokerTransport broker) {
        if (limit < 1 || limit > 20) throw new IllegalArgumentException("Batch size must be 1 to 20");
        var claims = transaction.execute(tx -> claim(limit, lookaheadSeconds));
        int sent = 0, pending = 0, failed = 0, stale = 0;
        for (var claim : claims) {
            switch (deliver(claim, lookaheadSeconds, broker)) {
                case SENT -> sent++;
                case PENDING -> pending++;
                case FAILED -> failed++;
                case STALE -> stale++;
            }
        }
        return new Batch(claims.size(), sent, pending, failed, stale);
    }

    private List<Claim> claim(int limit, int lookaheadSeconds) {
        var now = queue.now();
        var ids = new ArrayList<>(queue.expired(now, limit));
        if (ids.size() < limit) ids.addAll(queue.due(now, limit - ids.size()));
        if (ids.size() < limit) ids.addAll(queue.immediate(now, limit - ids.size()));
        if (lookaheadSeconds > 0 && ids.size() < limit) {
            ids.addAll(queue.timers(now, now.plusSeconds(lookaheadSeconds), limit - ids.size()));
        }
        return ids.isEmpty() ? List.of() : queue.claim(ids, leaseSeconds);
    }

    private Result deliver(Claim claim, int lookaheadSeconds, BrokerTransport broker) {
        if (claim.attempts() >= MAX_ATTEMPTS) return finish(claim, Result.FAILED, "RETRY_EXHAUSTED", 0);
        String envelope;
        try {
            envelope = EventEnvelope.encode(json, claim);
        } catch (EventEnvelope.Invalid invalid) {
            return finish(claim, Result.FAILED, "INVALID_ENVELOPE", 0);
        }
        Instant checked = transaction.execute(tx -> queue.beginAttempt(claim, lookaheadSeconds));
        if (checked == null) return Result.STALE;
        // A target may elapse while waiting behind another message in this batch.
        var timer = claim.deliverAt() != null && claim.deliverAt().isAfter(checked) ? claim.deliverAt() : null;
        var delivery = new Delivery(claim.eventId(), claim.eventType(), envelope, timer);
        boolean accepted;
        try {
            accepted = broker.send(delivery);
        } catch (RuntimeException unavailable) {
            // Transport exceptions may contain credentials or the entire message.
            accepted = false;
        }
        if (accepted) return finish(claim, Result.SENT, null, 0);
        if (claim.attempts() + 1 >= MAX_ATTEMPTS) return finish(claim, Result.FAILED, "RETRY_EXHAUSTED", 0);
        int delay = (1000 << claim.attempts()) + ThreadLocalRandom.current().nextInt(251);
        return finish(claim, Result.PENDING, "TRANSPORT_FAILURE", delay);
    }

    private Result finish(Claim claim, Result result, String error, int delay) {
        int updated = transaction.execute(tx -> queue.finish(claim, result.name(), error, delay));
        if (updated == 0) return Result.STALE;
        if (result == Result.FAILED) LOG.warn("Outbox event {} failed with {}", claim.eventId(), error);
        return result;
    }

    @Transactional
    public boolean replay(UUID event) {
        return queue.replay(event) == 1;
    }
}
