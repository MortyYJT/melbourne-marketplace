package com.melbournemarketplace.listing;

import jakarta.validation.constraints.*;

record ListingQuery(@Min(0) @Max(10000) Integer page, @Min(1) @Max(100) Integer size, Sort sort,
                    @Pattern(regexp = ListingInput.CATEGORY) @Size(max = 40) String category,
                    ListingInput.Condition condition,
                    @Pattern(regexp = ListingInput.NONBLANK) @CodePointLimit(max = 100) String suburb,
                    @Min(0) @Max(ListingInput.MAX_NUMBER) Long minPriceCents,
                    @Min(0) @Max(ListingInput.MAX_NUMBER) Long maxPriceCents,
                    ListingStatus status, Boolean includeArchived) {
    enum Sort { NEWEST, PRICE_ASC, PRICE_DESC }

    ListingQuery {
        page = page == null ? 0 : page;
        size = size == null ? 20 : size;
        sort = sort == null ? Sort.NEWEST : sort;
        includeArchived = includeArchived != null && includeArchived;
    }

    @AssertTrue(message = "minimum price must not exceed maximum price")
    public boolean isPriceRangeValid() {
        return minPriceCents == null || maxPriceCents == null || minPriceCents <= maxPriceCents;
    }
}
