package com.melbournemarketplace.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.EventEnvelope;
import com.melbournemarketplace.common.Inbox;
import com.melbournemarketplace.common.ListingCacheGaps;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
final class ListingInvalidation {
    enum Result { APPLIED, DUPLICATE, INVALID, UNAVAILABLE }

    private final ListingCacheGaps gaps;
    private final ObjectMapper json;
    private final ListingCache cache;
    private final TransactionTemplate transaction;
    private final Inbox inbox;

    ListingInvalidation(ListingCacheGaps gaps, ObjectMapper json, ListingCache cache,
                        TransactionTemplate transaction, Inbox inbox) {
        this.gaps = gaps;
        this.json = json;
        this.cache = cache;
        this.transaction = transaction;
        this.inbox = inbox;
    }

    // The event ID is only a hint. Always take the target from the committed Outbox row.
    Result apply(UUID event) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Listing invalidation requires a committed event");
        }
        var source = gaps.source(event, ListingCacheGaps.CONSUMER);
        if (source == null) return Result.INVALID;
        if (source.processed()) return Result.DUPLICATE;
        try {
            source.validate(json);
        } catch (EventEnvelope.Invalid invalid) {
            return Result.INVALID;
        }

        var result = cache.invalidate(source.aggregateId(), source.aggregateVersion());
        if (result != ListingCache.Result.ADVANCED && result != ListingCache.Result.UNCHANGED) {
            return Result.UNAVAILABLE;
        }
        // A lost reply or a failed commit leaves the monotonic Redis operation safe to repeat.
        return transaction.execute(status -> {
            inbox.limitLockWait();
            return inbox.record(ListingCacheGaps.CONSUMER, event) == 1 ? Result.APPLIED : Result.DUPLICATE;
        });
    }
}
