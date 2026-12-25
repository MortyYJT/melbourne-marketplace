package com.melbournemarketplace.trade;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.GZIPOutputStream;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * T2 round-2 business ledger. Phases run one after another and each starts with every earlier
 * event SENT and processed, so a phase is scoped by its start time on each database's clock
 * instead of by ID lists (which round 1 used and which do not scale to 100k events). Sampling is
 * count-based; the final reconciliation compares exact event-ID sets.
 */
final class T2Ledger implements AutoCloseable {
    /** Test-only audit objects; they add a trigger write per SENT row and per projection/inbox write. */
    static void install(JdbcTemplate trade, JdbcTemplate listing) {
        // Phase scoping is by time; without these indexes every 1 s sample would scan the whole outbox.
        trade.execute("CREATE INDEX t2r2_outbox_occurred ON outbox(occurred_at)");
        // TradeInvariants queries the outbox per trade by aggregate_id; without this, every check scans
        // the whole table and a 100k-event repetition spends minutes (hours once rows accumulate).
        trade.execute("CREATE INDEX t2r2_outbox_aggregate ON outbox(aggregate_id)");
        listing.execute("CREATE INDEX t2r2_inbox_received ON inbox(received_at)");
        trade.execute("CREATE TABLE t2r2_sent(event_id uuid NOT NULL, sent_at timestamptz NOT NULL DEFAULT clock_timestamp())");
        trade.execute("CREATE FUNCTION t2r2_track_sent() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN"
                + " INSERT INTO t2r2_sent(event_id) VALUES (NEW.event_id); RETURN NEW; END $$");
        trade.execute("CREATE TRIGGER t2r2_sent AFTER UPDATE OF status ON outbox FOR EACH ROW"
                + " WHEN (NEW.status='SENT' AND OLD.status IS DISTINCT FROM 'SENT') EXECUTE FUNCTION t2r2_track_sent()");
        // Every committed projection UPDATE in order (including v -> v) and every inbox INSERT attempt.
        listing.execute("CREATE TABLE t2r2_projection(seq bigserial PRIMARY KEY, listing_id uuid NOT NULL, version bigint NOT NULL)");
        listing.execute("CREATE FUNCTION t2r2_track_projection() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN"
                + " INSERT INTO t2r2_projection(listing_id,version) VALUES (NEW.id,NEW.tradability_version); RETURN NEW; END $$");
        listing.execute("CREATE TRIGGER t2r2_projection AFTER UPDATE ON listings FOR EACH ROW EXECUTE FUNCTION t2r2_track_projection()");
        listing.execute("CREATE TABLE t2r2_deliveries(event_id uuid NOT NULL)");
        listing.execute("CREATE FUNCTION t2r2_track_delivery() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN"
                + " INSERT INTO t2r2_deliveries VALUES (NEW.event_id); RETURN NEW; END $$");
        listing.execute("CREATE TRIGGER t2r2_delivery BEFORE INSERT ON inbox FOR EACH ROW EXECUTE FUNCTION t2r2_track_delivery()");
        // Consumer-side fault switches keyed by listing: hold the consumer transaction open, or fail it.
        listing.execute("CREATE TABLE t2r2_hold(listing_id uuid PRIMARY KEY)");
        listing.execute("CREATE TABLE t2r2_fail(listing_id uuid PRIMARY KEY)");
        listing.execute("CREATE TABLE t2r2_slow(delay_seconds double precision NOT NULL)");
        listing.execute("CREATE FUNCTION t2r2_consumer_fault() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN"
                + " IF EXISTS (SELECT 1 FROM t2r2_fail WHERE listing_id=NEW.id) THEN RAISE EXCEPTION 't2r2 injected consumer failure'; END IF;"
                + " IF EXISTS (SELECT 1 FROM t2r2_hold WHERE listing_id=NEW.id) THEN PERFORM pg_sleep(600); END IF;"
                + " PERFORM pg_sleep(delay_seconds) FROM t2r2_slow;"
                + " RETURN NEW; END $$");
        listing.execute("CREATE TRIGGER t2r2_consumer_fault BEFORE UPDATE ON listings FOR EACH ROW EXECUTE FUNCTION t2r2_consumer_fault()");
    }

