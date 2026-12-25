package com.melbournemarketplace.app;

import com.melbournemarketplace.app.ReminderRetirements.Cause;
import com.melbournemarketplace.common.Ids;
import com.melbournemarketplace.common.ListingReminders;
import com.melbournemarketplace.common.Outbox;
import com.melbournemarketplace.common.ReservationEvents;
import com.melbournemarketplace.listing.DraftListings;
import com.melbournemarketplace.listing.ReservationListings;
import com.melbournemarketplace.listing.ReservationListings.Stock;
import com.melbournemarketplace.trade.OfferNegotiations.State;
import com.melbournemarketplace.trade.Reservations;
import com.melbournemarketplace.trade.Reservations.Active;
import com.melbournemarketplace.user.UserContacts;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ReservationExpiry {
    private final ReminderRetirements retirements;
    private final ReservationListings listings;
    private final Reservations trades;
    private final UserContacts contacts;
    private final ListingReminders reminders;
    private final ReservationEvents events;
    private final Outbox outbox;
    private final DraftListings clock;
    private final Duration lead;

    ReservationExpiry(ReservationListings listings, Reservations trades, UserContacts contacts,
                      ListingReminders reminders, ReservationEvents events, Outbox outbox, DraftListings clock,
                      ReminderRetirements retirements,
                      @Value("${marketplace.listings.reminder-lead:3d}") Duration lead) {
        this.retirements = retirements;
        this.listings = listings;
        this.trades = trades;
        this.contacts = contacts;
        this.reminders = reminders;
        this.events = events;
        this.outbox = outbox;
        this.clock = clock;
        this.lead = lead;
    }

    static boolean due(Instant now, Instant deadline) {
        return !now.isBefore(deadline);
    }

    enum Outcome { EARLY, OBSOLETE, EXPIRED }

    @Transactional
    public boolean expireIfDue(UUID listing, UUID trade, long version, Instant deadline, String trace) {
        return check(listing, trade, version, deadline, trace, "EXPIRY_CHECK") == Outcome.EXPIRED;
    }

    Outcome check(UUID listing, UUID trade, long version, Instant deadline, String trace, String source) {
        var stock = listings.lock(listing).filter(row -> row.status().equals("RESERVED")
                && trade.equals(row.activeTradeId())).orElse(null);
        if (stock == null) return Outcome.OBSOLETE;
        var locked = trades.lockOffers(listing, null, trade);
        var active = lockActive(stock, locked);
        if (active.version() != version || !deadline.equals(active.reservationDueAt())
                || !active.status().equals("PENDING_CONFIRMATION")) return Outcome.OBSOLETE;
        lockDependents(stock, locked);
        var now = clock.decisionTime();
        if (!expireLocked(stock, active, now, source, trace)) return Outcome.EARLY;
        resume(stock, now, trace);
        return Outcome.EXPIRED;
    }

    Active lockActive(Stock stock, List<State> locked) {
        var active = trades.lockTrade(stock.id(), stock.activeTradeId()).orElseThrow(ReservationExpiry::inconsistent);
        var selected = locked.stream().filter(row -> row.id().equals(active.offerId())).findFirst()
                .orElseThrow(ReservationExpiry::inconsistent);
        if (!selected.status().equals("ACCEPTED") || selected.currentRound() != active.acceptedRound()
                || active.listingVersionNo() != stock.contentVersion() || !active.sellerId().equals(stock.sellerId())) {
            throw inconsistent();
        }
        return active;
    }

    void lockDependents(Stock stock, List<State> locked) {
        var owners = new java.util.ArrayList<UUID>();
        owners.add(stock.sellerId());
        for (var offer : locked) owners.add(offer.buyerId());
        contacts.lockOwners(owners);
        events.lockJobs(stock.id(), stock.expiryGeneration(), stock.activeTradeId());
    }

    // A replacement can keep the listing paused. Only the caller knows whether it must resume.
    boolean expireLocked(Stock stock, Active active, Instant now, String source, String trace) {
        if (!active.status().equals("PENDING_CONFIRMATION") || !due(now, active.reservationDueAt())) return false;
        if (trades.expire(active, now) != 1) throw inconsistent();
        var version = active.version() + 1;
        trades.expired(active.id(), version, source, trace, now);
        retirements.afterCommit(Cause.RESERVATION_EXPIRED, events.retire(active.id()));
        events.transition(Ids.newId(), active.id(), stock.id(), version, "ReservationEnded", "EXPIRED",
                "RESERVATION_TIMEOUT", trace, now);
        return true;
    }

    void resume(Stock stock, Instant now, String trace) {
        resume(stock, now, trace, "RESERVATION_EXPIRED");
    }

    void resume(Stock stock, Instant now, String trace, String reason) {
        var expires = now.plus(stock.remainingUs(), ChronoUnit.MICROS);
        if (listings.resume(stock, expires, now) != 1) throw inconsistent();
        long generation = stock.expiryGeneration() + 1;
        long read = stock.readVersion() + 1;
        outbox.listingEventAt(Ids.newId(), stock.id(), stock.contentVersion(), read, generation,
                "ListingChanged", reason, trace, now);
        var at = expires.minus(lead);
        if (at.isBefore(now)) return;
        var job = Ids.newId();
        reminders.schedule(job, stock.id(), generation, at, expires);
        if (outbox.reminderDueAt(Ids.newId(), job, read, trace, now) != 1) throw inconsistent();
    }

    private static DataRetrievalFailureException inconsistent() {
        return new DataRetrievalFailureException("Inconsistent active reservation.");
    }
}
