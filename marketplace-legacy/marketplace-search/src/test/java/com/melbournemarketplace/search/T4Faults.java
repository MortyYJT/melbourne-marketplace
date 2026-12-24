package com.melbournemarketplace.search;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

import org.apache.http.HttpHost;
import org.elasticsearch.client.RestClient;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Drives the M4-04 runtime, fault proxy and reconciler; no second ingestion protocol. */
class T4Faults {
    private final T4Experiment h;
    private CdcDocument historical;

    T4Faults(T4Experiment h) {
        this.h = h;
    }

    void run() throws Exception {
        killAndBacklog();
        replayAndArchive();
        partial(429);
        partial(503);
        rebuild();
    }

    Map<String, Object> clean() throws Exception {
        h.sync();
        var report = h.runtime.operations().reconcile();
        var result =
                Map.<String, Object>of(
                        "missing",
                        report.missing().size(),
                        "extra",
                        report.extra().size(),
                        "changed",
                        report.changed().size());
        assertThat(report.clean()).as(result.toString()).isTrue();
        return result;
    }

    long revision(int id) {
        return T4Experiment.admin.queryForObject(
                "SELECT read_version FROM listings WHERE id=?::uuid",
                Long.class,
                T4Experiment.id(id));
    }

    void update(int first, int last) {
        T4Experiment.admin.update(
                "UPDATE listings SET price_cents=price_cents+1,content_version=content_version+1"
                        + " WHERE id BETWEEN ?::uuid AND ?::uuid",
                T4Experiment.id(first),
                T4Experiment.id(last));
    }

    void killAndBacklog() throws Exception {
        h.stage("fault-kill-backlog");
        clean();
        historical =
                h.mapper.map(
                        h.json.readTree(
                                T4Experiment.admin.queryForObject(
                                        "SELECT row_to_json(l)::text FROM listings l WHERE"
                                                + " id=?::uuid",
                                        String.class,
                                        T4Experiment.id(2))));
        var stopped = h.runtime;
        h.runtime.close();
        h.runtime = null;
        byte[] offset = Files.readAllBytes(h.current.directory().resolve("offsets.dat"));
        var before = h.wal();
        long expected = revision(2) + 1;
        try (var proxy =
                new CdcFaultProxy("http://" + T4Experiment.ES.getHttpHostAddress(), h.json)) {
            proxy.mode.set(CdcFaultProxy.Mode.HOLD_AFTER_WRITE);
            proxy.holdId = T4Experiment.id(2);
            proxy.holdVersion = expected;
            var process =
                    new ProcessBuilder(
                            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                            "-Xmx128m",
                            "-cp",
                            System.getProperty("java.class.path"),
                            CdcCrashWorker.class.getName(),
                            h.current.generation(),
                            h.current.host(),
                            Integer.toString(h.current.port()),
                            h.state.toString(),
                            proxy.uri());
            process.environment().put("CDC_TEST_PASSWORD", h.current.password());
            process.redirectErrorStream(true)
                    .redirectOutput(Path.of("target/t4-crash-worker.log").toFile());
            var child = process.start();
            try {
                update(2, 2);
                assertThat(proxy.written.await(30, TimeUnit.SECONDS)).isTrue();
                assertThat(
                                h.es.get(
                                                g ->
                                                        g.index(h.current.index())
                                                                .id(T4Experiment.id(2)),
                                                Map.class)
                                        .version())
                        .isEqualTo(expected);
                child.destroyForcibly();
                assertThat(child.waitFor(10, TimeUnit.SECONDS)).isTrue();
                proxy.release.countDown();
                assertThat(Files.readAllBytes(h.current.directory().resolve("offsets.dat")))
                        .isEqualTo(offset);
            } finally {
                if (child.isAlive()) child.destroyForcibly().waitFor();
            }
        }
        update(10, 1009);
        var history = new ArrayList<Object>();
        for (int i = 0; i < 5; i++) {
            history.add(Map.of("at", Instant.now().toString(), "wal", h.wal()));
            Thread.sleep(1000);
        }
        var backlog = stopped.operations().reconcile();
        assertThat(backlog.changed()).hasSize(1000);
        long resume = System.nanoTime();
        h.runtime = h.follower(h.current, h.rest);
        h.runtime.start();
        var zero = clean();
        h.write(
                "fault-kill-backlog.json",
                Map.of(
                        "before",
                        before,
                        "pausedSamples",
                        history,
                        "backlogChangedIds",
                        backlog.changed().size(),
                        "durableOffsetUnchangedOnKill",
                        true,
                        "recoveryMillis",
                        (System.nanoTime() - resume) / 1e6,
                        "replayedSuperseded",
                        h.runtime.progress.superseded.get(),
                        "after",
                        h.wal(),
                        "reconciliation",
                        zero));
        assertThat(h.runtime.progress.superseded.get()).isPositive();
    }

