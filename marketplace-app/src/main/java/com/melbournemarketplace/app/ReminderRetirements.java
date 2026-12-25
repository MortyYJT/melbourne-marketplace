package com.melbournemarketplace.app;

import java.util.EnumMap;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Jobs retired by business writes, separate from dispatch and email decisions. */
@Component
final class ReminderRetirements {
    enum Cause {
        LISTING_PUBLISHED, LISTING_RENEWED, LISTING_UNPUBLISHED, LISTING_EXPIRED, MANUAL_SALE,
        OFFER_ACCEPTED, RESERVATION_CONFIRMED, BUYER_DECLINED, BUYER_CANCELLED, SELLER_CANCELLED,
        RESERVATION_EXPIRED, COMPLETION_REPORTED, TRADE_COMPLETED, COMPLETION_TIMEOUT
    }

    private final long[] totals = new long[Cause.values().length];

    synchronized Map<Cause, Long> snapshot() {
        var result = new EnumMap<Cause, Long>(Cause.class);
        for (var cause : Cause.values()) result.put(cause, totals[cause.ordinal()]);
        return Map.copyOf(result);
    }

    synchronized void add(Cause cause, int rows) {
        totals[cause.ordinal()] += rows;
    }

    void afterCommit(Cause cause, int rows) {
        if (rows <= 0) return;
        try {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        add(cause, rows);
                    } catch (RuntimeException ignored) {
                        // Let later callbacks run even when this observation fails.
                    }
                }
            });
        } catch (IllegalStateException ignored) {
            // No transaction synchronization means no proof of commit.
        }
    }
}
