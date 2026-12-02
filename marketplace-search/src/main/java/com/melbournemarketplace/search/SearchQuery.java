package com.melbournemarketplace.search;

import jakarta.validation.constraints.*;

public record SearchQuery(
        @Size(max = 200) String q,
        @Size(max = 40) @Pattern(regexp = "[a-z][a-z0-9-]*") String category,
        @Min(0) @Max(9007199254740991L) Long minPriceCents,
        @Min(0) @Max(9007199254740991L) Long maxPriceCents,
        Condition condition,
        Status status,
        @Size(max = 100) String originSuburb,
        @DecimalMin("0.1") @DecimalMax("100") Double radiusKm,
        Sort sort,
        @Min(1) @Max(100) Integer size,
        @Size(max = 16384) String cursor) {
    public enum Sort {
        RELEVANCE,
        DISTANCE,
        NEWEST
    }

    public enum Condition {
        NEW,
        LIKE_NEW,
        GOOD,
        FAIR,
        POOR
    }

    public enum Status {
        AVAILABLE,
        RESERVED,
        SOLD
    }

    public SearchQuery {
        q = q == null || q.isBlank() ? null : q.trim();
        sort = sort == null ? Sort.RELEVANCE : sort;
        size = size == null ? 20 : size;
    }

    @AssertTrue(message = "minPriceCents must not exceed maxPriceCents")
    public boolean isPriceRangeValid() {
        return minPriceCents == null || maxPriceCents == null || minPriceCents <= maxPriceCents;
    }

    @AssertTrue(message = "Geo queries require originSuburb; unused originSuburb is not accepted")
    public boolean isGeoValid() {
        return (radiusKm != null || sort == Sort.DISTANCE)
                == (originSuburb != null && !originSuburb.isBlank());
    }

    SearchQuery withoutCursor() {
        return new SearchQuery(
                q,
                category,
                minPriceCents,
                maxPriceCents,
                condition,
                status,
                originSuburb,
                radiusKm,
                sort,
                size,
                null);
    }
}
