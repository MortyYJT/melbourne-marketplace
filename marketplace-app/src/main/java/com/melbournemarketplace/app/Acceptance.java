package com.melbournemarketplace.app;

import com.melbournemarketplace.app.ReminderRetirements.Cause;
import com.melbournemarketplace.app.ReservationReceipts.Decision;
import com.melbournemarketplace.app.ReservationReceipts.Rejection;
import com.melbournemarketplace.app.ReservationReceipts.Result;
import com.melbournemarketplace.common.Ids;
import com.melbournemarketplace.common.ListingReminders;
import com.melbournemarketplace.common.Outbox;
import com.melbournemarketplace.common.ReservationEvents;
import com.melbournemarketplace.listing.DraftListings;
import com.melbournemarketplace.listing.ReservationListings;
import com.melbournemarketplace.listing.ReservationListings.Stock;
import com.melbournemarketplace.trade.OfferNegotiations;
import com.melbournemarketplace.trade.OfferNegotiations.State;
import com.melbournemarketplace.trade.Reservations;
import com.melbournemarketplace.user.UserContacts;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
final class Acceptance {
    private final ReminderRetirements retirements;
    private final ReservationReceipts receipts;
    private final ReservationListings listings;
    private final DraftListings versions;
    private final OfferNegotiations offers;
    private final OfferExpiry expiry;
    private final ReservationExpiry reservations;
    private final Reservations trades;
    private final UserContacts contacts;
    private final ListingReminders reminders;
    private final ReservationEvents events;
    private final Outbox outbox;
    private final Duration lifetime;
    private final Duration lead;

    Acceptance(ReservationReceipts receipts, ReservationListings listings, DraftListings versions,
               OfferNegotiations offers, OfferExpiry expiry, ReservationExpiry reservations,
               Reservations trades, UserContacts contacts,
               ListingReminders reminders, ReservationEvents events, Outbox outbox,
               ReminderRetirements retirements,
               @Value("${marketplace.reservations.lifetime:12h}") Duration lifetime,
               @Value("${marketplace.reservations.reminder-lead:2h}") Duration lead) {
        if (lead.getSeconds() < 1 || lifetime.compareTo(lead) <= 0 || lead.getNano() != 0 || lifetime.getNano() != 0) {
            throw new IllegalArgumentException("Use whole seconds with a positive reminder lead shorter than the lifetime.");
        }
        this.retirements = retirements;
        this.receipts = receipts;
        this.listings = listings;
        this.versions = versions;
        this.offers = offers;
        this.expiry = expiry;
        this.reservations = reservations;
        this.trades = trades;
        this.contacts = contacts;
        this.reminders = reminders;
        this.events = events;
        this.outbox = outbox;
        this.lifetime = lifetime;
        this.lead = lead;
    }

