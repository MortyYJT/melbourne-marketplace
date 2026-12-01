package com.melbournemarketplace.listing;

import jakarta.validation.constraints.*;

record VersionRequest(@NotNull @Min(1) @Max(ListingInput.MAX_NUMBER) Long expectedContentVersion) {}
