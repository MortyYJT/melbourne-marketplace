package com.melbournemarketplace.app;

import com.melbournemarketplace.app.ListingPages.Card;
import com.melbournemarketplace.app.ListingPages.Page;
import com.melbournemarketplace.listing.Catalog;
import com.melbournemarketplace.listing.DraftListings;
import com.melbournemarketplace.listing.ListingCards;
import com.melbournemarketplace.listing.ListingCards.Cover;
import com.melbournemarketplace.search.ListingSearch;
import com.melbournemarketplace.search.PublicSearch;
import com.melbournemarketplace.search.PublicSearch.Filter;
import com.melbournemarketplace.search.PublicSearch.Position;
import com.melbournemarketplace.search.PublicSearch.Row;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
final class PublicListingPages {
    private final PublicSearch search;
    private final ListingSearch terms;
    private final Catalog catalog;
    private final ListingCards cards;
    private final DraftListings clock;
    private final ListingCursors cursors;
    private final PhotoStore photos;
    private final TransactionTemplate transaction;

    PublicListingPages(PublicSearch search, ListingSearch terms, Catalog catalog, ListingCards cards,
                       DraftListings clock, ListingCursors cursors, PhotoStore photos, PlatformTransactionManager manager) {
        this.search = search;
        this.terms = terms;
        this.catalog = catalog;
        this.cards = cards;
        this.clock = clock;
        this.cursors = cursors;
        this.photos = photos;
        this.transaction = new TransactionTemplate(manager);
    }

    Page read(Filter filter, String domain, String cursor, int limit) {
        var after = cursor == null ? null : decode(domain, cursor);
        if (filter.suburb() != null && !catalog.supportsDistances(filter.suburb(), Catalog.SUBURB_VERSION)) {
            throw DraftRequest.malformed();
        }
        var expression = filter.q() == null ? null : terms.expression(filter.q());
        if ("".equals(expression)) return new Page(List.of(), null);
        for (int attempt = 0; attempt < 3; attempt++) {
            var result = transaction.execute(tx -> locked(filter, expression, domain, after, limit));
            if (result != null) return result;
        }
        throw new DataRetrievalFailureException("Public page changed during the read.");
    }

    private Page locked(Filter filter, String expression, String domain, Position after, int limit) {
        var rows = search.page(filter, expression, Catalog.SUBURB_VERSION, after, limit + 1);
        if (rows.isEmpty()) return new Page(List.of(), null);
        var ids = rows.stream().limit(limit).map(Row::id).toList();
        if (cards.lockPublic(ids).size() != ids.size()) return null;
        var covers = new HashMap<UUID, Cover>();
        for (var cover : cards.lockCovers(true, ids)) covers.put(cover.listingId(), cover);

        // A withdrawal or new version may have committed while we waited for a listing or image.
        if (!rows.equals(search.page(filter, expression, Catalog.SUBURB_VERSION, after, limit + 1))) return null;
        var deadline = rows.stream().map(Row::expiresAt).min(Instant::compareTo).orElseThrow();
        if (!clock.decisionTime().isBefore(deadline)) return null;
        var items = new ArrayList<Card>();
        for (var row : rows.subList(0, ids.size())) {
            var cover = covers.get(row.id());
            var image = cover == null ? null : photos.sign(cover.photoId(), cover.thumbKey());
            items.add(new Card(row.id(), "AVAILABLE", row.title(), row.priceMode(), row.priceCents(),
                    row.appearance(), row.suburbId(), image, row.contentVersion(), row.readVersion(),
                    row.publishedAt(), row.distanceMeters()));
        }
        String next = null;
        if (rows.size() > limit) {
            var last = rows.get(limit - 1).position();
            next = cursors.sign(domain, last.key() + "/" + last.time() + "/" + last.id());
        }
        return clock.decisionTime().isBefore(deadline) ? new Page(items, next) : null;
    }

    private Position decode(String domain, String cursor) {
        var fields = cursors.verify(domain, cursor).split("/");
        return new Position(new BigDecimal(fields[0]), Instant.parse(fields[1]), UUID.fromString(fields[2]));
    }
}
