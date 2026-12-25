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
import com.melbournemarketplace.listing.ReservationListings.Stock;
import com.melbournemarketplace.trade.Completions;
import com.melbournemarketplace.trade.OfferNegotiations.Parties;
import com.melbournemarketplace.trade.Reservations;
import com.melbournemarketplace.trade.Reservations.Active;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class TradeCompletion {
    private final ReminderRetirements retirements;
    private final ReservationReceipts receipts;
    private final ReservationListings listings;
    private final Reservations trades;
    private final ReservationExpiry reservations;
    private final Completions completions;
    private final ListingWithdrawal withdrawal;
    private final ReservationEvents events;
    private final Outbox outbox;
    private final DraftListings clock;
    private final ContactDeadline contacts;
    private final Duration window;
    private final Duration lead;

    TradeCompletion(ReservationReceipts receipts, ReservationListings listings, Reservations trades,
                    ReservationExpiry reservations, Completions completions, ListingWithdrawal withdrawal,
                    ReservationEvents events, Outbox outbox, DraftListings clock, ContactDeadline contacts,
                    ReminderRetirements retirements,
                    @Value("${marketplace.trades.completion-window:7d}") Duration window,
                    @Value("${marketplace.trades.completion-reminder-lead:24h}") Duration lead) {
        if (lead.getSeconds() < 1 || window.compareTo(lead) <= 0 || lead.getNano() != 0 || window.getNano() != 0) {
            throw new IllegalArgumentException("Use whole seconds with a positive lead shorter than the completion window.");
        }
        this.retirements = retirements;
        this.receipts = receipts;
        this.listings = listings;
        this.trades = trades;
        this.reservations = reservations;
        this.completions = completions;
        this.withdrawal = withdrawal;
        this.events = events;
        this.outbox = outbox;
        this.clock = clock;
        this.contacts = contacts;
        this.window = window;
        this.lead = lead;
    }

    Result report(UUID actor, UUID trade, String key, long version, String trace) {
        var parties = trades.locate(trade).filter(p -> p.includes(actor)).orElseThrow(TradeCompletion::hidden);
        return receipts.complete(actor, trade, key, version, actor.equals(parties.buyerId()),
                () -> decide(parties, trade, actor, version, trace));
    }

    private Decision decide(Parties parties, UUID id, UUID actor, long version, String trace) {
        var stock = listings.lock(parties.listingId()).orElseThrow(TradeCompletion::hidden);
        if (!id.equals(stock.activeTradeId())) return Decision.reject(Rejection.STALE_VERSION);
        var trade = lock(stock);
        if (!trade.buyerId().equals(parties.buyerId()) || !trade.sellerId().equals(parties.sellerId())) throw hidden();
        if (trade.version() != version) return Decision.reject(Rejection.STALE_VERSION);
        var now = clock.decisionTime();
        boolean buyer = actor.equals(trade.buyerId());
        var role = buyer ? "BUYER" : "SELLER";
        if (trade.status().equals("RESERVED")) {
            return first(trade, actor, role, now, trace);
        }
        if (!trade.status().equals("PENDING_COMPLETION")) return Decision.reject(Rejection.TRADE_NOT_RESERVED);
        if (closeIfDue(stock, trade, now, "HTTP", trace)) return Decision.reject(Rejection.DEADLINE_PASSED);
        if ((buyer ? trade.buyerConfirmedAt() : trade.sellerConfirmedAt()) != null) {
            return Decision.reject(Rejection.ALREADY_REPORTED);
        }
        if (completions.complete(trade, actor, now, contacts.atCompletion(now)) != 1) throw inconsistent();
        completions.history(trade, "COMPLETED", "CONFIRM_COMPLETION", role, actor, "HTTP", null, trace, now);
        events.completion(Ids.newId(), id, version + 1, "TradeCompleted", role, null, trace, now);
        finish(stock, true, now, trace);
        return success(trade, actor, trade.completionDueAt(), now, now);
    }

    private Active lock(Stock stock) {
        var offers = completions.lockOffers(stock.id(), stock.activeTradeId());
        var active = reservations.lockActive(stock, offers);
        // Waiting buyers do not grant contacts. Lock only the selected pair and outstanding reminder jobs.
        reservations.lockDependents(stock, offers.stream().filter(o -> o.id().equals(active.offerId())).toList());
        return active;
    }

    private Decision first(Active trade, UUID actor, String role, Instant now, String trace) {
        var due = now.plus(window);
        if (completions.report(trade, actor, now, due) != 1) throw inconsistent();
        completions.history(trade, "PENDING_COMPLETION", "CONFIRM_COMPLETION", role, actor, "HTTP", null, trace, now);
        retirements.afterCommit(Cause.COMPLETION_REPORTED, events.retire(trade.id()));
        var version = trade.version() + 1;
        events.completion(Ids.newId(), trade.id(), version, "CompletionReported", role, due, trace, now);
        var job = Ids.newId();
        events.reminder(job, trade.id(), "COMPLETION_LAST_24H", version, due.minus(lead), due, now);
        if (outbox.reminderDueAt(Ids.newId(), job, version, trace, now) != 1) throw inconsistent();
        return success(trade, actor, due, now, null);
    }

    private Decision success(Active trade, UUID actor, Instant due, Instant now, Instant completedAt) {
        var status = completedAt == null ? "PENDING_COMPLETION" : "COMPLETED";
        return new Decision(new Result(trade.id(), status, trade.version() + 1, trade.reservationDueAt(),
                trade.reservedAt(), completedAt, null, due,
                actor.equals(trade.buyerId()) ? now : trade.buyerConfirmedAt(),
                actor.equals(trade.sellerId()) ? now : trade.sellerConfirmedAt(), completedAt), null);
    }

    @Transactional
    public boolean expireIfDue(UUID listing, UUID id, long version, Instant deadline, String trace) {
        var stock = listings.lock(listing).filter(row -> id.equals(row.activeTradeId())).orElse(null);
        if (stock == null) return false;
        var trade = lock(stock);
        if (!trade.status().equals("PENDING_COMPLETION") || trade.version() != version
                || !deadline.equals(trade.completionDueAt())) return false;
        return closeIfDue(stock, trade, clock.decisionTime(), "EXPIRY_CHECK", trace);
    }

    private boolean closeIfDue(Stock stock, Active trade, Instant now, String source, String trace) {
        if (now.isBefore(trade.completionDueAt())) return false;
        if (completions.close(trade, now) != 1) throw inconsistent();
        completions.history(trade, "CLOSED", "CLOSE", "SYSTEM", null, source, "COMPLETION_TIMEOUT", trace, now);
        events.completion(Ids.newId(), trade.id(), trade.version() + 1, "CompletionClosed", "SYSTEM", null, trace, now);
        finish(stock, false, now, trace);
        return true;
    }

    private void finish(Stock stock, boolean sold, Instant now, String trace) {
        retirements.afterCommit(sold ? Cause.TRADE_COMPLETED : Cause.COMPLETION_TIMEOUT,
                events.retire(stock.activeTradeId()));
        withdrawal.endOffers(stock.id(), stock.sellerId(), sold ? "LISTING_SOLD" : "COMPLETION_TIMEOUT", trace, now);
        if (listings.finish(stock, sold ? "SOLD" : "OFFLINE", sold ? "TRADE" : null,
                sold ? null : "COMPLETION_TIMEOUT", now) != 1) throw inconsistent();
        outbox.listingEventAt(Ids.newId(), stock.id(), stock.contentVersion(), stock.readVersion() + 1,
                stock.expiryGeneration(), sold ? "ListingChanged" : "ListingOfflined",
                sold ? "TRADE" : "COMPLETION_TIMEOUT", trace, now);
    }

    private static ResponseStatusException hidden() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND);
    }

    private static DataRetrievalFailureException inconsistent() {
        return new DataRetrievalFailureException("Inconsistent completion transition.");
    }
}
