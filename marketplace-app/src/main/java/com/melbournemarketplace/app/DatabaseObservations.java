package com.melbournemarketplace.app;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.context.request.RequestContextHolder;

/** On demand only. Pool gauges are local point reads. The database maximum is shared across replicas. */
@Component
final class DatabaseObservations {
    record Pool(Instant sampledAt, int maximum, int total, int active, int idle, int awaiting) {}
    enum State { NO_WAIT, WAITING, UNKNOWN_START, IN_TRANSACTION, IN_REQUEST, POOL_BUSY, SAMPLING, UNAVAILABLE }
    record LockWait(State state, Instant sampledAt, Long longestMicros) {}
    record Sample(Pool pool, LockWait database) {
        static Sample skipped(Pool pool, State reason) {
            return new Sample(pool, new LockWait(reason, null, null));
        }
    }

    private final HikariDataSource source;
    private final AtomicBoolean sampling = new AtomicBoolean();

    DatabaseObservations(HikariDataSource source) {
        this.source = source;
    }

    Sample sample() {
        Pool pool = null;
        try {
            var gauges = source.getHikariPoolMXBean();
            if (gauges == null) {
                return Sample.skipped(null, State.UNAVAILABLE);
            }
            pool = new Pool(Instant.now(), source.getMaximumPoolSize(), gauges.getTotalConnections(),
                    gauges.getActiveConnections(), gauges.getIdleConnections(), gauges.getThreadsAwaitingConnection());
            if (TransactionSynchronizationManager.isActualTransactionActive()
                    || TransactionSynchronizationManager.isSynchronizationActive()
                    || TransactionSynchronizationManager.hasResource(source)) {
                return Sample.skipped(pool, State.IN_TRANSACTION);
            }
            if (RequestContextHolder.getRequestAttributes() != null) {
                return Sample.skipped(pool, State.IN_REQUEST);
            }
            if (pool.idle() == 0 || pool.active() >= pool.maximum() || pool.awaiting() > 0) {
                return Sample.skipped(pool, State.POOL_BUSY);
            }
            if (!sampling.compareAndSet(false, true)) {
                return Sample.skipped(pool, State.SAMPLING);
            }
            try {
                return new Sample(pool, query());
            } finally {
                sampling.set(false);
            }
        } catch (SQLException | RuntimeException unavailable) {
            return Sample.skipped(pool, State.UNAVAILABLE);
        }
    }

    private LockWait query() throws SQLException {
        // Transaction ID locks have no database OID. Scope them by the waiting backend instead.
        String sql = """
                SELECT clock_timestamp() AS sampled_at, min(l.waitstart) AS oldest,
                       count(*) AS waits, count(l.waitstart) AS known_starts
                FROM pg_catalog.pg_locks l
                JOIN pg_catalog.pg_stat_activity a ON a.pid = l.pid
                WHERE NOT l.granted AND a.datid = (
                    SELECT oid FROM pg_catalog.pg_database WHERE datname = current_database()
                )
                """;
        // A borrower can race the gauge check. Acquisition still uses the pool's existing timeout.
        try (var connection = source.getConnection(); var statement = connection.createStatement()) {
            statement.setQueryTimeout(1);
            try (var row = statement.executeQuery(sql)) {
                row.next();
                var oldest = row.getTimestamp("oldest");
                return measure(row.getTimestamp("sampled_at").toInstant(), oldest == null ? null : oldest.toInstant(),
                        row.getLong("waits"), row.getLong("known_starts"));
            }
        }
    }

    static LockWait measure(Instant now, Instant oldest, long waits, long knownStarts) {
        if (waits == 0) {
            return new LockWait(State.NO_WAIT, now, 0L);
        }
        if (knownStarts != waits || oldest.isAfter(now)) {
            return new LockWait(State.UNKNOWN_START, now, null);
        }
        return new LockWait(State.WAITING, now, ChronoUnit.MICROS.between(oldest, now));
    }
}
