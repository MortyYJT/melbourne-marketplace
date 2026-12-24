package com.melbournemarketplace.trade;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.UUID;

record OfferQuery(Role role, UUID listingId, Offer.Status status,
                  @Min(0) @Max(10000) Integer page, @Min(1) @Max(100) Integer size) {
    enum Role { BUYER, SELLER }
    OfferQuery {
        role = role == null ? Role.BUYER : role;
        page = page == null ? 0 : page;
        size = size == null ? 20 : size;
    }
}
