package com.melbournemarketplace.app;

import java.util.EnumMap;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Signal and scan count jobs. Email review counts delivery keys. */
@Component
final class ReminderSkipCounts {
    enum Path { SIGNAL, SCAN, EMAIL }
    enum Reason { MISSING_SUBJECT, ELAPSED, REPLACED_TRADE, STATE, GENERATION, DEADLINE, VERSION, RECIPIENT }

    private final long[][] totals = new long[Path.values().length][Reason.values().length];

    synchronized void increment(Path path, Reason reason) {
        totals[path.ordinal()][reason.ordinal()]++;
    }

    synchronized Map<Path, Map<Reason, Long>> snapshot() {
        var result = new EnumMap<Path, Map<Reason, Long>>(Path.class);
        for (var path : Path.values()) {
            var row = new EnumMap<Reason, Long>(Reason.class);
            for (var reason : Reason.values()) row.put(reason, totals[path.ordinal()][reason.ordinal()]);
            result.put(path, Map.copyOf(row));
        }
        return Map.copyOf(result);
    }

    static void afterCommit(ReminderSkipCounts counts, Path path, Reason reason) {
        try {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        counts.increment(path, reason);
                    } catch (RuntimeException ignored) {
                        // A failed observation cannot change a committed result or suppress later callbacks.
                    }
                }
            });
        } catch (IllegalStateException ignored) {
            // Without synchronization there is no commit proof. Never count optimistically.
        }
    }
}
