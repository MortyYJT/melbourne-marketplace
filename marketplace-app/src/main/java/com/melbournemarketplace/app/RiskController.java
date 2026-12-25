package com.melbournemarketplace.app;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.melbournemarketplace.listing.DraftListings;
import com.melbournemarketplace.user.CancellationRisk;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class RiskController {
    private final CancellationRisk risk;
    private final DraftListings clock;

    RiskController(CancellationRisk risk, DraftListings clock) {
        this.risk = risk;
        this.clock = clock;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Summary(boolean active, long count30Days, int threshold, String explanation, Instant nextExpiryAt) {}

    @GetMapping("/api/v1/users/me/risk")
    Summary mine(@AuthenticationPrincipal Jwt access, HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        if (!request.getParameterMap().isEmpty()) throw DraftRequest.malformed();
        var count = risk.countAt(UUID.fromString(access.getSubject()), clock.decisionTime());
        return new Summary(count.active(), count.total(), CancellationRisk.THRESHOLD,
                "Six voluntary cancellations as buyer or seller activate the flag. "
                        + "Each counts for the period set at cancellation (normally 30 days). "
                        + "It clears at five or fewer. Declines and timeouts do not count.", count.nextExpiryAt());
    }
}
