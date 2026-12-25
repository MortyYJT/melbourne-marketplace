package com.melbournemarketplace.app;

import com.melbournemarketplace.common.Ids;
import com.melbournemarketplace.common.RiskEvents;
import com.melbournemarketplace.listing.DraftListings;
import com.melbournemarketplace.user.CancellationRisk;
import com.melbournemarketplace.user.UserAccounts;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RiskPeriods {
    private final UserAccounts users;
    private final CancellationRisk risk;
    private final RiskEvents events;
    private final DraftListings clock;
    private final long windowUs;

    RiskPeriods(UserAccounts users, CancellationRisk risk, RiskEvents events, DraftListings clock,
                @Value("${marketplace.risk.cancellation-window:720h}") Duration window) {
        // PostgreSQL interval multiplication uses a double. V9 enforces the same exact integer limit.
        if (!window.isPositive() || window.getNano() % 1_000 != 0
                || window.compareTo(Duration.of(1L << 53, ChronoUnit.MICROS)) > 0) {
            throw new IllegalArgumentException("Use a positive cancellation window of at most 2^53 whole microseconds.");
        }
        this.windowUs = window.toNanos() / 1_000;
        this.users = users;
        this.risk = risk;
        this.events = events;
        this.clock = clock;
    }

    @Transactional
    public boolean reconcile(UUID owner, String trace) {
        if (users.lock(owner).isEmpty()) return false;
        var period = lockCurrent(owner);
        return period != null && closeIfDue(owner, period, clock.decisionTime(), trace);
    }

    // The cancellation path already holds the participant locks in UUID order.
    UUID lockCurrent(UUID owner) {
        return risk.lockPeriod(owner).orElse(null);
    }

    void recordLocked(UUID actor, UUID trade, String role, UUID current, Instant now, String trace) {
        boolean stillActive = current != null && !closeIfDue(actor, current, now, trace);
        risk.recordCancellation(trade, actor, role, now, windowUs);
        if (stillActive) return;
        var count = risk.countAt(actor, now);
        if (!count.active()) return;
        var period = Ids.newId();
        risk.start(period, actor, now, count.total(), CancellationRisk.THRESHOLD);
        events.change(Ids.newId(), actor, period, 2 * risk.periodCount(actor) - 1,
                "RiskFlagStarted", "START", trace, now, now);
    }

    private boolean closeIfDue(UUID actor, UUID period, Instant now, String trace) {
        // Include expired history. The sixth latest exit leaves at most five live events,
        // even when a newer cancellation had a shorter window or several exit together.
        var exit = risk.sixthLatestExpiry(actor, now);
        if (exit == null) throw new DataRetrievalFailureException("Missing cancellation history.");
        if (now.isBefore(exit)) return false;
        if (risk.close(period, exit) != 1) throw new DataRetrievalFailureException("Inconsistent risk period.");
        events.change(Ids.newId(), actor, period, 2 * risk.periodCount(actor),
                "RiskFlagEnded", "END", trace, exit, now);
        return true;
    }
}
