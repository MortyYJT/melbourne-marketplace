package com.melbournemarketplace.app;

import com.melbournemarketplace.common.Outbox;
import com.melbournemarketplace.listing.DraftListings;
import com.melbournemarketplace.trade.OfferNegotiations;
import com.melbournemarketplace.trade.OfferSubmissions;
import java.time.Instant;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OfferExpiry {
    private final DraftListings listings;
    private final OfferNegotiations negotiations;
    private final OfferSubmissions offers;
    private final Outbox outbox;

    OfferExpiry(DraftListings listings, OfferNegotiations negotiations, OfferSubmissions offers, Outbox outbox) {
        this.listings = listings;
        this.negotiations = negotiations;
        this.offers = offers;
        this.outbox = outbox;
    }

    @Transactional
    public boolean expireIfDue(UUID id, int round, Instant deadline, String correlationId) {
        var target = negotiations.locate(id);
        if (target.isEmpty()) return false;
        var listing = target.get().listingId();
        var item = listings.lockForOffer(listing);
        if (item.isEmpty()) return false;
        var current = negotiations.lock(listing, id);
        if (current.isEmpty() || current.get().currentRound() != round
                || !current.get().expiresAt().equals(deadline)) return false;
        var latest = negotiations.round(id, round);
        if (!latest.expiresAt().equals(deadline)) return false;
        var now = listings.decisionTime();
        return current.get().due(now) && expireLocked(id, item.get().sellerId(), now, correlationId);
    }

    // Both entry points already own the listing and offer locks. A reservation never pauses this clock.
    boolean expireLocked(UUID id, UUID seller, Instant now, String correlationId) {
        var ended = offers.expire(id, now);
        if (ended.isEmpty()) return false;
        var offer = ended.get();
        outbox.offerExpired(id, offer.version(), offer.currentRound(), offer.buyerId(), seller, correlationId, now);
        return true;
    }
}
