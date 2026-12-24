package com.melbournemarketplace.trade;

import jakarta.validation.constraints.*;
import java.util.UUID;

record EligibilityCommand(@NotNull UUID sellerId, @NotNull Boolean eligible,
                          @NotNull @Min(0) @Max(9007199254740991L) Long expectedVersion) {}
