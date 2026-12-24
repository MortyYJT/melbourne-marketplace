package com.melbournemarketplace.app;

import com.melbournemarketplace.listing.CurrentListings;
import com.melbournemarketplace.listing.DraftListings;
import com.melbournemarketplace.trade.ContactCommitments;
import com.melbournemarketplace.trade.ContactCommitments.Stage;
import com.melbournemarketplace.trade.Reservations;
import com.melbournemarketplace.user.UserAccounts;
import com.melbournemarketplace.user.UserContacts;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class TradeContacts {
    private final Reservations trades;
    private final CurrentListings listings;
    private final ContactCommitments commitments;
    private final UserAccounts users;
    private final UserContacts contacts;
    private final DraftListings clock;
    private final Duration window;

    TradeContacts(Reservations trades, CurrentListings listings, ContactCommitments commitments, UserAccounts users,
                  UserContacts contacts, DraftListings clock,
                  @Value("${marketplace.trades.contact-window:7d}") Duration window) {
        if (!window.isPositive()) throw new IllegalArgumentException("Use a positive contact window.");
        this.trades = trades;
        this.listings = listings;
        this.commitments = commitments;
        this.users = users;
        this.contacts = contacts;
        this.clock = clock;
        this.window = window;
    }

    @Transactional
    public List<UserContacts.Contact> read(UUID actor, UUID trade) {
        var access = lock(actor, trade);
        var owner = access.counterparty();
        contacts.lockForRead(owner);
        var grants = trades.granted(trade, owner);
        if (!access.stage().visible(clock.decisionTime(), window)) throw hidden();
        var values = contacts.authorized(owner, grants.toArray(String[]::new));
        // The shared locks hold the state and values stable, but a query can still cross the cutoff.
        if (!access.stage().visible(clock.decisionTime(), window)) throw hidden();
        return values;
    }

    @Transactional
    public void replace(UUID actor, UUID trade, TradeChannels request) {
        var access = lock(actor, trade);
        var stage = access.stage();
        if (!access.active()) throw conflict("TRADE_NOT_ACTIVE");
        if (stage.version() != request.expectedTradeVersion()) throw conflict("STALE_VERSION");
        if (stage.status().equals("PENDING_CONFIRMATION") && !access.seller()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }

        users.lock(actor).orElseThrow(TradeContacts::hidden);
        var usable = contacts.channels(actor);
        var current = trades.granted(trade, actor);
        var now = clock.decisionTime();
        if (stage.elapsed(now)) throw conflict("DEADLINE_PASSED");
        var selected = request.contactChannels();
        if (!usable.containsAll(selected)) throw DraftRequest.invalid();
        if (!selected.containsAll(current)) commitments.revokeOthers(trade, actor, selected.toArray(String[]::new));
        var added = selected.stream().filter(type -> !current.contains(type)).toList();
        if (!added.isEmpty()) trades.grant(trade, actor, added, now);
    }

    private record Access(Stage stage, UUID counterparty, boolean seller, boolean active) {}

    private Access lock(UUID actor, UUID trade) {
        var parties = trades.locate(trade).filter(p -> p.includes(actor)).orElseThrow(TradeContacts::hidden);
        var listing = listings.lock(parties.listingId()).orElseThrow(TradeContacts::hidden);
        if (!listing.sellerId().equals(parties.sellerId())) throw hidden();
        var stage = commitments.lock(trade, parties, listing.contentVersion()).orElseThrow(TradeContacts::hidden);
        boolean active = switch (stage.status()) {
            case "PENDING_CONFIRMATION", "RESERVED", "PENDING_COMPLETION" -> true;
            default -> false;
        };
        if (active && !trade.equals(listing.activeTradeId())) throw hidden();
        if (stage.status().equals("COMPLETED")
                && !(listing.status().equals("SOLD") && "TRADE".equals(listing.saleSource()))) throw hidden();
        var seller = parties.sellerId().equals(actor);
        return new Access(stage, seller ? parties.buyerId() : parties.sellerId(), seller, active);
    }

    private static CommandClaims.Conflict conflict(String code) {
        return new CommandClaims.Conflict(code, "Reload the trade before changing contacts.", false);
    }

    private static ResponseStatusException hidden() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
}
