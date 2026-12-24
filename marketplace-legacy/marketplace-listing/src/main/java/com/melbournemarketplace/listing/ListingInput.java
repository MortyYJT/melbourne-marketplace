package com.melbournemarketplace.listing;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.validation.constraints.*;
import java.util.HashSet;
import java.util.List;

record ListingInput(
        @NotNull @Pattern(regexp = NONBLANK) @CodePointLimit(max = 120) String title,
        @NotNull @Pattern(regexp = NONBLANK) @CodePointLimit(max = 5000) String description,
        @NotNull @Pattern(regexp = CATEGORY) @Size(max = 40) String category,
        @NotNull Condition condition,
        @NotNull @Min(0) @Max(MAX_NUMBER) Long priceCents,
        @NotNull @Size(min = 1, max = 10) List<@NotNull @Pattern(regexp = IMAGE_REF) @Size(max = 256) String> imageRefs,
        @NotNull @Pattern(regexp = NONBLANK) @CodePointLimit(max = 100) String suburb) {
    static final long MAX_NUMBER = 9007199254740991L;
    static final String NONBLANK = "(?sU).*\\S.*";
    static final String CATEGORY = "^[a-z][a-z0-9-]*$";
    static final String IMAGE_REF = "^[A-Za-z0-9][A-Za-z0-9/_-]*(\\.[A-Za-z0-9_-]+)?$";
    enum Condition { NEW, LIKE_NEW, GOOD, FAIR, POOR }

    @JsonIgnore
    @AssertTrue(message = "image references must be distinct")
    public boolean isDistinctImages() {
        return imageRefs == null || new HashSet<>(imageRefs).size() == imageRefs.size();
    }
}
