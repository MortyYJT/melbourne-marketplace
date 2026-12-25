package com.melbournemarketplace.app;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.context.request.RequestContextHolder;

/** One shared database snapshot. Never sum these gauges across replicas. */
@Component
final class OutboxObservations {
    enum State { AVAILABLE, IN_TRANSACTION, IN_REQUEST, POOL_BUSY, SAMPLING, UNAVAILABLE }
    record Sample(State state, Backlog backlog) {}

    // Pending partitions into ready, deferred and future. Future sends also count in their lease class.
    record Backlog(Instant sampledAt, long pending, Long oldestPendingMicros,
                   long ready, long deferred, long futurePending,
                   long activeLeases, long expiredLeases, long futureSending,
                   long overdue, Long oldestOverdueMicros, long failed, Long oldestFailedMicros) {}

    static final String SQL = """
            WITH moment AS MATERIALIZED (SELECT clock_timestamp() AS sampled_at), work AS (
                SELECT status, occurred_at, lease_until, sampled_at,
                       deliver_at IS NOT NULL AND deliver_at > sampled_at AS future,
                       next_attempt_at IS NOT NULL AND next_attempt_at > sampled_at AS delayed,
                       greatest(occurred_at, deliver_at) AS due_at
                FROM outbox CROSS JOIN moment WHERE status <> 'SENT'
            )
            SELECT (SELECT sampled_at FROM moment) AS sampled_at,
                   count(*) FILTER (WHERE status='PENDING') AS pending,
                   min(occurred_at) FILTER (WHERE status='PENDING') AS oldest_pending,
                   count(*) FILTER (WHERE status='PENDING' AND NOT future AND NOT delayed) AS ready,
                   count(*) FILTER (WHERE status='PENDING' AND NOT future AND delayed) AS deferred,
                   count(*) FILTER (WHERE status='PENDING' AND future) AS future_pending,
                   count(*) FILTER (WHERE status='SENDING' AND lease_until > sampled_at) AS active_leases,
                   count(*) FILTER (WHERE status='SENDING' AND lease_until <= sampled_at) AS expired_leases,
                   count(*) FILTER (WHERE status='SENDING' AND future) AS future_sending,
                   count(*) FILTER (WHERE status IN ('PENDING','SENDING') AND due_at <= sampled_at) AS overdue,
                   min(due_at) FILTER (WHERE status IN ('PENDING','SENDING') AND due_at <= sampled_at) AS oldest_overdue,
                   count(*) FILTER (WHERE status='FAILED') AS failed,
                   min(occurred_at) FILTER (WHERE status='FAILED') AS oldest_failed
            FROM work
            """;

    private final HikariDataSource source;
    private final AtomicBoolean sampling = new AtomicBoolean();

    OutboxObservations(HikariDataSource source) {
        this.source = source;
    }

    Sample sample() {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isSynchronizationActive()
                || TransactionSynchronizationManager.hasResource(source)) {
            return new Sample(State.IN_TRANSACTION, null);
        }
        if (RequestContextHolder.getRequestAttributes() != null) {
            return new Sample(State.IN_REQUEST, null);
        }
        if (!sampling.compareAndSet(false, true)) {
            return new Sample(State.SAMPLING, null);
        }
        try {
            var pool = source.getHikariPoolMXBean();
            if (pool == null) {
                return new Sample(State.UNAVAILABLE, null);
            }
            if (pool.getIdleConnections() == 0 || pool.getActiveConnections() >= source.getMaximumPoolSize()
                    || pool.getThreadsAwaitingConnection() > 0) {
                return new Sample(State.POOL_BUSY, null);
            }
            try (var connection = source.getConnection(); var statement = connection.createStatement()) {
                statement.setQueryTimeout(1);
                try (var row = statement.executeQuery(SQL)) {
                    row.next();
                    return new Sample(State.AVAILABLE, read(row));
                }
            }
        } catch (SQLException | RuntimeException unavailable) {
            return new Sample(State.UNAVAILABLE, null);
        } finally {
            sampling.set(false);
        }
    }

    static Backlog read(ResultSet row) throws SQLException {
        var now = row.getTimestamp("sampled_at").toInstant();
        return new Backlog(now, row.getLong("pending"), age(row, "oldest_pending", now),
                row.getLong("ready"), row.getLong("deferred"), row.getLong("future_pending"),
                row.getLong("active_leases"), row.getLong("expired_leases"), row.getLong("future_sending"),
                row.getLong("overdue"), age(row, "oldest_overdue", now),
                row.getLong("failed"), age(row, "oldest_failed", now));
    }

    private static Long age(ResultSet row, String column, Instant now) throws SQLException {
        var start = row.getTimestamp(column);
        return start == null ? null : Math.max(0L, ChronoUnit.MICROS.between(start.toInstant(), now));
    }
}
