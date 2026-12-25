package com.melbournemarketplace.app;

import java.time.Duration;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
final class OfferRoundLifetime {
    private final Duration lifetime;

    OfferRoundLifetime(@Value("${marketplace.offers.round-lifetime:72h}") Duration lifetime) {
        if (!lifetime.isPositive() || lifetime.getNano() % 1_000 != 0) {
            throw new IllegalArgumentException("Use a positive offer round lifetime in whole microseconds.");
        }
        this.lifetime = lifetime;
    }

    Instant deadline(Instant decisionTime) {
        return decisionTime.plus(lifetime);
    }
}
