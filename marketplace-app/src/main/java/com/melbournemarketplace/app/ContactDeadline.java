package com.melbournemarketplace.app;

import java.time.Duration;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Compute once from the database completion instant and store alongside completed_at. */
@Component
public final class ContactDeadline {
    private final Duration window;

    ContactDeadline(@Value("${marketplace.trades.contact-window:7d}") Duration window) {
        if (!window.isPositive() || window.getNano() % 1000 != 0) {
            throw new IllegalArgumentException("Use a positive contact window in whole microseconds.");
        }
        this.window = window;
    }

    public Instant atCompletion(Instant completedAt) {
        return completedAt.plus(window);
    }
}