    void replayAndArchive() throws Exception {
        h.stage("fault-replay-archive");
        var source =
                T4Experiment.admin.queryForObject(
                        "SELECT row_to_json(l)::text FROM listings l WHERE id=?::uuid",
                        String.class,
                        T4Experiment.id(2));
        var doc = h.mapper.map(h.json.readTree(source));
        long before = h.runtime.progress.superseded.get();
        long begin = System.nanoTime();
        new CdcBulkWriter(h.rest, h.json, h.current.index(), h.runtime.progress)
                .write(List.of(doc, historical));
        var zero = clean();
        h.write(
                "fault-duplicate-out-of-order.json",
                Map.of(
                        "superseded",
                        h.runtime.progress.superseded.get() - before,
                        "recoveryMillis",
                        (System.nanoTime() - begin) / 1e6,
                        "reconciliation",
                        zero));
        source =
                T4Experiment.admin.queryForObject(
                        "SELECT row_to_json(l)::text FROM listings l WHERE id=?::uuid",
                        String.class,
                        T4Experiment.id(7));
        var beforeArchive = h.mapper.map(h.json.readTree(source));
        begin = System.nanoTime();
        T4Experiment.admin.update(
                "UPDATE listings SET archived=true WHERE id=?::uuid", T4Experiment.id(7));
        clean();
        new CdcBulkWriter(h.rest, h.json, h.current.index(), h.runtime.progress)
                .write(List.of(beforeArchive));
        zero = clean();
        var stored = h.es.get(g -> g.index(h.current.index()).id(T4Experiment.id(7)), Map.class);
        assertThat(stored.source())
                .containsEntry("visible", false)
                .containsEntry("deleted", true)
                .hasSize(4);
        h.write(
                "fault-archive.json",
                Map.of(
                        "version",
                        stored.version(),
                        "lateOlderVersion",
                        beforeArchive.version(),
                        "recoveryMillis",
                        (System.nanoTime() - begin) / 1e6,
                        "reconciliation",
                        zero));
    }

    void partial(int status) throws Exception {
        h.stage("fault-partial-" + status);
        h.runtime.close();
        h.runtime = null;
        try (var proxy =
                        new CdcFaultProxy(
                                "http://" + T4Experiment.ES.getHttpHostAddress(), h.json);
                var client = RestClient.builder(HttpHost.create(proxy.uri())).build()) {
            h.runtime = h.follower(h.current, client);
            h.runtime.start();
            clean();
            proxy.mode.set(CdcFaultProxy.Mode.PARTIAL);
            proxy.retryStatus.set(status);
            byte[] before = Files.readAllBytes(h.current.directory().resolve("offsets.dat"));
            long retries = h.runtime.progress.retries.get();
            update(status == 429 ? 100 : 200, status == 429 ? 149 : 249);
            await().atMost(Duration.ofSeconds(20))
                    .until(() -> h.runtime.progress.retries.get() >= retries + 2);
            Thread.sleep(500);
            assertThat(Files.readAllBytes(h.current.directory().resolve("offsets.dat")))
                    .isEqualTo(before);
            assertThat(proxy.counts.stream().mapToInt(Integer::intValue).max().orElse(0))
                    .isGreaterThan(1);
            var held = h.runtime.operations().reconcile();
            assertThat(held.changed()).isNotEmpty();
            long release = System.nanoTime();
            proxy.mode.set(CdcFaultProxy.Mode.NORMAL);
            var zero = clean();
            h.write(
                    "fault-partial-" + status + ".json",
                    Map.of(
                            "injectedStatus",
                            status,
                            "retries",
                            h.runtime.progress.retries.get() - retries,
                            "undurableIdsBeforeRelease",
                            held.changed().size(),
                            "bulkDocumentCounts",
                            List.copyOf(proxy.counts),
                            "offsetUnchangedWhileHeld",
                            true,
                            "recoveryMillis",
                            (System.nanoTime() - release) / 1e6,
                            "reconciliation",
                            zero));
            h.runtime.close();
            h.runtime = null;
        }
        h.runtime = h.follower(h.current, h.rest);
        h.runtime.start();
        clean();
    }

