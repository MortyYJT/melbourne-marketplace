package com.melbournemarketplace.app;

import static java.util.function.Function.identity;
import static java.util.stream.Collectors.toMap;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.melbournemarketplace.listing.CurrentListings;
import com.melbournemarketplace.listing.DraftListings;
import com.melbournemarketplace.listing.HistoricListings;
import com.melbournemarketplace.listing.HistoricListings.Listing;
import com.melbournemarketplace.trade.TradeHistory;
import com.melbournemarketplace.trade.TradeHistory.Position;
import com.melbournemarketplace.trade.TradeHistory.Reference;
import com.melbournemarketplace.trade.TradeHistory.Trade;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@Transactional
class TradeViews {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Page(List<TradeView> items, String nextCursor) {}

    private final TradeHistory history;
    private final HistoricListings listings;
    private final CurrentListings current;
    private final ListingDetails details;
    private final DraftListings clock;
    private final ListingCursors cursors;

    TradeViews(TradeHistory history, HistoricListings listings, CurrentListings current, ListingDetails details,
               DraftListings clock, ListingCursors cursors) {
        this.history = history;
        this.listings = listings;
        this.current = current;
        this.details = details;
        this.clock = clock;
        this.cursors = cursors;
    }

    public TradeView detail(UUID viewer, UUID id) {
        var ref = history.locate(viewer, id).orElseThrow(TradeViews::hidden);
        var item = current.lock(ref.listingId()).orElseThrow(TradeViews::hidden);
        var batch = load(viewer, List.of(id));
        var trade = batch.checked(ref, item.sellerId());
        boolean sold = trade.status().equals("COMPLETED") && item.status().equals("SOLD")
                && "TRADE".equals(item.saleSource()) && item.contentVersion() == trade.listingVersionNo();
        Predicate<Instant> permitted = now -> sold ? !now.isBefore(trade.completedAt())
                : trade.active(item.activeTradeId(), item.contentVersion(), now);
        var listing = permitted.test(clock.decisionTime()) ? details.accepted(ref.listingId(), item, permitted) : null;
        var finished = clock.decisionTime();
        return TradeView.of(viewer, trade, batch.steps.get(id), batch.grants.get(id),
                trade.active(item.activeTradeId(), item.contentVersion(), finished),
                permitted.test(finished) ? listing : null);
    }

    public Page page(UUID viewer, int limit, String cursor) {
        String scope = "trade-page-v1|mine|" + viewer;
        Position after = null;
        if (cursor != null) {
            var parts = cursors.verify(scope, cursor).split("/");
            after = new Position(Instant.parse(parts[0]), UUID.fromString(parts[1]));
        }
        var rows = history.page(viewer, after, limit + 1);
        if (rows.isEmpty()) return new Page(List.of(), null);
        var refs = rows.subList(0, Math.min(rows.size(), limit));
        var last = refs.getLast();
        var next = rows.size() > limit ? cursors.sign(scope, last.createdAt() + "/" + last.id()) : null;
        var locked = listings.lock(refs.stream().map(Reference::listingId).distinct().toList())
                .stream().collect(toMap(Listing::id, identity()));
        var batch = load(viewer, refs.stream().map(Reference::id).toList());
        var now = clock.decisionTime();
        var items = new ArrayList<TradeView>();
        for (var ref : refs) {
            var item = locked.get(ref.listingId());
            var trade = batch.checked(ref, item.sellerId());
            items.add(TradeView.of(viewer, trade, batch.steps.get(ref.id()), batch.grants.get(ref.id()),
                    trade.active(item.activeTradeId(), item.contentVersion(), now), null));
        }
        return new Page(items, next);
    }

    // Listing locks precede all selected offers and trades. Re-read after each wait at READ COMMITTED.
    private Batch load(UUID viewer, List<UUID> ids) {
        history.lockOffers(ids);
        var trades = history.lock(viewer, ids).stream().collect(toMap(Trade::id, identity()));
        var steps = new HashMap<UUID, List<TradeView.Step>>();
        for (var step : history.steps(ids)) {
            steps.computeIfAbsent(step.tradeId(), ignored -> new ArrayList<>())
                    .add(new TradeView.Step(step.status(), step.at()));
        }
        var grants = new HashMap<UUID, List<String>>();
        for (var grant : history.selected(viewer, ids)) {
            grants.computeIfAbsent(grant.tradeId(), ignored -> new ArrayList<>()).add(grant.channel());
        }
        return new Batch(trades, steps, grants);
    }

    private record Batch(Map<UUID, Trade> trades, Map<UUID, List<TradeView.Step>> steps,
                         Map<UUID, List<String>> grants) {
        Trade checked(Reference ref, UUID seller) {
            var trade = trades.get(ref.id());
            if (trade == null || !ref.listingId().equals(trade.listingId()) || !seller.equals(trade.sellerId())) throw hidden();
            return trade;
        }
    }

    private static ResponseStatusException hidden() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
}
