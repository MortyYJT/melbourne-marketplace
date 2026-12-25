package com.melbournemarketplace.app;

import com.melbournemarketplace.app.ReminderRetirements.Cause;
import com.melbournemarketplace.app.ReservationReceipts.Decision;
import com.melbournemarketplace.app.ReservationReceipts.Rejection;
import com.melbournemarketplace.app.ReservationReceipts.Result;
import com.melbournemarketplace.common.Ids;
import com.melbournemarketplace.common.Outbox;
import com.melbournemarketplace.common.ReservationEvents;
import com.melbournemarketplace.listing.DraftListings;
import com.melbournemarketplace.listing.ReservationListings;
import com.melbournemarketplace.trade.OfferNegotiations.Parties;
import com.melbournemarketplace.trade.Reservations;
import com.melbournemarketplace.user.UserContacts;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
final class ReservationConfirmation {
    private final ReminderRetirements retirements;
    private final ReservationReceipts receipts;
    private final ReservationListings listings;
    private final Reservations trades;
    private final ReservationExpiry expiry;
    private final UserContacts contacts;
    private final DraftListings clock;
    private final ReservationEvents events;
    private final Outbox outbox;
    private final Duration dayThree;
    private final Duration daySeven;

    ReservationConfirmation(ReservationReceipts receipts, ReservationListings listings, Reservations trades,
                            ReservationExpiry expiry, UserContacts contacts, DraftListings clock,
                            ReservationEvents events, Outbox outbox,
                            ReminderRetirements retirements,
                            @Value("${marketplace.reservations.day-three:3d}") Duration dayThree,
                            @Value("${marketplace.reservations.day-seven:7d}") Duration daySeven) {
        if (dayThree.getSeconds() < 1 || daySeven.compareTo(dayThree) <= 0
                || dayThree.getNano() != 0 || daySeven.getNano() != 0) {
            throw new IllegalArgumentException("Use increasing positive reminder delays in whole seconds.");
        }
        this.retirements = retirements;
        this.receipts = receipts;
        this.listings = listings;
        this.trades = trades;
        this.expiry = expiry;
        this.contacts = contacts;
        this.clock = clock;
        this.events = events;
        this.outbox = outbox;
        this.dayThree = dayThree;
        this.daySeven = daySeven;
    }

    Result confirm(UUID actor, UUID trade, String key, TradeChannels request, String trace) {
        var parties = trades.locate(trade).filter(p -> p.includes(actor)).orElseThrow(ReservationConfirmation::hidden);
        if (!actor.equals(parties.buyerId())) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return receipts.confirm(actor, trade, key, request, () -> decide(parties, trade, request, trace));
    }

    private Decision decide(Parties parties, UUID trade, TradeChannels request, String trace) {
        var stock = listings.lock(parties.listingId()).orElseThrow(ReservationConfirmation::hidden);
        if (!trade.equals(stock.activeTradeId())) return Decision.reject(Rejection.STALE_VERSION);
        var locked = trades.lockOffers(stock.id(), null, trade);
        var active = expiry.lockActive(stock, locked);
        if (!active.buyerId().equals(parties.buyerId()) || !active.sellerId().equals(parties.sellerId())) throw hidden();
        if (!stock.status().equals("RESERVED") || !active.status().equals("PENDING_CONFIRMATION")
                || active.version() != request.expectedTradeVersion()) return Decision.reject(Rejection.STALE_VERSION);

        expiry.lockDependents(stock, locked);
        var usable = contacts.channels(active.buyerId());
        var sellerGrants = trades.granted(trade, active.sellerId());
        var sellerChannels = contacts.channels(active.sellerId());
        var now = clock.decisionTime();
        if (expiry.expireLocked(stock, active, now, "CONFIRM_RESERVATION", trace)) {
            expiry.resume(stock, now, trace);
            return Decision.reject(Rejection.DEADLINE_PASSED);
        }
        if (!usable.containsAll(request.contactChannels())) return Decision.reject(Rejection.VALIDATION_FAILED);
        if (Collections.disjoint(sellerGrants, sellerChannels)) throw inconsistent();

        var version = active.version() + 1;
        if (trades.confirm(active, now) != 1) throw inconsistent();
        trades.grant(trade, active.buyerId(), request.contactChannels(), now);
        trades.confirmed(trade, version, active.buyerId(), trace, now);
        retirements.afterCommit(Cause.RESERVATION_CONFIRMED, events.retire(trade));
        events.transition(Ids.newId(), trade, stock.id(), version, "ReservationConfirmed", "RESERVED", null, trace, now);
        schedule(trade, version, "RESERVED_DAY_3", now.plus(dayThree), trace, now);
        schedule(trade, version, "RESERVED_DAY_7", now.plus(daySeven), trace, now);
        return new Decision(new Result(trade, "RESERVED", version, active.reservationDueAt(), now), null);
    }

    private void schedule(UUID trade, long version, String node, Instant at, String trace, Instant now) {
        var job = Ids.newId();
        events.followUp(job, trade, node, version, at, now);
        if (outbox.reminderDueAt(Ids.newId(), job, version, trace, now) != 1) throw inconsistent();
    }

    private static ResponseStatusException hidden() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND);
    }

    private static DataRetrievalFailureException inconsistent() {
        return new DataRetrievalFailureException("Inconsistent pending reservation.");
    }
}