    void rebuild() throws Exception {
        h.stage("fault-concurrent-rebuild");
        var old = h.current;
        var oldRuntime = h.runtime;
        var candidate = h.generation();
        var next = h.follower(candidate, h.rest);
        boolean oldClosed = false;
        var running = new AtomicBoolean(true);
        // WAL insert position read just before each committed write: a lower bound of its commit.
        var writeLsns = Collections.synchronizedList(new ArrayList<Long>());
        var writerNanos = new AtomicLong();
        long start = System.nanoTime();
        try (var pool = Executors.newSingleThreadExecutor()) {
            var writer =
                    pool.submit(
                            () -> {
                                long began = System.nanoTime();
                                try (var connection =
                                                T4Experiment.admin.getDataSource().getConnection();
                                        var position =
                                                connection.prepareStatement(
                                                        "SELECT pg_wal_lsn_diff("
                                                                + "pg_current_wal_insert_lsn(),"
                                                                + "'0/0')::bigint");
                                        var update =
                                                connection.prepareStatement(
                                                        "UPDATE listings SET"
                                                                + " price_cents=price_cents+1,"
                                                                + " content_version="
                                                                + "content_version+1"
                                                                + " WHERE id=?::uuid")) {
                                    while (running.get()) {
                                        long lsn;
                                        try (var row = position.executeQuery()) {
                                            row.next();
                                            lsn = row.getLong(1);
                                        }
                                        update.setString(
                                                1, T4Experiment.id(writeLsns.size() % 100 + 1));
                                        update.executeUpdate();
                                        writeLsns.add(lsn);
                                        Thread.sleep(50);
                                    }
                                }
                                writerNanos.set(System.nanoTime() - began);
                                return null;
                            });
            try {
                next.start();
                Duration held;
                try (var connection = T4Experiment.admin.getDataSource().getConnection()) {
                    held = next.operations().promote(connection, Duration.ofMinutes(3));
                }
                running.set(false);
                writer.get(10, TimeUnit.SECONDS);
                h.current = candidate;
                h.runtime = next;
                var zero = clean();
                var audit =
                        h.json.readTree(
                                Files.readString(
                                        candidate.directory().resolve("reconciliation.json")));
                long snapshotLsn = audit.path("snapshotSourceLsn").asLong();
                long afterSnapshot = writeLsns.stream().filter(lsn -> lsn > snapshotLsn).count();
                assertThat(afterSnapshot)
                        .as("writes committed after the candidate snapshot")
                        .isPositive();
                assertThat(h.indices.exists(old.index())).isTrue();
                assertThat(
                                h.indices.admin()
                                        .getAlias(a -> a.name(SearchIndex.ALIAS))
                                        .result()
                                        .keySet())
                        .containsExactly(candidate.index());
                h.write(
                        "fault-rebuild.json",
                        Map.of(
                                "rows",
                                10000,
                                "committedWrites",
                                writeLsns.size(),
                                "writesAfterSnapshotLsn",
                                afterSnapshot,
                                "writerSeconds",
                                writerNanos.get() / 1e9,
                                "writesPerSecond",
                                writeLsns.size() / (writerNanos.get() / 1e9),
                                "rebuildMillis",
                                (System.nanoTime() - start) / 1e6,
                                "shareLockMillis",
                                held.toMillis(),
                                "oldIndexRetainedBeforeRetirement",
                                true,
                                "audit",
                                audit,
                                "reconciliation",
                                zero));
                oldRuntime.close();
                oldClosed = true;
                try (var retire = h.follower(old, h.rest)) {
                    retire.retire();
                }
            } catch (Exception | AssertionError failure) {
                if (!oldClosed) oldRuntime.close();
                h.runtime = null;
                next.close();
                throw failure;
            } finally {
                running.set(false);
            }
        }
    }
}
