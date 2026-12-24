package com.melbournemarketplace.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.melbournemarketplace.listing.CurrentListings;
import com.melbournemarketplace.listing.CurrentListings.Current;
import com.melbournemarketplace.listing.DraftListings;
import com.melbournemarketplace.trade.ListingAccess;
import com.melbournemarketplace.user.CancellationRisk;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Predicate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class ListingDetails {
    private final CurrentListings listings;
    private final DraftListings clock;
    private final ListingAccess access;
    private final DraftVersions versions;
    private final PhotoStore photos;
    private final ObjectMapper json;
    private final CancellationRisk risk;

    ListingDetails(CurrentListings listings, DraftListings clock, ListingAccess access, DraftVersions versions,
                   PhotoStore photos, ObjectMapper json, CancellationRisk risk) {
        this.listings = listings;
        this.clock = clock;
        this.access = access;
        this.versions = versions;
        this.photos = photos;
        this.json = json;
        this.risk = risk;
    }

    @Transactional
    public ObjectNode read(UUID id, UUID viewer) {
        var current = listings.lock(id).orElseThrow(this::hidden);
        boolean seller = current.sellerId().equals(viewer);
        var permitted = permission(id, current, viewer, seller);
        var media = listings.lockMedia(id, current.contentVersion(), current.sellerId());
        var now = clock.decisionTime();
        if (!permitted.test(now)) throw hidden();

        ObjectNode body = json.valueToTree(versions.content(id, current.contentVersion()));
        body.removeNulls();
        var ids = body.putArray("photoIds");
        var images = body.putArray("images");
        for (var photo : media) {
            if (photo.readyAt() == null || photo.readyAt().isAfter(now)) continue;
            if (photo.thumbKey() != null) {
                body.set("cover", json.valueToTree(sign(permitted, photo.photoId(), photo.thumbKey())));
            }
            if (photo.imageKey() != null) {
                ids.add(photo.photoId().toString());
                images.add(json.valueToTree(sign(permitted, photo.photoId(), photo.imageKey())));
            }
        }

        if (!seller) body.put("sellerRisk", risk.countAt(current.sellerId(), clock.decisionTime()).active());

        // Shared locks prevent a state switch until signing finishes. Time can still cross a deadline.
        var finished = clock.decisionTime();
        if (!permitted.test(finished)) throw hidden();
        boolean elapsed = current.expiresAt() != null && !finished.isBefore(current.expiresAt());
        body.put("listingId", id.toString()).put("sellerId", current.sellerId().toString())
                .put("contentVersion", current.contentVersion()).put("readVersion", current.readVersion())
                .put("status", elapsed ? "OFFLINE" : current.status());
        if (current.publishedAt() != null) body.put("publishedAt", current.publishedAt().toString());
        if (current.expiresAt() != null && !elapsed) body.put("expiresAt", current.expiresAt().toString());
        var actions = body.putArray("allowedActions");
        if (seller && !elapsed) {
            switch (current.status()) {
                case "AVAILABLE" -> actions.add("renew").add("unpublish");
                case "DRAFT", "OFFLINE" -> actions.add("editListing");
            }
        }
        return body;
    }

    private PhotoStore.Image sign(Predicate<Instant> permitted, UUID photoId, String key) {
        // Loading the content or signing an earlier variant can consume the remaining grant.
        if (!permitted.test(clock.decisionTime())) throw hidden();
        return photos.sign(photoId, key);
    }

    private Predicate<Instant> permission(UUID id, Current current, UUID viewer, boolean seller) {
        if (seller) return now -> true;
        if (current.status().equals("AVAILABLE")) return now -> now.isBefore(current.expiresAt());
        boolean sold = current.status().equals("SOLD") && "TRADE".equals(current.saleSource());
        if (viewer == null || !(sold || current.status().equals("RESERVED"))) throw hidden();

        access.lockOffers(id, current.contentVersion(), viewer, current.activeTradeId());
        var evidence = access.lockTrade(id, current.contentVersion(), current.sellerId(), viewer, current.activeTradeId())
                .orElseThrow(this::hidden);
        return now -> evidence.permits(viewer, now);
    }

    private ResponseStatusException hidden() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
}