    final JdbcTemplate trade, listing;
    final Timestamp tradeStart, listingStart;
    final ScheduledExecutorService sampler = Executors.newSingleThreadScheduledExecutor();
    final List<long[]> backlog = Collections.synchronizedList(new ArrayList<>());
    final long started = System.nanoTime();
    volatile long peakUnsent, peakUnprocessed;
    volatile Throwable failure;

    T2Ledger(JdbcTemplate trade, JdbcTemplate listing, long sampleMillis) {
        this.trade = trade;
        this.listing = listing;
        tradeStart = trade.queryForObject("SELECT clock_timestamp()", Timestamp.class);
        listingStart = listing.queryForObject("SELECT clock_timestamp()", Timestamp.class);
        sampler.scheduleWithFixedDelay(() -> {
            try { sample(); } catch (RuntimeException exception) { failure = exception; }
        }, 0, sampleMillis, TimeUnit.MILLISECONDS);
    }

    long unsent() {
        return trade.queryForObject("SELECT count(*) FROM outbox WHERE status<>'SENT' AND occurred_at>=?", Long.class, tradeStart);
    }

    long projectionEvents() {
        return trade.queryForObject("SELECT count(*) FROM outbox WHERE event_type='ListingTradabilityChanged' AND occurred_at>=?",
                Long.class, tradeStart);
    }

    /** Distinct processed events (inbox rows are unique per event ID) minus the phase's produced projection events. */
    long unprocessed() {
        long processed = listing.queryForObject("SELECT count(*) FROM inbox WHERE received_at>=?", Long.class, listingStart);
        return projectionEvents() - processed;
    }

    void sample() {
        long unsent = unsent(), unprocessed = unprocessed();
        peakUnsent = Math.max(peakUnsent, unsent);
        peakUnprocessed = Math.max(peakUnprocessed, unprocessed);
        backlog.add(new long[] {System.nanoTime() - started, unsent, unprocessed});
    }

    boolean drained() { return unsent() == 0 && unprocessed() == 0; }

    record Event(UUID id, UUID listing, long version, Instant occurred) {}

    List<Event> events() {
        return trade.query("SELECT event_id,aggregate_id,aggregate_version,occurred_at FROM outbox"
                        + " WHERE event_type='ListingTradabilityChanged' AND occurred_at>=?",
                (row, n) -> new Event(row.getObject(1, UUID.class), row.getObject(2, UUID.class), row.getLong(3),
                        row.getTimestamp(4).toInstant()), tradeStart);
    }

    /** First successful consumer commit per event (pg_xact_commit_timestamp of the inbox row). */
    Map<UUID, Instant> committed() {
        var result = new HashMap<UUID, Instant>();
        listing.query("SELECT event_id,pg_xact_commit_timestamp(xmin) FROM inbox WHERE received_at>=?",
                row -> { result.put(row.getObject(1, UUID.class), row.getTimestamp(2).toInstant()); }, listingStart);
        return result;
    }

