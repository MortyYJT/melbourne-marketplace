package com.melbournemarketplace.app;

import com.melbournemarketplace.app.CommandClaims.Conflict;
import com.melbournemarketplace.app.ListingCommands.Result;
import com.melbournemarketplace.app.ListingCommands.Target;
import com.melbournemarketplace.app.ReminderRetirements.Cause;
import com.melbournemarketplace.common.Ids;
import com.melbournemarketplace.common.ListingReminders;
import com.melbournemarketplace.common.Outbox;
import com.melbournemarketplace.listing.DraftListings;
import com.melbournemarketplace.trade.ListingNegotiations;
import java.time.Duration;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
final class ListingClock {
    private final ReminderRetirements retirements;
    private final DraftListings listings;
    private final DraftVersions versions;
    private final ListingNegotiations negotiations;
    private final ListingReminders reminders;
    private final Outbox outbox;
    private final Duration lifetime;
    private final Duration reminderLead;

    ListingClock(DraftListings listings, DraftVersions versions, ListingReminders reminders, Outbox outbox,
                 ListingNegotiations negotiations,
                 ReminderRetirements retirements,
                 @Value("${marketplace.listings.lifetime:30d}") Duration lifetime,
                 @Value("${marketplace.listings.reminder-lead:3d}") Duration reminderLead) {
        if (reminderLead.getSeconds() < 1 || lifetime.compareTo(reminderLead) <= 0
                || lifetime.getNano() != 0 || reminderLead.getNano() != 0) {
            throw new IllegalArgumentException("Use whole seconds with a positive reminder lead shorter than the listing.");
        }
        this.retirements = retirements;
        this.listings = listings;
        this.negotiations = negotiations;
        this.versions = versions;
        this.reminders = reminders;
        this.outbox = outbox;
        this.lifetime = lifetime;
        this.reminderLead = reminderLead;
    }

    Result reset(UUID seller, Target target, boolean renew) {
        var id = target.id();
        var state = listings.lockOwned(id, seller).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (state.readVersion() != target.expectedVersion()) {
            throw new Conflict("STALE_VERSION", "Reload the listing before continuing.", false);
        }
        if (renew) {
            if (!state.status().equals("AVAILABLE")) {
                throw new Conflict("LISTING_NOT_RENEWABLE", "Only available listings can be renewed.", false);
            }
        } else {
            if (!(state.status().equals("DRAFT") || state.status().equals("OFFLINE")) || negotiations.hasOpenOffers(id)) {
                throw new Conflict("LISTING_NOT_PUBLISHABLE", "Listing cannot be published in its current state.", false);
            }
            versions.validatePublication(seller, id, state.contentVersion());
        }

        long read = state.readVersion() + 1;
        long generation = state.expiryGeneration() + 1;
        // Retiring old leases can block. Check the live deadline only after this wait, in the clock update.
        retirements.afterCommit(renew ? Cause.LISTING_RENEWED : Cause.LISTING_PUBLISHED,
                reminders.retireThrough(id, state.expiryGeneration()));
        var expires = listings.resetClock(id, renew, lifetime.getSeconds()).orElseThrow(() ->
                new Conflict("DEADLINE_PASSED", "The listing has expired.", false));
        var job = Ids.newId();
        reminders.schedule(job, id, generation, expires.minus(reminderLead), expires);
        outbox.listingEvent(Ids.newId(), id, state.contentVersion(), read, generation,
                renew ? "ListingRenewed" : "ListingChanged", renew ? "RENEWED" : "PUBLISHED", target.correlationId());
        if (outbox.reminderDue(Ids.newId(), job, read, target.correlationId()) != 1) {
            throw new DataRetrievalFailureException("Missing listing reminder.");
        }
        return new Result(id, "AVAILABLE", state.contentVersion(), read, expires);
    }
}
