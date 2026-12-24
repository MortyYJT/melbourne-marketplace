package com.melbournemarketplace.search;

import java.time.Instant;
import java.util.List;

public record SearchPage(List<Item> items, String nextCursor, Instant cursorExpiresAt) {
    public record Item(
            String id,
            String sellerId,
            String title,
            String description,
            String category,
            String condition,
            String status,
            String suburb,
            long priceCents,
            List<String> imageRefs,
            Instant createdAt,
            Instant updatedAt,
            Double distanceKm) {}
}
