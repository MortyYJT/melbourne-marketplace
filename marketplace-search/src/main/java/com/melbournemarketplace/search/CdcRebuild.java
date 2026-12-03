package com.melbournemarketplace.search;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.*;

import com.fasterxml.jackson.databind.*;

import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.function.BooleanSupplier;

class CdcRebuild {
    record Report(Set<String> missing, Set<String> extra, Set<String> changed) {
        boolean clean() {
            return missing.isEmpty() && extra.isEmpty() && changed.isEmpty();
        }
    }

    private final CdcSettings settings;
    private final JdbcTemplate reader;
    private final ElasticsearchClient es;
    private final SearchIndex indices;
    private final CdcSnapshotMapper mapper;
    private final ObjectMapper json;
    private final CdcEngine engine;
    private final CdcProgress progress;

    CdcRebuild(
            CdcSettings settings,
            JdbcTemplate reader,
            ElasticsearchClient es,
            SearchIndex indices,
            CdcSnapshotMapper mapper,
            ObjectMapper json,
            CdcEngine engine,
            CdcProgress progress) {
        this.settings = settings;
        this.reader = reader;
        this.es = es;
        this.indices = indices;
        this.mapper = mapper;
        this.json = json;
        this.engine = engine;
        this.progress = progress;
    }

    void awaitSnapshot(Duration timeout) throws InterruptedException {
        await(timeout, () -> progress.snapshotComplete);
    }

    long barrier(Duration timeout) throws InterruptedException {
        long target = checkpointBarrier(timeout);
        long checkpoint = progress.checkpoint.lsn();
        await(
                timeout,
                () ->
                        Boolean.TRUE.equals(
                                reader.queryForObject(
                                        "SELECT pg_wal_lsn_diff(confirmed_flush_lsn,'0/0') >= ?"
                                            + " FROM pg_replication_slots WHERE slot_name=?",
                                        Boolean.class,
                                        checkpoint,
                                        settings.slot())));
        return target;
    }

    private long checkpointBarrier(Duration timeout) throws InterruptedException {
        long target =
                reader.queryForObject(
                        "SELECT pg_wal_lsn_diff(pg_current_wal_lsn(),'0/0')", Long.class);
        String marker = UUID.randomUUID().toString();
        reader.update(
                "UPDATE public.search_cdc_heartbeat SET marker=?,touched_at=clock_timestamp() WHERE"
                    + " id=1",
                marker);
        await(
                timeout,
                () ->
                        progress.checkpoint.marker().equals(marker)
                                && progress.checkpoint.lsn() >= target);
        return target;
    }

    Duration promote(Connection admin, Duration timeout) throws Exception {
        awaitSnapshot(timeout);
        long target = barrier(timeout);
        long flushedCheckpoint = progress.checkpoint.lsn();
        // The expensive refresh happens while Listing is still writable; the one under the lock
        // only covers writes since the barrier.
        indices.admin().refresh(r -> r.index(settings.index()));
        // A separate admin connection pauses Listing writes; the CDC role never receives Listing
        // UPDATE.
        admin.setAutoCommit(false);
        boolean swapSent = false;
        try {
            try (var sql = admin.createStatement()) {
                sql.execute("SET LOCAL lock_timeout='2s'");
                sql.execute("LOCK TABLE public.listings IN SHARE MODE");
            }
            long acquiredAt = System.nanoTime();
            // Sink ACK plus reconciliation is sufficient here; unflushed offsets replay safely.
            checkpointBarrier(Duration.ofSeconds(2));
            // Every ES call in the pause is short-bounded; a timeout aborts promote, releasing the lock.
            indices.paused().refresh(r -> r.index(settings.index()));
            var report = reconcile(admin);
            if (!report.clean())
                throw new IllegalStateException("CDC reconciliation failed: " + report);
            var audit =
                    json.createObjectNode()
                            .put("index", settings.index())
                            .put("slot", settings.slot())
                            .put("catchupTargetLsn", target)
                            .put("flushedCheckpointLsn", flushedCheckpoint)
                            .put("checkpointLsn", progress.checkpoint.lsn())
                            .put("reconciledAt", java.time.Instant.now().toString());
            if (progress.snapshotLsn > 0) audit.put("snapshotSourceLsn", progress.snapshotLsn);
            else audit.putNull("snapshotSourceLsn");
            java.nio.file.Files.write(
                    settings.directory().resolve("reconciliation.json"),
                    json.writeValueAsBytes(audit));
            swapSent = true;
            indices.activateDuringPause(settings.index());
            admin.commit();
            return Duration.ofNanos(System.nanoTime() - acquiredAt);
        } catch (Exception failure) {
            admin.rollback();
            if (!swapSent) throw failure;
            // ES may still apply a swap whose response timed out, so the outcome is ambiguous.
            // Either way is consistent (reconcile was clean and the candidate keeps streaming),
            // but the caller must learn which generation the alias actually serves.
            java.util.Set<String> serving;
            try {
                serving = indices.aliasTargets();
            } catch (Exception unreadable) {
                // An ES error response is a RuntimeException; it must not replace the swap failure.
                failure.addSuppressed(unreadable);
                throw failure;
            }
            throw new IllegalStateException(
                    "Promote aborted after the alias swap was sent; observed "
                            + SearchIndex.ALIAS
                            + " -> "
                            + serving
                            + (serving.contains(settings.index())
                                    ? " (swap applied: candidate serves after a clean reconcile)"
                                    : " (swap not observed; a pending update may still apply)"),
                    failure);
        }
    }

