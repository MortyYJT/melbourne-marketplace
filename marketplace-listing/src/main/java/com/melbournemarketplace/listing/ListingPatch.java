package com.melbournemarketplace.listing;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import jakarta.validation.constraints.*;
import java.util.HashSet;
import java.util.List;

class ListingPatch {
    @NotNull @Min(1) @Max(ListingInput.MAX_NUMBER)
    @JsonSetter Long expectedContentVersion;
    // Omission is unchanged; an explicitly supplied null is invalid at the JSON boundary.
    @JsonSetter(nulls = Nulls.FAIL) @Pattern(regexp = ListingInput.NONBLANK) @CodePointLimit(max = 120)
    String title;
    @JsonSetter(nulls = Nulls.FAIL) @Pattern(regexp = ListingInput.NONBLANK) @CodePointLimit(max = 5000)
    String description;
    @JsonSetter(nulls = Nulls.FAIL) @Pattern(regexp = ListingInput.CATEGORY) @Size(max = 40)
    String category;
    @JsonSetter(nulls = Nulls.FAIL) ListingInput.Condition condition;
    @JsonSetter(nulls = Nulls.FAIL) @Min(0) @Max(ListingInput.MAX_NUMBER) Long priceCents;
    @JsonSetter(nulls = Nulls.FAIL) @Size(min = 1, max = 10)
    List<@NotNull @Pattern(regexp = ListingInput.IMAGE_REF) @Size(max = 256) String> imageRefs;
    @JsonSetter(nulls = Nulls.FAIL) @Pattern(regexp = ListingInput.NONBLANK) @CodePointLimit(max = 100)
    String suburb;

    @JsonIgnore
    @AssertTrue(message = "at least one metadata field is required")
    public boolean isMetadataPresent() {
        return title != null || description != null || category != null || condition != null
                || priceCents != null || imageRefs != null || suburb != null;
    }

    @JsonIgnore
    @AssertTrue(message = "image references must be distinct")
    public boolean isDistinctImages() {
        return imageRefs == null || new HashSet<>(imageRefs).size() == imageRefs.size();
    }
}
