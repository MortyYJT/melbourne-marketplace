package com.melbournemarketplace.app;

import com.melbournemarketplace.app.CommandClaims.Conflict;
import com.melbournemarketplace.app.OfferReceipts.Result;
import com.melbournemarketplace.common.CommandReceipts.Key;
import com.melbournemarketplace.common.Ids;
import com.melbournemarketplace.common.Outbox;
import com.melbournemarketplace.listing.DraftListings;
import com.melbournemarketplace.trade.OfferNegotiations;
import com.melbournemarketplace.trade.OfferNegotiations.Parties;
import com.melbournemarketplace.trade.OfferNegotiations.Round;
import com.melbournemarketplace.trade.OfferNegotiations.State;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
final class OfferResponses {
    private final DraftListings listings;
    private final OfferNegotiations offers;
    private final OfferExpiry expiry;
    private final OfferRoundLifetime lifetime;
    private final OfferReceipts receipts;
    private final Outbox outbox;

    OfferResponses(DraftListings listings, OfferNegotiations offers, OfferExpiry expiry,
                   OfferReceipts receipts, Outbox outbox, OfferRoundLifetime lifetime) {
        this.listings = listings;
        this.offers = offers;
        this.expiry = expiry;
        this.lifetime = lifetime;
        this.receipts = receipts;
        this.outbox = outbox;
    }

    Result respond(UUID actor, String requestKey, UUID id, String command, OfferAction request, String trace) {
        var parties = offers.locate(id).filter(p -> p.includes(actor)).orElseThrow(OfferResponses::hidden);
        var key = new Key(actor, request.operation(), requestKey);
        var path = OfferController.PATH + "/" + id + "/" + command;
        var result = receipts.execute(key, path, request, () -> save(parties, actor, id, request, trace),
                saved -> saved.offerId().equals(id) && saved.version() == request.expectedOfferVersion() + 1
                        && saved.currentRound() == request.expectedRound() + (saved.responseCode() == 201 ? 1 : 0)
                        && (saved.status().equals("EXPIRED") || saved.status().equals(outcome(request, parties, actor))));
        // Expiration is a committed business change even when it prevents the requested action.
        if (result.status().equals("EXPIRED")) throw deadlinePassed();
        return result;
    }

    private Result save(Parties parties, UUID actor, UUID id, OfferAction request, String trace) {
        var listing = parties.listingId();
        var item = listings.lockForOffer(listing).orElseThrow(OfferResponses::hidden);
        var offer = offers.lock(listing, id).orElseThrow(OfferResponses::hidden);
        if (!parties.buyerId().equals(offer.buyerId()) || !parties.sellerId().equals(offer.sellerId())
                || !item.sellerId().equals(offer.sellerId())) throw hidden();
        if (offer.version() != request.expectedOfferVersion() || offer.currentRound() != request.expectedRound()
                || offer.listingVersionNo() != item.contentVersion()) throw stale();
        if (!offer.waiting()) throw new Conflict("OFFER_ENDED", "This offer is no longer pending.", false);

        var latest = offers.round(id, offer.currentRound());
        var price = listings.price(listing, item.contentVersion());
        var frozen = item.activeTradeId() != null;
        if (frozen) {
            offers.lockSelection(listing, item.activeTradeId(), item.contentVersion())
                    .filter(selected -> !selected.equals(id)).orElseThrow(OfferResponses::stale);
        }
        var now = listings.decisionTime();
        if (!latest.expiresAt().equals(offer.expiresAt())) throw stale();
        if (offer.due(now)) {
            if (!expiry.expireLocked(id, offer.sellerId(), now, trace)) throw stale();
            return new Result(id, "EXPIRED", offer.currentRound(), offer.version() + 1, offer.expiresAt());
        }
        if (frozen && !request.action().equals("WITHDRAW")) {
            throw new Conflict("LISTING_OCCUPIED", "The listing is reserved.", false);
        }
        if (!frozen) {
            if (!item.status().equals("AVAILABLE")) throw stale();
            if (!now.isBefore(item.expiresAt())) throw deadlinePassed();
        }
        validate(offer, latest, actor, request, price.mode());
        var status = outcome(request, parties, actor);
        var recipient = actor.equals(offer.buyerId()) ? offer.sellerId() : offer.buyerId();
        return apply(offer, request, actor, recipient, status, now, trace);
    }

    private static void validate(State offer, Round latest, UUID actor, OfferAction request, String mode) {
        boolean buyer = actor.equals(offer.buyerId());
        if (!buyer && (request.action().equals("WITHDRAW") || request.action().equals("AGREE"))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        if (request.action().equals("WITHDRAW")) return;
        if (request.appends() && !mode.equals("NEGOTIABLE")) {
            throw new Conflict("NOT_NEGOTIABLE", "The price is not negotiable.", false);
        }
        var responder = offer.status().equals("PENDING_BUYER") ? offer.buyerId() : offer.sellerId();
        var previous = responder.equals(offer.buyerId()) ? offer.sellerId() : offer.buyerId();
        if (!latest.actorId().equals(previous)) throw stale();
        var allowed = request.action().equals("UPDATE") ? previous : responder;
        if (!allowed.equals(actor)) throw new Conflict("NOT_YOUR_TURN", "The other party must respond.", false);
        if (request.action().equals("AGREE") && request.amountCents() != latest.amountCents()) {
            throw DraftRequest.invalid();
        }
    }

    private static String outcome(OfferAction request, Parties parties, UUID actor) {
        return switch (request.action()) {
            case "WITHDRAW" -> "WITHDRAWN";
            case "REJECT" -> "REJECTED";
            default -> parties.buyerId().equals(actor) ? "PENDING_SELLER" : "PENDING_BUYER";
        };
    }

    private Result apply(State offer, OfferAction request, UUID actor, UUID recipient, String status,
                         Instant now, String trace) {
        var id = offer.id();
        int number = offer.currentRound();
        var deadline = offer.expiresAt();
        long version = offer.version() + 1;
        if (request.appends()) {
            number++;
            deadline = lifetime.deadline(now);
            offers.append(id, number, actor, request.action(), request.amountCents(), request.message(), now, deadline);
            outbox.offerRoundAdded(Ids.newId(), id, version, number, request.action(), recipient, trace, now);
        } else {
            outbox.offerEnded(Ids.newId(), id, version, number, status, recipient, "OFFER_" + status, trace, now);
        }
        if (offers.advance(id, offer.version(), status, number, now, deadline) != 1) throw stale();
        return new Result(id, status, number, version, deadline);
    }

    private static Conflict stale() {
        return new Conflict("STALE_VERSION", "Reload the offer before responding.", false);
    }

    private static Conflict deadlinePassed() {
        return new Conflict("DEADLINE_PASSED", "The deadline has passed.", false);
    }

    private static ResponseStatusException hidden() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
}
