package com.melbournemarketplace.app;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.melbournemarketplace.app.ListingCursors.Scope;
import com.melbournemarketplace.listing.Favorites;
import com.melbournemarketplace.listing.ListingCards;
import com.melbournemarketplace.listing.ListingCards.Cover;
import com.melbournemarketplace.listing.ListingCards.Position;
import com.melbournemarketplace.listing.ListingCards.Row;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
class ListingPages {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Card(UUID listingId, String status, String title, String priceMode, Long priceCents,
                String appearance, UUID suburbId, PhotoStore.Image cover, Long contentVersion,
                Long readVersion, Instant publishedAt, Integer distanceMeters) {}

    record StatusCard(UUID listingId, String status) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Page(List<?> items, String nextCursor) {}

    private final ListingCards listings;
    private final Favorites favorites;
    private final ListingCursors cursors;
    private final PhotoStore photos;
    private final TransactionTemplate transaction;

    ListingPages(ListingCards listings, Favorites favorites, ListingCursors cursors,
                 PhotoStore photos, PlatformTransactionManager manager) {
        this.listings = listings;
        this.favorites = favorites;
        this.cursors = cursors;
        this.photos = photos;
        this.transaction = new TransactionTemplate(manager);
    }

    @Transactional
    public void save(UUID user, UUID listing) {
        favorites.lockListing(listing).orElseThrow(this::hidden);
        if (favorites.saved(user, listing)) return;
        if (favorites.saveAvailable(user, listing) == 0) throw hidden();
    }

    private ResponseStatusException hidden() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND);
    }

    Page read(Scope scope, int limit, String cursor) {
        var after = cursor == null ? null : cursors.decode(scope, cursor);
        // If the page moved during a lock wait, restart without holding the old set of locks.
        for (int attempt = 0; attempt < 3; attempt++) {
            var result = transaction.execute(tx -> readLocked(scope, limit, after));
            if (result != null) return result;
        }
        throw new DataRetrievalFailureException("Listing page changed during the read.");
    }

    private Page readLocked(Scope scope, int limit, Position after) {
        var rows = listings.page(scope.user(), scope.favorites(), scope.status(), after, limit + 1);
        if (rows.isEmpty()) return new Page(List.of(), null);
        var ids = rows.stream().limit(limit).map(Row::id).toList();
        if (listings.lockListings(scope.user(), scope.favorites(), ids).size() != ids.size()) return null;
        var covers = new HashMap<UUID, Cover>();
        for (var cover : listings.lockCovers(scope.favorites(), ids)) covers.put(cover.listingId(), cover);

        // Recheck the ordered page, including its lookahead, after every blocking lock.
        if (!rows.equals(listings.page(scope.user(), scope.favorites(), scope.status(), after, limit + 1))) return null;
        var items = new ArrayList<Object>();
        for (var row : rows.subList(0, ids.size())) {
            if (scope.favorites() && !row.status().equals("AVAILABLE")) {
                items.add(new StatusCard(row.id(), row.status()));
                continue;
            }
            var cover = covers.get(row.id());
            var image = cover == null ? null : photos.sign(cover.photoId(), cover.thumbKey());
            items.add(new Card(row.id(), row.status(), row.title(), row.priceMode(), row.priceCents(),
                    row.appearance(), row.suburbId(), image, row.contentVersion(), row.readVersion(), row.publishedAt(), null));
        }
        String next = null;
        if (rows.size() > limit) {
            var last = rows.get(limit - 1);
            next = cursors.encode(scope, new Position(last.sortTime(), last.id()));
        }
        // Local signing takes time even though the underlying rows cannot change.
        if (!rows.equals(listings.page(scope.user(), scope.favorites(), scope.status(), after, limit + 1))) return null;
        return new Page(items, next);
    }
}
