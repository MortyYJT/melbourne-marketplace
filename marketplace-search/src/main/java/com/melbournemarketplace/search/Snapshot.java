package com.melbournemarketplace.search;

import java.time.Instant;
import java.util.List;

/** Complete public index snapshot; readVersion, not the other versions, fences ES writes. */
public record Snapshot(
        String id,
        String sellerId,
        String title,
        String description,
        String category,
        String condition,
        String status,
        String suburb,
        long priceCents,
        long readVersion,
        long contentVersion,
        long tradabilityVersion,
        Instant createdAt,
        Instant updatedAt,
        boolean visible,
        boolean deleted,
        List<String> imageRefs,
        Centroids.Point location) {
    SearchPage.Item item(Centroids.Point origin) {
        return new SearchPage.Item(
                id,
                sellerId,
                title,
                description,
                category,
                condition,
                status,
                suburb,
                priceCents,
                imageRefs,
                createdAt,
                updatedAt,
                Centroids.distance(origin, location));
    }
}
