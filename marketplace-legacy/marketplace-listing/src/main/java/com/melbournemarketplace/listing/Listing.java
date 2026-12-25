package com.melbournemarketplace.listing;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

record Listing(UUID id, UUID sellerId, String title, String description, String category,
               ListingInput.Condition condition, long priceCents, List<String> imageRefs, String suburb,
               ListingStatus status, long contentVersion, long tradabilityVersion, boolean archived,
               Instant createdAt, Instant updatedAt, @JsonIgnore long readVersion) {
    boolean publiclyVisible() { return !archived && status.publicStatus(); }
}
