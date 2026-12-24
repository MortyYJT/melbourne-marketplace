package com.melbournemarketplace.app;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.melbournemarketplace.listing.DraftListings.Price;
import com.melbournemarketplace.listing.HistoricListings.Listing;
import com.melbournemarketplace.listing.HistoricListings.Summary;
import com.melbournemarketplace.trade.OfferHistory.Offer;
import com.melbournemarketplace.trade.OfferHistory.Selection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@JsonInclude(JsonInclude.Include.NON_NULL)
record OfferView(UUID offerId, String status, long version, int currentRound, Instant expiresAt,
                 UUID buyerId, UUID sellerId, UUID listingId, long listingVersion, Boolean buyerRisk,
                 boolean frozen, HistoricSummary summary, List<Round> rounds, List<String> allowedActions) {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record HistoricSummary(String title, long priceCents, String appearance, PhotoStore.Image cover,
                           String listingStatus) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Round(int round, UUID actorId, String action, long amountCents, String message,
                 Instant occurredAt, Instant expiresAt) {}

    static OfferView of(UUID viewer, Offer offer, Listing listing, Summary original, PhotoStore.Image cover,
                        List<Round> rounds, Selection selection, Boolean risk, boolean hasChannel, Instant now) {
        var listingStatus = listing.statusAt(now);
        var summary = new HistoricSummary(original.title(), original.priceCents(), original.appearance(),
                cover, listingStatus);
        var latest = rounds.getLast();
        boolean waiting = offer.status().equals("PENDING_SELLER") || offer.status().equals("PENDING_BUYER");
        boolean elapsed = waiting && !now.isBefore(offer.expiresAt());
        boolean current = waiting && !elapsed && offer.listingVersionNo() == listing.contentVersion()
                && latest.round() == offer.currentRound() && latest.expiresAt().equals(offer.expiresAt());
        boolean frozen = current && listingStatus.equals("RESERVED") && selection != null
                && selection.listingId().equals(listing.id()) && selection.listingVersionNo() == listing.contentVersion()
                && !selection.offerId().equals(offer.id());
        boolean buyer = viewer.equals(offer.buyerId());
        boolean maySelect = current && !buyer && hasChannel && offer.status().equals("PENDING_SELLER")
                && latest.actorId().equals(offer.buyerId())
                && new Price(original.priceMode(), original.priceCents()).permits(latest.amountCents());
        List<String> actions = List.of();
        if (frozen && buyer) actions = List.of("withdraw");
        if (frozen && maySelect && selection.pendingDeadline() != null
                && ReservationExpiry.due(now, selection.pendingDeadline())) actions = List.of("accept");
        if (current && listingStatus.equals("AVAILABLE")) {
            actions = actions(offer, latest, buyer, original, maySelect);
        }
        return new OfferView(offer.id(), elapsed ? "EXPIRED" : offer.status(), offer.version(), offer.currentRound(),
                offer.expiresAt(), offer.buyerId(), offer.sellerId(), offer.listingId(), offer.listingVersionNo(),
                risk, frozen, summary, rounds, actions);
    }

    private static List<String> actions(Offer offer, Round latest, boolean buyer, Summary original, boolean maySelect) {
        boolean awaitingBuyer = offer.status().equals("PENDING_BUYER");
        var previous = awaitingBuyer ? offer.sellerId() : offer.buyerId();
        if (!latest.actorId().equals(previous)) return List.of();
        boolean responder = buyer == awaitingBuyer;
        var actions = new ArrayList<String>();
        if (original.priceMode().equals("NEGOTIABLE")) {
            actions.add(responder ? "COUNTER" : "UPDATE");
            if (responder && buyer) actions.add("AGREE");
        }
        if (buyer) actions.add("withdraw");
        if (responder) actions.add("reject");
        if (maySelect) actions.add("accept");
        return actions;
    }
}