    /** Exact reconciliation plus throughput, latency, retries and duplicate evidence for the phase. */
    Map<String, Object> reconcile(Path rawLatencies) throws IOException {
        var events = events();
        var commits = committed();
        var produced = new HashSet<UUID>();
        events.forEach(e -> produced.add(e.id()));
        long missing = events.stream().filter(e -> !commits.containsKey(e.id())).count();
        long extra = commits.keySet().stream().filter(id -> !produced.contains(id)).count();
        var latencies = new ArrayList<Long>();
        try (var out = new BufferedWriter(new OutputStreamWriter(new GZIPOutputStream(Files.newOutputStream(rawLatencies)), StandardCharsets.UTF_8))) {
            out.write("eventId,listingId,version,occurredAt,firstConsumerCommit,latencyNanos\n");
            for (var e : events) {
                Instant commit = commits.get(e.id());
                if (commit == null) continue;
                long nanos = Duration.between(e.occurred(), commit).toNanos();
                latencies.add(nanos);
                out.write(e.id() + "," + e.listing() + "," + e.version() + "," + e.occurred() + "," + commit + "," + nanos + "\n");
            }
        }
        // Reordering actually observed: the cancellation snapshot (v3) committed before the reservation (v2).
        var byListing = new HashMap<UUID, Map<Long, Instant>>();
        for (var e : events)
            if (commits.containsKey(e.id())) byListing.computeIfAbsent(e.listing(), l -> new HashMap<>()).put(e.version(), commits.get(e.id()));
        long reordered = byListing.values().stream()
                .filter(v -> v.containsKey(2L) && v.containsKey(3L) && v.get(3L).isBefore(v.get(2L))).count();
        UUID[] listings = byListing.keySet().toArray(UUID[]::new);
        UUID[] ids = produced.toArray(UUID[]::new);
        var result = new LinkedHashMap<String, Object>();
        result.put("outboxEvents", trade.queryForObject("SELECT count(*) FROM outbox WHERE occurred_at>=?", Long.class, tradeStart));
        result.put("projectionEvents", events.size());
        result.put("missing", missing);
        result.put("extra", extra);
        result.put("unsent", unsent());
        result.put("failedRows", trade.queryForObject("SELECT count(*) FROM outbox WHERE status='FAILED' AND occurred_at>=?", Long.class, tradeStart));
        result.put("peakUnsent", peakUnsent);
        result.put("peakUnprocessed", peakUnprocessed);
        // Same listing/version applied twice is a duplicate side effect; a lower version after a higher one is a regression.
        result.put("duplicateEffects", listing.queryForObject("SELECT COALESCE(sum(c-1),0)::bigint FROM (SELECT count(*) c FROM t2r2_projection"
                + " WHERE listing_id = ANY(?) GROUP BY listing_id,version HAVING count(*)>1) x", Long.class, (Object) listings));
        result.put("projectionRegressions", listing.queryForObject("SELECT count(*) FROM (SELECT version < max(version) OVER"
                + " (PARTITION BY listing_id ORDER BY seq ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING) regressed"
                + " FROM t2r2_projection WHERE listing_id = ANY(?)) x WHERE regressed", Long.class, (Object) listings));
        result.put("duplicateDeliveryAttempts", listing.queryForObject("SELECT count(*)-count(DISTINCT event_id) FROM t2r2_deliveries"
                + " WHERE event_id = ANY(?)", Long.class, (Object) ids));
        result.put("outboxRetries", trade.queryForObject("SELECT COALESCE(sum(attempts-1),0)::bigint FROM outbox WHERE occurred_at>=?",
                Long.class, tradeStart));
        result.put("reorderedListings", reordered);
        var sent = trade.queryForMap("SELECT count(*) n,min(sent_at) first,max(sent_at) last FROM t2r2_sent s JOIN outbox o USING(event_id)"
                + " WHERE o.occurred_at>=?", tradeStart);
        long n = ((Number) sent.get("n")).longValue();
        if (n > 1) {
            double seconds = Duration.between(((Timestamp) sent.get("first")).toInstant(), ((Timestamp) sent.get("last")).toInstant()).toNanos() / 1e9;
            result.put("sentRows", n);
            result.put("publishSpanSeconds", seconds);
            result.put("publishPerSecond", n / seconds);
            result.put("peakPublishPerSecond", trade.queryForObject("SELECT max(c) FROM (SELECT count(*) c FROM t2r2_sent s JOIN outbox o"
                    + " USING(event_id) WHERE o.occurred_at>=? GROUP BY date_trunc('second',s.sent_at)) x", Long.class, tradeStart));
        }
        result.put("endToEndLatency", BenchStats.latency(latencies));
        return result;
    }

    void writeBacklog(Path file) throws IOException {
        var lines = new ArrayList<String>();
        lines.add("elapsedSeconds,unsent,unprocessed");
        synchronized (backlog) {
            for (long[] row : backlog) lines.add(String.format(Locale.ROOT, "%.3f,%d,%d", row[0] / 1e9, row[1], row[2]));
        }
        Files.write(file, lines);
    }

    @Override
    public void close() throws Exception {
        sampler.shutdownNow();
        sampler.awaitTermination(5, TimeUnit.SECONDS);
        if (failure != null) throw new IllegalStateException("Ledger sampler failed", failure);
    }
}
