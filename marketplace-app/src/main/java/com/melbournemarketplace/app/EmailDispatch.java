package com.melbournemarketplace.app;

import com.melbournemarketplace.notification.EmailDeliveries;
import com.melbournemarketplace.notification.EmailDeliveries.State;
import com.melbournemarketplace.notification.FrozenEmail;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Local transitions only. No transport is connected to this service. */
@Service
public class EmailDispatch {
    public enum Outcome { CLAIMED, MARKED, RECOVERED, REVIEW_REQUIRED, SENT, SKIPPED, UNKNOWN, FAILED,
                          RETRY, BUSY, INVALID, UNCHANGED }
    public enum Verdict { ACCEPTED, TRANSIENT_REFUSAL, PERMANENT_REFUSAL, UNCERTAIN }
    public record Proof(String key, int attempt, Verdict verdict, UUID reference) {}
    public record Change(Outcome outcome, UUID token, int attempts) {}
    public record Snapshot(String status, int attempts, String reference) {}

    private record Decision(Outcome outcome, State state) {}

    private final EmailDeliveries deliveries;
    private final TransactionTemplate transaction;
    private final Duration lease;
    private final ReminderEmailReview reviews;

    EmailDispatch(EmailDeliveries deliveries, PlatformTransactionManager manager, ReminderEmailReview reviews,
                  @Value("${marketplace.email.lease:30s}") Duration lease) {
        if (!lease.isPositive() || lease.getNano() % 1000 != 0) {
            throw new IllegalArgumentException("Use a positive email lease in whole microseconds.");
        }
        this.lease = lease;
        this.reviews = reviews;
        this.deliveries = deliveries;
        this.transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public Change claim(String key) {
        return change(key, (group, now) -> {
            var state = group.state();
            if (!state.status().equals("PENDING") || now.isBefore(state.due())) return null;
            var claim = new State("SENDING", state.attempts(), null, UUID.randomUUID(), now.plus(lease),
                    "CLAIMED", null, null);
            return new Decision(Outcome.CLAIMED, claim);
        });
    }

    public Change recover(String key) {
        return change(key, (group, now) -> {
            var state = group.state();
            if (!state.status().equals("SENDING") || now.isBefore(state.until())) return null;
            if ("HANDOFF".equals(state.reason())) return unknown(state.attempts());
            var pending = new State("PENDING", state.attempts(), now, null, null, null, null, null);
            return new Decision(Outcome.RECOVERED, pending);
        });
    }

    public Change skip(String key, UUID token) {
        return change(key, (group, now) -> {
            var state = group.state();
            if (!state.ownedBy(token, now) || !"CLAIMED".equals(state.reason())) return null;
            return invalidated(state);
        });
    }

    /** Only a fresh MARKED return permits the test recorder to run, after this transaction commits. */
    public Change mark(String key, UUID token) {
        return change(key, (group, now) -> {
            var state = group.state();
            if (!state.ownedBy(token, now) || !"CLAIMED".equals(state.reason())) return null;
            if (group.reminder()) return new Decision(Outcome.REVIEW_REQUIRED, null);
            return handoff(state);
        });
    }

    /** The only path to a reminder marker. Missing proof leaves the original lease untouched. */
    public Change review(String key, UUID token) {
        return locked(() -> {
            var review = reviews.lock(key);
            if (review == null) return new Change(Outcome.INVALID, null, 0);
            return apply(key, (group, now) -> {
                var state = group.state();
                if (!state.ownedBy(token, now) || !"CLAIMED".equals(state.reason())) return null;
                if (!group.type().equals(review.notice().node())) return new Decision(Outcome.INVALID, null);
                if (now.isBefore(review.job().dueAt())) return null;
                return review.eligible(now) ? handoff(state) : invalidated(state);
            });
        });
    }

    private Decision invalidated(State state) {
        var skipped = new State("SKIPPED", state.attempts(), null, null, null, "INVALIDATED", null, null);
        return new Decision(Outcome.SKIPPED, skipped);
    }

    private Decision handoff(State state) {
        var marked = new State("SENDING", state.attempts() + 1, null, state.owner(), state.until(), "HANDOFF", null, null);
        return new Decision(Outcome.MARKED, marked);
    }

    public Change finish(String key, UUID token, Proof proof) {
        return change(key, (group, now) -> {
            var state = group.state();
            if (!state.ownedBy(token, now) || !"HANDOFF".equals(state.reason())) return null;
            return resolve(group, now, proof);
        });
    }

    public Change reconcile(String key, List<Proof> proofs) {
        var distinct = proofs.stream().distinct().toList();
        return change(key, (group, now) -> {
            if (!group.state().status().equals("UNKNOWN") || distinct.size() != 1) return null;
            var next = resolve(group, now, distinct.getFirst());
            return next.outcome() == Outcome.UNKNOWN ? null : next;
        });
    }

    private Decision resolve(FrozenEmail group, Instant now, Proof proof) {
        int attempts = group.state().attempts();
        if (proof == null || proof.verdict() == null || !group.key().equals(proof.key()) || attempts != proof.attempt()
                || (proof.verdict() == Verdict.ACCEPTED) != (proof.reference() != null)) return unknown(attempts);
        return switch (proof.verdict()) {
            case ACCEPTED -> new Decision(Outcome.SENT,
                    new State("SENT", attempts, null, null, null, null, proof.reference().toString(), now));
            case UNCERTAIN -> unknown(attempts);
            case PERMANENT_REFUSAL -> failed(attempts, "PERMANENT_REFUSAL");
            case TRANSIENT_REFUSAL -> {
                if (attempts == 4) yield failed(attempts, "RETRY_EXHAUSTED");
                var retry = now.plusSeconds(1L << (attempts - 1)).plusMillis(ThreadLocalRandom.current().nextInt(101));
                yield new Decision(Outcome.RETRY,
                        new State("PENDING", attempts, retry, null, null, "TRANSIENT_REFUSAL", null, null));
            }
        };
    }

    private Decision failed(int attempts, String reason) {
        return new Decision(Outcome.FAILED,
                new State("FAILED", attempts, null, null, null, reason, null, null));
    }

    private Decision unknown(int attempts) {
        return new Decision(Outcome.UNKNOWN,
                new State("UNKNOWN", attempts, null, null, null, "UNCONFIRMED", null, null));
    }

    /** A lost commit reply calls for a fresh read. A snapshot never grants handoff permission. */
    public Snapshot inspect(String key) {
        return transaction.execute(tx -> {
            deliveries.limitWait();
            var rows = deliveries.lock(key);
            if (rows.isEmpty()) return null;
            var group = FrozenEmail.from(key, rows);
            if (group == null) return null;
            var state = group.state();
            return new Snapshot(state.status(), state.attempts(), state.reference());
        });
    }

    private Change change(String key, BiFunction<FrozenEmail, Instant, Decision> decide) {
        return locked(() -> apply(key, decide));
    }

    private Change apply(String key, BiFunction<FrozenEmail, Instant, Decision> decide) {
        var rows = deliveries.lock(key);
        if (rows.isEmpty()) return new Change(Outcome.UNCHANGED, null, 0);
        var group = FrozenEmail.from(key, rows);
        if (group == null) return new Change(Outcome.INVALID, null, 0);
        var decision = decide.apply(group, deliveries.now());
        if (decision == null) return new Change(Outcome.UNCHANGED, null, group.state().attempts());
        var next = decision.state();
        if (next == null) return new Change(decision.outcome(), null, group.state().attempts());
        if (deliveries.save(key, next) != rows.size()) {
            throw new IllegalStateException("Frozen email membership changed");
        }
        var token = decision.outcome() == Outcome.CLAIMED ? next.owner() : null;
        return new Change(decision.outcome(), token, next.attempts());
    }

    private Change locked(Supplier<Change> work) {
        try {
            return transaction.execute(tx -> {
                deliveries.limitWait();
                return work.get();
            });
        } catch (CannotAcquireLockException busy) {
            return new Change(Outcome.BUSY, null, 0);
        }
    }
}
