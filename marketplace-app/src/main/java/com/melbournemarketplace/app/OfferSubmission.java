package com.melbournemarketplace.app;

import com.melbournemarketplace.app.CommandClaims.Conflict;
import com.melbournemarketplace.app.OfferReceipts.Result;
import com.melbournemarketplace.common.CommandReceipts.Key;
import com.melbournemarketplace.common.Ids;
import com.melbournemarketplace.common.Outbox;
import com.melbournemarketplace.listing.DraftListings;
import com.melbournemarketplace.trade.OfferSubmissions;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
final class OfferSubmission {
    private final OfferReceipts receipts;
    private final DraftListings listings;
    private final OfferSubmissions offers;
    private final Outbox outbox;
    private final OfferExpiry expiry;
    private final OfferRoundLifetime lifetime;

    OfferSubmission(OfferReceipts receipts, DraftListings listings, OfferSubmissions offers,
                    Outbox outbox, OfferExpiry expiry, OfferRoundLifetime lifetime) {
        this.receipts = receipts;
        this.listings = listings;
        this.offers = offers;
        this.expiry = expiry;
        this.lifetime = lifetime;
        this.outbox = outbox;
    }

    Result submit(UUID buyer, String requestKey, UUID listing, OfferRequest request, String correlationId) {
        var key = new Key(buyer, "submitOffer", requestKey);
        var path = ListingController.PATH + "/" + listing + "/offers";
        return receipts.execute(key, path, request, () -> save(buyer, listing, request, correlationId),
                result -> result.status().equals("PENDING_SELLER") && result.version() == 1 && result.currentRound() == 1
                        && offers.submittedBy(result.offerId(), listing, request.expectedContentVersion(),
                                buyer, request.amountCents(), request.message()));
    }

    private Result save(UUID buyer, UUID listing, OfferRequest request, String correlationId) {
        var item = listings.lockForOffer(listing).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (item.sellerId().equals(buyer)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        if (item.activeTradeId() != null || item.status().equals("RESERVED")) {
            throw new Conflict("LISTING_OCCUPIED", "The listing is reserved.", false);
        }
        if (!item.status().equals("AVAILABLE")) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if (item.contentVersion() != request.expectedContentVersion()) {
            throw new Conflict("STALE_VERSION", "Reload the listing before submitting.", false);
        }

        var waiting = offers.lockWaiting(listing, buyer);
        var price = listings.price(listing, item.contentVersion());
        var now = listings.decisionTime();
        if (!now.isBefore(item.expiresAt())) {
            throw new Conflict("DEADLINE_PASSED", "The listing has expired.", false);
        }
        if (!price.permits(request.amountCents())) {
            throw DraftRequest.invalid();
        }
        if (waiting.isPresent() && !expiry.expireLocked(waiting.get(), item.sellerId(), now, correlationId)) {
            throw new Conflict("ACTIVE_OFFER_EXISTS", "An offer is already pending.", false);
        }

        var id = Ids.newId();
        var deadline = lifetime.deadline(now);
        offers.submit(id, listing, item.contentVersion(), buyer, item.sellerId(), request.amountCents(),
                request.message(), now, deadline);
        outbox.offerSubmitted(Ids.newId(), id, item.sellerId(), correlationId, now);
        return new Result(id, "PENDING_SELLER", 1, 1, deadline);
    }
}
