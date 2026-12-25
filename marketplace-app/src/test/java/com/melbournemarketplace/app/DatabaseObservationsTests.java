package com.melbournemarketplace.app;

import static com.melbournemarketplace.app.DatabaseObservations.State.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import java.sql.SQLException;
import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class DatabaseObservationsTests extends AppInfrastructure {
    @Autowired DatabaseObservations observations;
    @Autowired HikariDataSource source;
    @Autowired TransactionTemplate transactions;

    @Test
    void samplesLocalDemandBeforeBorrowingAndReturnsTheConnection() throws Exception {
        var pool = source.getHikariPoolMXBean();
        try (var held = source.getConnection()) {
            var sample = observations.sample();
            assertThat(sample.pool().maximum()).isEqualTo(source.getMaximumPoolSize());
            assertThat(sample.pool().active()).isOne();
            assertThat(sample.pool().idle()).isPositive();
            assertThat(sample.pool().total()).isEqualTo(pool.getTotalConnections());
            assertThat(sample.pool().awaiting()).isZero();
            assertThat(sample.pool().sampledAt()).isNotNull();
            assertThat(sample.database().state()).isEqualTo(NO_WAIT);
            assertThat(sample.database().sampledAt()).isNotNull();
            assertThat(sample.database().longestMicros()).isZero();
            assertThat(pool.getActiveConnections()).isOne();
        }
    }

    @Test
    void seesTransactionIdContentionAndItsRelease() throws Exception {
        String lock = "SELECT id FROM suburbs ORDER BY id LIMIT 1 FOR UPDATE";
        try (var holder = source.getConnection(); var waiter = source.getConnection();
                var first = holder.createStatement(); var second = waiter.createStatement();
                var worker = Executors.newSingleThreadExecutor()) {
            holder.setAutoCommit(false);
            second.setQueryTimeout(8);
            try {
                try (var row = first.executeQuery(lock)) {
                    assertThat(row.next()).isTrue();
                }
                var blocked = worker.submit(() -> second.execute(lock));
                var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                var wait = observations.sample().database();
                while (wait.state() != WAITING && System.nanoTime() < deadline) {
                    Thread.sleep(20);
                    wait = observations.sample().database();
                }
                assertThat(wait.state()).isEqualTo(WAITING);
                assertThat(wait.longestMicros()).isNotNegative();
                holder.rollback();
                assertThat(blocked.get(2, TimeUnit.SECONDS)).isTrue();
                assertThat(observations.sample().database().state()).isEqualTo(NO_WAIT);
            } finally {
                holder.rollback();
            }
        }
    }

    @Test
    void neverBorrowsInsideBusinessWorkOrAheadOfQueuedBorrowers() throws Exception {
        var hikari = mock(HikariDataSource.class);
        var pool = mock(HikariPoolMXBean.class);
        when(hikari.getHikariPoolMXBean()).thenReturn(pool);
        when(hikari.getMaximumPoolSize()).thenReturn(2);
        when(pool.getIdleConnections()).thenReturn(1);
        var sampler = new DatabaseObservations(hikari);
        transactions.executeWithoutResult(status -> {
            assertThat(sampler.sample().database().state()).isEqualTo(IN_TRANSACTION);
            assertThat(status.isRollbackOnly()).isFalse();
        });
        var prior = RequestContextHolder.getRequestAttributes();
        try {
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
            assertThat(sampler.sample().database().state()).isEqualTo(IN_REQUEST);
        } finally {
            RequestContextHolder.setRequestAttributes(prior);
        }
        when(pool.getThreadsAwaitingConnection()).thenReturn(1);
        assertThat(sampler.sample().database().state()).isEqualTo(POOL_BUSY);
        when(pool.getThreadsAwaitingConnection()).thenReturn(0);
        when(pool.getIdleConnections()).thenReturn(0);
        assertThat(sampler.sample().database().longestMicros()).isNull();
        verify(hikari, never()).getConnection();
    }

    @Test
    void gapsAndClockReversalsCannotProduceHealthyOrNegativeAges() {
        var now = Instant.parse("2026-01-01T00:00:05.000001Z");
        var oldest = now.minusNanos(1_234_000);
        var wait = DatabaseObservations.measure(now, oldest, 2, 2);
        assertThat(wait.state()).isEqualTo(WAITING);
        assertThat(wait.longestMicros()).isEqualTo(1234);
        for (var missing : java.util.List.of(
                DatabaseObservations.measure(now, null, 1, 0),
                DatabaseObservations.measure(now, oldest, 2, 1),
                DatabaseObservations.measure(now, now.plusNanos(1000), 1, 1))) {
            assertThat(missing.state()).isEqualTo(UNKNOWN_START);
            assertThat(missing.longestMicros()).isNull();
        }
    }

    @Test
    void driverAndGaugeFailuresDoNotExposeDetailsOrLeaveTheSamplerBusy() throws Exception {
        var hikari = mock(HikariDataSource.class);
        var pool = mock(HikariPoolMXBean.class);
        when(hikari.getHikariPoolMXBean()).thenThrow(new IllegalStateException("private")).thenReturn(pool);
        when(hikari.getMaximumPoolSize()).thenReturn(2);
        when(pool.getIdleConnections()).thenReturn(1);
        when(hikari.getConnection()).thenThrow(new SQLException("private"));
        var sampler = new DatabaseObservations(hikari);
        assertThat(sampler.sample().pool()).isNull();
        for (int attempt = 0; attempt < 2; attempt++) {
            var sample = sampler.sample();
            assertThat(sample.pool()).isNotNull();
            assertThat(sample.database().state()).isEqualTo(UNAVAILABLE);
            assertThat(sample.database().longestMicros()).isNull();
            assertThat(sample.toString()).doesNotContain("private");
        }
        verify(hikari, times(2)).getConnection();
    }
}