    Report reconcile() throws Exception {
        try (var connection = reader.getDataSource().getConnection()) {
            connection.setReadOnly(true);
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            connection.setAutoCommit(false);
            var report = reconcile(connection);
            connection.commit();
            return report;
        }
    }

    private Report reconcile(Connection db) throws SQLException, IOException {
        Set<String> missing = new HashSet<>(), extra = new HashSet<>(), changed = new HashSet<>();
        try (var statement = db.createStatement()) {
            statement.setFetchSize(100);
            try (var rows = statement.executeQuery("SELECT id FROM public.listings")) {
                while (rows.next()) missing.add(rows.getString(1));
            }
        }
        String pit =
                es.openPointInTime(p -> p.index(settings.index()).keepAlive(k -> k.time("60s")))
                        .id();
        List<FieldValue> after = List.of();
        try {
            while (true) {
                String currentPit = pit;
                var currentAfter = after;
                var response =
                        es.search(
                                s -> {
                                    s.pit(p -> p.id(currentPit).keepAlive(k -> k.time("60s")))
                                            .size(100)
                                            .sort(
                                                    o ->
                                                            o.field(
                                                                    f ->
                                                                            f.field("id")
                                                                                    .order(
                                                                                            SortOrder
                                                                                                    .Asc)))
                                            .version(true);
                                    if (!currentAfter.isEmpty()) s.searchAfter(currentAfter);
                                    return s;
                                },
                                Map.class);
                if (response.pitId() != null) pit = response.pitId();
                var hits = response.hits().hits();
                if (hits.isEmpty()) break;
                var ids =
                        hits.stream()
                                .map(h -> h.id())
                                .filter(missing::contains)
                                .toArray(String[]::new);
                Map<String, CdcDocument> expected = new HashMap<>();
                if (ids.length > 0) {
                    try (var select =
                            db.prepareStatement(
                                    "SELECT row_to_json(l) FROM public.listings l WHERE"
                                            + " id=ANY(?)")) {
                        var array = db.createArrayOf("uuid", ids);
                        try {
                            select.setArray(1, array);
                            try (var rows = select.executeQuery()) {
                                while (rows.next()) {
                                    var doc = mapper.map(json.readTree(rows.getString(1)));
                                    expected.put(doc.id(), doc);
                                }
                            }
                        } finally {
                            array.free();
                        }
                    }
                }
                for (var hit : hits) {
                    var doc = expected.get(hit.id());
                    if (doc == null) {
                        extra.add(hit.id());
                        continue;
                    }
                    missing.remove(hit.id());
                    JsonNode actual = json.readTree(json.writeValueAsBytes(hit.source()));
                    JsonNode wanted = json.readTree(json.writeValueAsBytes(doc.body()));
                    if (hit.version() != doc.version() || !actual.equals(wanted))
                        changed.add(hit.id());
                }
                after = hits.getLast().sort();
            }
        } finally {
            String toClose = pit;
            es.closePointInTime(p -> p.id(toClose));
        }
        return new Report(Set.copyOf(missing), Set.copyOf(extra), Set.copyOf(changed));
    }

    private void await(Duration timeout, BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            engine.check();
            if (System.nanoTime() >= end) throw new IllegalStateException("CDC catch-up timed out");
            Thread.sleep(100);
        }
        engine.check();
    }
}
