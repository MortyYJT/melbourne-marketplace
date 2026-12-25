package com.melbournemarketplace.app;

import com.melbournemarketplace.app.CommandClaims.Conflict;
import com.melbournemarketplace.app.ListingCommands.Result;
import com.melbournemarketplace.app.ListingCommands.Target;
import com.melbournemarketplace.app.ReminderRetirements.Cause;
import com.melbournemarketplace.common.Ids;
import com.melbournemarketplace.common.ListingReminders;
import com.melbournemarketplace.common.Outbox;
import com.melbournemarketplace.listing.DraftListings;
import com.melbournemarketplace.listing.DraftListings.State;
import com.melbournemarketplace.trade.ListingNegotiations;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class ListingWithdrawal {
    private final ReminderRetirements retirements;
    private final DraftListings listings;
    private final ListingNegotiations negotiations;
    private final ListingReminders reminders;
    private final Outbox outbox;

    ListingWithdrawal(DraftListings listings, ListingNegotiations negotiations, ListingReminders reminders, Outbox outbox,
                      ReminderRetirements retirements) {
        this.retirements = retirements;
        this.listings = listings;
        this.negotiations = negotiations;
        this.reminders = reminders;
        this.outbox = outbox;
    }

    // A scan candidate carries the observed clock, never just a listing ID.
    @Transactional
    public boolean expireIfDue(UUID id, long generation, Instant deadline, String correlationId) {
        var current = listings.lockDue(id, generation, deadline);
        if (current.isEmpty() || !current.get().expiresAt().equals(deadline)) return false;
        return withdraw(id, current.get(), correlationId, true);
    }

    Result unpublish(UUID seller, Target target) {
        var state = lockOwner(seller, target);
        if (!state.status().equals("AVAILABLE")) {
            throw new Conflict("LISTING_NOT_AVAILABLE", "Only available listings can be withdrawn.", false);
        }
        withdraw(target.id(), state, target.correlationId(), false);
        return new Result(target.id(), "OFFLINE", state.contentVersion(), state.readVersion() + 1);
    }

    private boolean withdraw(UUID id, State state, String correlationId, boolean dueOnly) {
        negotiations.lockWaiting(id);
        reminders.lockOutstanding(id, state.expiryGeneration());
        var now = listings.decisionTime();
        boolean expired = !now.isBefore(state.expiresAt());
        if (dueOnly && !expired) return false;

        endOffers(id, state.sellerId(), expired ? "LISTING_EXPIRED" : "LISTING_UNPUBLISHED", correlationId, now);
        var reason = expired ? "EXPIRED" : "SELLER";
        retirements.afterCommit(expired ? Cause.LISTING_EXPIRED : Cause.LISTING_UNPUBLISHED,
                reminders.retireThrough(id, state.expiryGeneration()));
        listings.withdraw(id, reason, now);
        outbox.listingEvent(Ids.newId(), id, state.contentVersion(), state.readVersion() + 1,
                state.expiryGeneration(), "ListingOfflined", reason, correlationId);
        return true;
    }

    // The caller holds the listing and all waiting offers in ID order.
    void endOffers(UUID id, UUID seller, String reason, String correlationId, Instant now) {
        for (var offer : negotiations.endWaiting(id, "EXPIRED", now)) {
            outbox.offerExpired(offer.id(), offer.version(), offer.currentRound(), offer.buyerId(),
                    seller, correlationId, now);
        }
        for (var offer : negotiations.endWaiting(id, "CLOSED", now)) {
            outbox.offerEnded(Ids.newId(), offer.id(), offer.version(), offer.currentRound(), "CLOSED",
                    offer.buyerId(), reason, correlationId, now);
        }
    }

    Result markSold(UUID seller, Target target) {
        var state = lockOwner(seller, target);
        var id = target.id();
        if (!state.status().equals("OFFLINE") || !"COMPLETION_TIMEOUT".equals(state.offlineReason())
                || state.publishedAt() == null || negotiations.hasOpenOffers(id)) throw notAllowed();

        var offer = negotiations.lockLatestAcceptedOffer(id).orElseThrow(this::notAllowed);
        var ended = negotiations.lockTimeout(id, seller, offer, state.contentVersion(), state.publishedAt())
                .orElseThrow(this::notAllowed);
        reminders.lockOutstanding(id, state.expiryGeneration());
        var now = listings.decisionTime();
        if (ended.isAfter(now)) throw notAllowed();

        retirements.afterCommit(Cause.MANUAL_SALE, reminders.retireThrough(id, state.expiryGeneration()));
        listings.markSold(id, now);
        outbox.listingEvent(Ids.newId(), id, state.contentVersion(), state.readVersion() + 1,
                state.expiryGeneration(), "ListingChanged", "MANUAL", target.correlationId());
        return new Result(id, "SOLD", state.contentVersion(), state.readVersion() + 1);
    }

    private State lockOwner(UUID seller, Target target) {
        var state = listings.lockOwned(target.id(), seller)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (state.readVersion() != target.expectedVersion()) {
            throw new Conflict("STALE_VERSION", "Reload the listing before continuing.", false);
        }
        return state;
    }

    private Conflict notAllowed() {
        return new Conflict("MANUAL_SALE_NOT_ALLOWED", "Manual sale requires an unconfirmed completion timeout.", false);
    }
}
