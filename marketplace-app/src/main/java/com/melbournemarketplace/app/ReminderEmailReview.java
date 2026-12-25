package com.melbournemarketplace.app;

import com.melbournemarketplace.app.ReminderSkipCounts.Reason;
import com.melbournemarketplace.common.ReminderJobs;
import com.melbournemarketplace.common.ReminderJobs.Job;
import com.melbournemarketplace.listing.ReservationListings;
import com.melbournemarketplace.listing.ReservationListings.Stock;
import com.melbournemarketplace.notification.ReminderNotifications;
import com.melbournemarketplace.notification.ReminderNotifications.Email;
import com.melbournemarketplace.trade.NotificationHistory;
import com.melbournemarketplace.trade.Reservations;
import com.melbournemarketplace.trade.Reservations.Active;
import java.time.Instant;
import org.springframework.stereotype.Component;

@Component
final class ReminderEmailReview {
    record Review(Email notice, Job job, Stock stock, Active trade) {
        boolean eligible(Instant now) {
            return !now.isBefore(job.dueAt()) && skipReason(now) == null;
        }

        Reason skipReason(Instant now) {
            var audience = ReminderDispatch.audience(job, stock, trade, now);
            if (audience.reason() != null) return audience.reason();
            return audience.recipients().contains(notice.user()) ? null : Reason.RECIPIENT;
        }
    }

    private final ReminderNotifications notices;
    private final ReservationListings listings;
    private final Reservations trades;
    private final ReminderJobs jobs;
    private final NotificationHistory history;

    ReminderEmailReview(ReminderNotifications notices, ReservationListings listings, Reservations trades,
                        ReminderJobs jobs, NotificationHistory history) {
        this.notices = notices;
        this.listings = listings;
        this.trades = trades;
        this.jobs = jobs;
        this.history = history;
    }

    // Only route on the first read. The caller takes the delivery lock last and samples time afterwards.
    Review lock(String key) {
        var target = notices.route(key).orElse(null);
        if (target == null) return null;
        boolean listing = "LISTING".equals(target.subjectType());
        var id = listing ? target.subject() : trades.locate(target.subject()).map(p -> p.listingId()).orElse(null);
        if (id == null) return null;
        var stock = listings.lock(id).orElse(null);
        if (stock == null) return null;
        Active trade = null;
        if (!listing && target.subject().equals(stock.activeTradeId())) {
            trade = trades.lockTrade(id, target.subject()).orElse(null);
            if (trade == null) return null;
        }
        var job = jobs.lockOriginal(target.subjectType(), target.subject(), target.node(), target.generation()).orElse(null);
        if (job == null || !job.status().equals("TRIGGERED") || !target.source().equals(job.triggerSourceId())
                || !target.equals(notices.lockNotice(key).orElse(null))) {
            return null;
        }
        if (target.createdAt().isBefore(job.dueAt())
                || (job.validUntil() != null && !target.createdAt().isBefore(job.validUntil()))) return null;
        if (target.jobId() != null && !target.jobId().equals(job.id().toString())) return null;
        if (!target.source().equals(job.id())) {
            if (!jobs.recorded(target.source(), target.createdAt(), job)) return null;
            if (target.jobId() == null && !notices.unambiguousSource(target)) return null;
        }

        if (listing) {
            if (!job.node().equals("LISTING_LAST_3D") || !target.user().equals(stock.sellerId())
                    || job.validUntil() == null || job.generation() > stock.expiryGeneration()) return null;
            if (stock.expiryGeneration() == job.generation() && stock.status().equals("AVAILABLE")
                    && !job.validUntil().equals(stock.expiresAt())) return null;
        } else if (!history.reminderRecipient(job.subjectId(), job.generation(), id, stock.sellerId(), job.node(),
                target.user(), job.dueAt(), job.validUntil())) return null;
        return new Review(target, job, stock, trade);
    }
}
