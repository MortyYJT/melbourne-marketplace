package com.melbournemarketplace.app;

import com.melbournemarketplace.app.ReminderRetirements.Cause;
import com.melbournemarketplace.app.ReservationReceipts.Decision;
import com.melbournemarketplace.app.ReservationReceipts.Rejection;
import com.melbournemarketplace.app.ReservationReceipts.Result;
import com.melbournemarketplace.common.Ids;
import com.melbournemarketplace.common.ReservationEvents;
import com.melbournemarketplace.listing.DraftListings;
import com.melbournemarketplace.listing.ReservationListings;
import com.melbournemarketplace.trade.OfferNegotiations.Parties;
import com.melbournemarketplace.trade.Reservations;
import java.util.UUID;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
final class ReservationEnd {
    private final ReminderRetirements retirements;
    private final ReservationReceipts receipts;
    private final ReservationListings listings;
    private final Reservations trades;
    private final ReservationExpiry expiry;
    private final ReservationEvents events;
    private final RiskPeriods risk;
    private final DraftListings clock;

    ReservationEnd(ReservationReceipts receipts, ReservationListings listings, Reservations trades,
                   ReservationExpiry expiry, ReservationEvents events, RiskPeriods risk, DraftListings clock,
                   ReminderRetirements retirements) {
        this.retirements = retirements;
        this.receipts = receipts;
        this.listings = listings;
        this.trades = trades;
        this.expiry = expiry;
        this.events = events;
        this.risk = risk;
        this.clock = clock;
    }

    Result end(UUID actor, UUID trade, String key, ReservationEndRequest request, String trace) {
        var parties = trades.locate(trade).filter(p -> p.includes(actor)).orElseThrow(ReservationEnd::hidden);
        boolean buyer = actor.equals(parties.buyerId());
        if (request.decline() && !buyer) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        var code = request.decline() ? "BUYER_DECLINED" : buyer ? "BUYER_CANCELLED" : "SELLER_CANCELLED";
        return receipts.end(actor, trade, key, request, code,
                () -> decide(parties, actor, trade, request, code, trace));
    }

    private Decision decide(Parties parties, UUID actor, UUID trade, ReservationEndRequest request,
                            String code, String trace) {
        var stock = listings.lock(parties.listingId()).orElseThrow(ReservationEnd::hidden);
        if (!trade.equals(stock.activeTradeId())) return Decision.reject(Rejection.STALE_VERSION);
        var locked = trades.lockOffers(stock.id(), null, trade);
        var active = expiry.lockActive(stock, locked);
        if (!active.buyerId().equals(parties.buyerId()) || !active.sellerId().equals(parties.sellerId())) throw hidden();
        if (request.expectedTradeVersion() != active.version()) return Decision.reject(Rejection.STALE_VERSION);
        boolean pending = active.status().equals("PENDING_CONFIRMATION");
        if (!pending && request.decline()) return Decision.reject(Rejection.NOT_PENDING_CONFIRMATION);
        if (!pending && !active.status().equals("RESERVED")) return Decision.reject(Rejection.TRADE_NOT_CANCELLABLE);

        expiry.lockDependents(stock, locked);
        var period = request.decline() ? null : risk.lockCurrent(actor);
        var now = clock.decisionTime();
        var action = request.decline() ? "DECLINE" : "CANCEL";
        if (expiry.expireLocked(stock, active, now, action, trace)) {
            expiry.resume(stock, now, trace);
            return Decision.reject(Rejection.DEADLINE_PASSED);
        }
        boolean buyer = actor.equals(active.buyerId());
        if (pending && buyer && !request.decline()) return Decision.reject(Rejection.FORBIDDEN);
        var role = buyer ? "BUYER" : "SELLER";
        if (trades.cancel(active, actor, code, now) != 1) {
            throw new DataRetrievalFailureException("Inconsistent reservation ending.");
        }
        trades.cancelled(active, action, role, actor, request.reason(), trace, now);
        if (!request.decline()) risk.recordLocked(actor, trade, role, period, now, trace);
        var cause = request.decline() ? Cause.BUYER_DECLINED
                : buyer ? Cause.BUYER_CANCELLED : Cause.SELLER_CANCELLED;
        retirements.afterCommit(cause, events.retire(trade));
        var version = active.version() + 1;
        events.transition(Ids.newId(), trade, stock.id(), version, "ReservationEnded", "CANCELLED", code, trace, now);
        expiry.resume(stock, now, trace, code);
        return new Decision(new Result(trade, "CANCELLED", version, active.reservationDueAt(),
                active.reservedAt(), now, code), null);
    }

    private static ResponseStatusException hidden() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
}