    Result accept(UUID actor, UUID id, String key, AcceptanceRequest request, String trace) {
        var parties = offers.locate(id).filter(p -> p.includes(actor)).orElseThrow(Acceptance::hidden);
        if (!parties.sellerId().equals(actor)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return receipts.execute(actor, id, key, request, () -> select(parties, id, request, trace));
    }

    private Decision select(OfferNegotiations.Parties parties, UUID id, AcceptanceRequest request, String trace) {
        var stock = listings.lock(parties.listingId()).orElseThrow(Acceptance::hidden);
        var locked = trades.lockOffers(stock.id(), id, stock.activeTradeId());
        var offer = locked.stream().filter(row -> row.id().equals(id)).findFirst().orElseThrow(Acceptance::hidden);
        if (!stock.sellerId().equals(parties.sellerId()) || !offer.sellerId().equals(parties.sellerId())
                || !offer.buyerId().equals(parties.buyerId())) throw hidden();
        var previous = stock.activeTradeId() == null ? null : reservations.lockActive(stock, locked);
        if (previous == null && !stock.status().equals("AVAILABLE")) {
            return Decision.reject(Rejection.LISTING_NOT_AVAILABLE);
        }
        var round = offers.round(id, offer.currentRound());
        var price = versions.price(stock.id(), stock.contentVersion());
        reservations.lockDependents(stock, locked);
        var usable = contacts.channels(offer.sellerId());
        var now = versions.decisionTime();
        if (previous != null) {
            if (!reservations.expireLocked(stock, previous, now, "ACCEPT", trace)) {
                return Decision.reject(Rejection.LISTING_OCCUPIED);
            }
        } else if (!now.isBefore(stock.expiresAt())) {
            return Decision.reject(Rejection.DEADLINE_PASSED);
        }

        // Only a business rejection can commit the release without a replacement.
        var result = decide(stock, offer, request, round, price, usable, trace, now);
        if (previous != null && result.rejected() != null) reservations.resume(stock, now, trace);
        return result;
    }

    private Decision decide(Stock stock, State offer, AcceptanceRequest request, OfferNegotiations.Round round,
                            DraftListings.Price price, List<String> usable, String trace, Instant now) {
        if (offer.due(now)) {
            if (!expiry.expireLocked(offer.id(), stock.sellerId(), now, trace)) throw inconsistent();
            return Decision.reject(Rejection.DEADLINE_PASSED);
        }
        if (offer.version() != request.expectedOfferVersion() || offer.currentRound() != request.expectedRound()
                || stock.contentVersion() != request.expectedContentVersion()
                || stock.contentVersion() != offer.listingVersionNo()) return Decision.reject(Rejection.STALE_VERSION);
        if (!offer.waiting()) return Decision.reject(Rejection.OFFER_ENDED);
        if (!offer.status().equals("PENDING_SELLER")) return Decision.reject(Rejection.NOT_YOUR_TURN);
        if (!round.actorId().equals(offer.buyerId()) || !round.expiresAt().equals(offer.expiresAt())
                || !price.permits(round.amountCents())) throw inconsistent();
        if (!usable.containsAll(request.contactChannels())) return Decision.reject(Rejection.VALIDATION_FAILED);
        return create(stock, offer, request.contactChannels(), trace, now);
    }

    private Decision create(Stock stock, State offer, List<String> channels, String trace, Instant now) {
        var trade = Ids.newId();
        var due = now.plus(lifetime);
        long remaining = stock.remainingUs() != null ? stock.remainingUs()
                : ChronoUnit.MICROS.between(now, stock.expiresAt());
        if (trades.accept(offer.id(), offer.version(), now) != 1 || trades.create(trade, offer.id(), now, due) != 1
                || listings.reserve(stock, trade, remaining, now) != 1) throw inconsistent();
        trades.grant(trade, stock.sellerId(), channels, now);
        trades.accepted(trade, stock.sellerId(), trace, now);
        retirements.afterCommit(Cause.OFFER_ACCEPTED,
                reminders.retireThrough(stock.id(), stock.expiryGeneration()));
        outbox.listingEventAt(Ids.newId(), stock.id(), stock.contentVersion(), stock.readVersion() + 1,
                stock.expiryGeneration() + 1, "ListingChanged", "RESERVED", trace, now);
        events.transition(Ids.newId(), trade, stock.id(), 1, "ReservationCreated", "PENDING_CONFIRMATION", null, trace, now);
        events.check(Ids.newId(), trade, stock.id(), due, trace, now);
        var job = Ids.newId();
        events.reminder(job, trade, "RESERVATION_LAST_2H", 1, due.minus(lead), due, now);
        if (outbox.reminderDueAt(Ids.newId(), job, 1, trace, now) != 1) throw inconsistent();
        return new Decision(new Result(trade, due), null);
    }

    private static ResponseStatusException hidden() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND);
    }

    private static DataRetrievalFailureException inconsistent() {
        return new DataRetrievalFailureException("Inconsistent reservation state.");
    }
}
