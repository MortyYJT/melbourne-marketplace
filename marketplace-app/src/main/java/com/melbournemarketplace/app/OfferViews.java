package com.melbournemarketplace.app;

import static java.util.function.Function.identity;
import static java.util.stream.Collectors.toMap;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.melbournemarketplace.listing.DraftListings;
import com.melbournemarketplace.listing.HistoricListings;
import com.melbournemarketplace.listing.HistoricListings.Listing;
import com.melbournemarketplace.listing.HistoricListings.Version;
import com.melbournemarketplace.trade.OfferHistory;
import com.melbournemarketplace.trade.OfferHistory.Offer;
import com.melbournemarketplace.trade.OfferHistory.Position;
import com.melbournemarketplace.trade.OfferHistory.Reference;
import com.melbournemarketplace.trade.OfferHistory.Selection;
import com.melbournemarketplace.user.CancellationRisk;
import com.melbournemarketplace.user.UserContacts;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@Transactional
class OfferViews {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Page(List<OfferView> items, String nextCursor) {}

    private final OfferHistory history;
    private final HistoricListings listings;
    private final CancellationRisk risks;
    private final UserContacts contacts;
    private final DraftListings clock;
    private final ListingCursors cursors;
    private final PhotoStore photos;

    OfferViews(OfferHistory history, HistoricListings listings, CancellationRisk risks, DraftListings clock,
               ListingCursors cursors, PhotoStore photos, UserContacts contacts) {
        this.history = history;
        this.listings = listings;
        this.risks = risks;
        this.contacts = contacts;
        this.clock = clock;
        this.cursors = cursors;
        this.photos = photos;
    }

    public OfferView detail(UUID viewer, UUID id) {
        var ref = history.locate(id, viewer).orElseThrow(OfferViews::hidden);
        return read(viewer, List.of(ref), listings.lock(List.of(ref.listingId())), false).getFirst();
    }

    public Page page(UUID viewer, UUID listing, int limit, String cursor) {
        String scope = "offer-page-v1|" + viewer + "|" + (listing == null ? "mine" : "listing|" + listing);
        List<Listing> locked = List.of();
        if (listing != null) {
            locked = listings.lock(List.of(listing));
            if (locked.isEmpty() || !locked.getFirst().sellerId().equals(viewer)) throw hidden();
        }
        Position after = null;
        if (cursor != null) {
            var parts = cursors.verify(scope, cursor).split("/");
            after = new Position(Instant.parse(parts[0]), UUID.fromString(parts[1]));
        }
        var rows = history.page(viewer, listing, after, limit + 1);
        if (rows.isEmpty()) return new Page(List.of(), null);
        var refs = rows.subList(0, Math.min(rows.size(), limit));
        if (listing == null) {
            locked = listings.lock(refs.stream().map(Reference::listingId).distinct().toList());
        }
        var last = refs.getLast();
        var next = rows.size() > limit ? cursors.sign(scope, last.createdAt() + "/" + last.id()) : null;
        return new Page(read(viewer, refs, locked, listing != null), next);
    }

    private List<OfferView> read(UUID viewer, List<Reference> refs, List<Listing> locked, boolean sellerPage) {
        var items = locked.stream().collect(toMap(Listing::id, identity()));
        var ids = refs.stream().map(Reference::id).toList();
        var offers = history.lock(viewer, ids).stream().collect(toMap(Offer::id, identity()));
        for (var ref : refs) {
            var item = items.get(ref.listingId());
            var offer = offers.get(ref.id());
            if (item == null || offer == null || !item.id().equals(offer.listingId())
                    || !item.sellerId().equals(offer.sellerId())) throw hidden();
        }

        // Each query below uses the authorized page, never an externally supplied version or photo.
        boolean hasChannel = offers.values().stream().anyMatch(o -> o.sellerId().equals(viewer))
                && !contacts.channels(viewer).isEmpty();
        var active = locked.stream().map(Listing::activeTradeId).filter(Objects::nonNull).toList();
        var selected = new HashMap<UUID, Selection>();
        if (!active.isEmpty()) {
            for (var row : history.selections(active)) selected.put(row.id(), row);
        }
        var rounds = new HashMap<UUID, List<OfferView.Round>>();
        for (var row : history.rounds(ids)) {
            rounds.computeIfAbsent(row.offerId(), ignored -> new ArrayList<>()).add(new OfferView.Round(
                    row.roundNo(), row.actorId(), row.action(), row.amountCents(), row.message(),
                    row.occurredAt(), row.expiresAt()));
        }
        var versions = offers.values().stream().map(OfferViews::version).distinct().toList();
        var summaries = listings.summaries(versions).stream()
                .collect(toMap(row -> new Version(row.listingId(), row.versionNo()), identity()));
        var covers = new HashMap<Version, PhotoStore.Image>();
        for (var cover : listings.lockCovers(versions)) {
            covers.put(new Version(cover.listingId(), cover.versionNo()), photos.sign(cover.photoId(), cover.thumbKey()));
        }

        // Historical access is independent of expiry. Evaluate live actions after lock waits and local signing.
        var now = clock.decisionTime();
        var flagged = sellerPage ? risks.flagged(offers.values().stream().map(Offer::buyerId).distinct().toList(),
                now.minus(Duration.ofDays(30)), now) : Set.<UUID>of();
        var result = new ArrayList<OfferView>();
        for (var ref : refs) {
            var offer = offers.get(ref.id());
            var item = items.get(ref.listingId());
            var version = version(offer);
            result.add(OfferView.of(viewer, offer, item, summaries.get(version), covers.get(version),
                    rounds.get(offer.id()), selected.get(item.activeTradeId()),
                    sellerPage ? flagged.contains(offer.buyerId()) : null, hasChannel, now));
        }
        return result;
    }

    private static Version version(Offer offer) {
        return new Version(offer.listingId(), offer.listingVersionNo());
    }

    private static ResponseStatusException hidden() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
}
