package com.melbournemarketplace.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.melbournemarketplace.app.ListingCache.Content;
import com.melbournemarketplace.app.ListingCache.Revision;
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
    private enum View { SELLER, VISITOR, ACCEPTED }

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

    private boolean matches(Current current, Revision revision) {
        return current.status().equals("AVAILABLE") && current.contentVersion() == revision.contentVersion()
                && current.readVersion() == revision.readVersion();
    }

    @Transactional
    public Content loadPublic(Revision revision) {
        var current = listings.lock(revision.listingId()).orElseThrow(this::hidden);
        if (!matches(current, revision) || !clock.decisionTime().isBefore(current.expiresAt())) return null;
        var draft = versions.content(revision.listingId(), revision.contentVersion());
        return clock.decisionTime().isBefore(current.expiresAt()) ? Content.from(revision, draft) : null;
    }

    @Transactional
    public ObjectNode read(UUID id, UUID viewer) {
        return read(id, viewer, null);
    }

    @Transactional
    public ObjectNode read(UUID id, UUID viewer, Content candidate) {
        var current = listings.lock(id).orElseThrow(this::hidden);
        boolean seller = current.sellerId().equals(viewer);
        var permitted = permission(id, current, viewer, seller);
        boolean reusable = !seller && candidate != null && id.equals(candidate.revision().listingId())
                && matches(current, candidate.revision());
        var body = render(id, current, permitted, seller ? View.SELLER : View.VISITOR, reusable ? candidate : null);
        if (body == null) throw hidden();
        return body;
    }

    // An elapsed grant removes the optional snapshot without hiding the participant's own timeline.
    ObjectNode accepted(UUID id, Current current, Predicate<Instant> permitted) {
        return render(id, current, permitted, View.ACCEPTED, null);
    }

    private ObjectNode render(UUID id, Current current, Predicate<Instant> permitted, View view,
                              Content candidate) {
        var media = listings.lockMedia(id, current.contentVersion(), current.sellerId());
        var now = clock.decisionTime();
        if (!permitted.test(now)) return null;

        var draft = candidate == null ? versions.content(id, current.contentVersion()) : candidate.draft();
        ObjectNode body = json.valueToTree(draft);
        body.removeNulls();
        var ids = body.putArray("photoIds");
        var images = body.putArray("images");
        for (var photo : media) {
            if (photo.readyAt() == null || photo.readyAt().isAfter(now)) continue;
            if (photo.thumbKey() != null) {
                // Loading content or signing an earlier variant may have consumed the remaining grant.
                if (!permitted.test(clock.decisionTime())) return null;
                body.set("cover", json.valueToTree(photos.sign(photo.photoId(), photo.thumbKey())));
            }
            if (photo.imageKey() != null) {
                if (!permitted.test(clock.decisionTime())) return null;
                ids.add(photo.photoId().toString());
                images.add(json.valueToTree(photos.sign(photo.photoId(), photo.imageKey())));
            }
        }

        if (view == View.VISITOR) body.put("sellerRisk", risk.countAt(current.sellerId(), clock.decisionTime()).active());

        // Shared locks prevent a state switch until signing finishes. Time can still cross a deadline.
        var finished = clock.decisionTime();
        if (!permitted.test(finished)) return null;
        boolean elapsed = current.expiresAt() != null && !finished.isBefore(current.expiresAt());
        body.put("listingId", id.toString()).put("sellerId", current.sellerId().toString())
                .put("contentVersion", current.contentVersion()).put("readVersion", current.readVersion())
                .put("status", elapsed ? "OFFLINE" : current.status());
        if (current.publishedAt() != null) body.put("publishedAt", current.publishedAt().toString());
        if (current.expiresAt() != null && !elapsed) body.put("expiresAt", current.expiresAt().toString());
        var actions = body.putArray("allowedActions");
        if (view == View.SELLER && !elapsed) {
            switch (current.status()) {
                case "AVAILABLE" -> actions.add("renew").add("unpublish");
                case "DRAFT", "OFFLINE" -> actions.add("editListing");
            }
        }
        return body;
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
