package com.melbournemarketplace.app;

import com.melbournemarketplace.app.ListingInvalidation.Result;
import org.springframework.stereotype.Component;

/** Counts physical attempts in this process. Only Inbox can establish a durable effect. */
@Component
final class ListingInvalidationCounts {
    record Outcomes(long applied, long duplicate, long rejected, long deferred) {}
    record Snapshot(Outcomes first, Outcomes reconsumed, Outcomes scan, long rejectedBatches, long pageDeferrals) {}

    private static final class Tally {
        private long applied;
        private long duplicate;
        private long rejected;
        private long deferred;

        void add(Result result) {
            switch (result) {
                case APPLIED -> applied++;
                case DUPLICATE -> duplicate++;
                case INVALID -> rejected++;
                case UNAVAILABLE -> deferred++;
            }
        }

        Outcomes snapshot() {
            return new Outcomes(applied, duplicate, rejected, deferred);
        }
    }

    private final Tally first = new Tally();
    private final Tally reconsumed = new Tally();
    private final Tally scan = new Tally();
    private long rejectedBatches;
    private long pageDeferrals;

    synchronized void delivery(boolean retry, Result result) {
        (retry ? reconsumed : first).add(result);
    }

    synchronized void rejectedBatch() {
        rejectedBatches++;
    }

    synchronized void scan(Result result) {
        scan.add(result);
    }

    synchronized void pageDeferred() {
        pageDeferrals++;
    }

    synchronized Snapshot snapshot() {
        return new Snapshot(first.snapshot(), reconsumed.snapshot(), scan.snapshot(), rejectedBatches, pageDeferrals);
    }

    static void observe(Runnable update) {
        try {
            update.run();
        } catch (RuntimeException ignored) {
            // Diagnostics must never affect acknowledgement, cursor movement or backoff.
        }
    }
}
