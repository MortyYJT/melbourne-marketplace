package com.melbournemarketplace.app;

import com.melbournemarketplace.app.ReminderSkipCounts.Path;
import com.melbournemarketplace.app.ReminderSkipCounts.Reason;
import com.melbournemarketplace.common.Ids;
import com.melbournemarketplace.common.Inbox;
import com.melbournemarketplace.common.ReminderDue;
import com.melbournemarketplace.common.ReminderJobs;
import com.melbournemarketplace.common.ReminderJobs.Job;
import com.melbournemarketplace.listing.DraftListings;
import com.melbournemarketplace.listing.ReservationListings;
import com.melbournemarketplace.listing.ReservationListings.Stock;
import com.melbournemarketplace.notification.ReminderNotifications;
import com.melbournemarketplace.notification.ReminderNotifications.Notice;
import com.melbournemarketplace.trade.Reservations;
import com.melbournemarketplace.trade.Reservations.Active;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ReminderDispatch {
    public enum Result { TRIGGERED, SKIPPED, HANDLED, RETRY, UNMATCHED }

    private final TransactionTemplate transaction;
    private final Inbox inbox;
    private final ReminderJobs jobs;
    private final ReservationListings listings;
    private final Reservations trades;
    private final DraftListings clock;
    private final ReminderNotifications notifications;
    private final ReminderSkipCounts skips;

    ReminderDispatch(PlatformTransactionManager manager, Inbox inbox, ReminderJobs jobs, ReservationListings listings,
                     Reservations trades, DraftListings clock, ReminderNotifications notifications,
                     ReminderSkipCounts skips) {
        this.skips = skips;
        this.transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.inbox = inbox;
        this.jobs = jobs;
        this.listings = listings;
        this.trades = trades;
        this.clock = clock;
        this.notifications = notifications;
    }

    /** Retry an early or busy delivery. Unexpected storage errors propagate after rollback. */
    public Result deliver(ReminderDue signal) {
        if (signal.eventId() == null) return Result.UNMATCHED;
        return jobs.findSignal(signal).filter(job -> job.signal(signal.eventId()).equals(signal))
                .map(job -> dispatch(job, signal.eventId())).orElse(Result.UNMATCHED);
    }

    /** A scan uses the durable job UUID as its source even after the scheduled Outbox event ages out. */
    public Result scan(UUID jobId) {
        return jobs.find(jobId).map(job -> dispatch(job, null)).orElse(Result.UNMATCHED);
    }

    private Result dispatch(Job candidate, UUID event) {
        try {
            return transaction.execute(tx -> {
                if (event == null) jobs.limitScanWait();
                else inbox.limitLockWait();
                if (event != null && inbox.record("reminder-v1", event) == 0) return Result.HANDLED;
                var result = process(candidate, event);
                if (result == Result.RETRY || result == Result.UNMATCHED) tx.setRollbackOnly();
                return result;
            });
        } catch (CannotAcquireLockException busy) {
            return Result.RETRY;
        }
    }

    private Result process(Job candidate, UUID event) {
        var source = event == null ? candidate.id() : event;
        // The first read only routes the lock request. Recheck the entire clock under the final job lock.
        var listingId = candidate.subjectType().equals("LISTING") ? candidate.subjectId()
                : trades.locate(candidate.subjectId()).map(p -> p.listingId()).orElse(null);
        var stock = listingId == null ? null : listings.lock(listingId).orElse(null);
        Active trade = null;
        if (stock != null && candidate.subjectType().equals("TRADE")
                && candidate.subjectId().equals(stock.activeTradeId())) {
            trade = trades.lockTrade(stock.id(), candidate.subjectId()).orElseThrow();
        }
        var job = jobs.lock(candidate.id()).orElse(null);
        if (job == null || !job.signal(source).equals(candidate.signal(source))) return Result.UNMATCHED;
        if (job.finished()) return Result.HANDLED;
        var now = clock.decisionTime();
        if (job.deferred(now)) return Result.RETRY;

        var audience = audience(job, stock, trade, now);
        var result = audience.reason() == null ? Result.TRIGGERED : Result.SKIPPED;
        if (jobs.finish(job, result.name(), result == Result.TRIGGERED ? source : null) != 1) {
            throw new IllegalStateException("Reminder job changed under lock");
        }
        if (result == Result.SKIPPED) {
            ReminderSkipCounts.afterCommit(skips, event == null ? Path.SCAN : Path.SIGNAL, audience.reason());
        }
        for (var user : audience.recipients()) {
            var notice = new Notice(Ids.newId(), user, source, job.subjectType(), job.subjectId(), job.node(), job.generation());
            notifications.record(notice, notice.businessKey(), now, job.id());
            if (!job.node().equals("RESERVED_DAY_3")) notifications.queueEmail(Ids.newId(), notice.id(), now);
        }
        return result;
    }

    record Audience(List<UUID> recipients, Reason reason) {
        static Audience skip(Reason reason) {
            return new Audience(List.of(), reason);
        }

        static Audience sendTo(UUID... users) {
            return new Audience(List.of(users), null);
        }
    }

    // The first failed condition determines the reason for both dispatch and email review.
    static Audience audience(Job job, Stock stock, Active trade, Instant now) {
        if (stock == null) return Audience.skip(Reason.MISSING_SUBJECT);
        if (job.validUntil() != null && !now.isBefore(job.validUntil())) return Audience.skip(Reason.ELAPSED);
        if (job.subjectType().equals("LISTING")) {
            if (!job.node().equals("LISTING_LAST_3D") || !stock.status().equals("AVAILABLE")) {
                return Audience.skip(Reason.STATE);
            }
            if (stock.expiryGeneration() != job.generation()) return Audience.skip(Reason.GENERATION);
            if (!stock.expiresAt().equals(job.validUntil())) return Audience.skip(Reason.DEADLINE);
            return Audience.sendTo(stock.sellerId());
        }
        if (trade == null) return Audience.skip(Reason.REPLACED_TRADE);
        if (!stock.status().equals("RESERVED")) return Audience.skip(Reason.STATE);
        if (trade.version() != job.generation()) return Audience.skip(Reason.VERSION);
        if (!trade.sellerId().equals(stock.sellerId())) return Audience.skip(Reason.RECIPIENT);
        if (trade.listingVersionNo() != stock.contentVersion()) return Audience.skip(Reason.VERSION);
        return switch (job.node()) {
            case "RESERVATION_LAST_2H" -> {
                if (!trade.status().equals("PENDING_CONFIRMATION")) yield Audience.skip(Reason.STATE);
                if (!trade.reservationDueAt().equals(job.validUntil())) yield Audience.skip(Reason.DEADLINE);
                yield Audience.sendTo(trade.buyerId());
            }
            case "RESERVED_DAY_3", "RESERVED_DAY_7" -> trade.status().equals("RESERVED")
                    && trade.buyerConfirmedAt() == null && trade.sellerConfirmedAt() == null
                    ? Audience.sendTo(trade.buyerId(), trade.sellerId()) : Audience.skip(Reason.STATE);
            case "COMPLETION_LAST_24H" -> {
                if (!trade.status().equals("PENDING_COMPLETION")) yield Audience.skip(Reason.STATE);
                if (!trade.completionDueAt().equals(job.validUntil())) yield Audience.skip(Reason.DEADLINE);
                yield Audience.sendTo(trade.buyerConfirmedAt() == null ? trade.buyerId() : trade.sellerId());
            }
            default -> Audience.skip(Reason.STATE);
        };
    }
}
