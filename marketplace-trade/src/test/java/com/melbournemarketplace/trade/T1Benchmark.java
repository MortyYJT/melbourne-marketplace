package com.melbournemarketplace.trade;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.melbournemarketplace.common.Ids;
import java.io.*;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * T1 round 1 (opt-in; the class name matches no Surefire/Failsafe pattern). Run
 * scripts/t1-benchmark.sh. Two or more real Trade JVMs share one pinned PostgreSQL; the driver
 * fires 10,000 competing HTTP commands per repetition in four open-loop batches and reconciles
 * committed rows, receipts and outbox effects afterwards (INV-01..08), never HTTP codes alone.
 *
 * <p>Only the existing V0 path is measured: authority row SELECT ... FOR UPDATE followed by a
 * version-guarded conditional UPDATE. There is no optimistic-only or Redis/MQ (V2) code path to
 * compare, and this harness does not add one.
 */
class T1Benchmark {
    static final String EXPERIMENT = "t1";
    static final String INTERNAL_TOKEN = "t1-benchmark-internal-only";
    final int instances = Integer.getInteger("t1.instances", 2);
    final int repetitions = Integer.getInteger("t1.reps", 3);
    final int batch = Integer.getInteger("t1.batch", 2500);
    // One run measures each arrival rate in turn, e.g. -Dt1.rates=1000,4000 (the second above capacity).
    final List<Double> rates = Arrays.stream(System.getProperty("t1.rates", "1000").split(",")).map(Double::valueOf).toList();
    double rate;
    final int setupConcurrency = Integer.getInteger("t1.setupConcurrency", 32);
    final int instanceHeapMiB = Integer.getInteger("t1.instanceHeapMiB", 256);
    final String pgCpus = System.getProperty("t1.pgCpus", "2,3");
    final long seed = Long.getLong("t1.seed", 20261203L);
    final Path output = Path.of(System.getProperty("t1.output", "../docs/experiments/results/t1-round1"));
    Path runOutput;
    final Path logs = Path.of("target/t1-benchmark");
    final ObjectMapper json = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    final List<Process> processes = new ArrayList<>();
    final Random random = new Random(seed);
    PostgreSQLContainer<?> pg;
    JdbcTemplate db;
    BenchHttp http;

    record Batch(String name, List<BenchHttp.Call> calls, Map<UUID, Object> expectations) {}

    @Test
    void run() throws Exception {
        Files.createDirectories(output);
        Files.createDirectories(logs);
        pg = BenchHost.pinned(new PostgreSQLContainer<>("postgres:17").withDatabaseName("trade_db")
                .withCommand("postgres", "-c", "shared_preload_libraries=pg_stat_statements", "-c", "track_commit_timestamp=on",
                        "-c", "shared_buffers=128MB", "-c", "max_connections=100", "-c", "log_lock_waits=on",
                        "-c", "deadlock_timeout=100ms"), EXPERIMENT, pgCpus, 1024, 256);
        pg.start();
        http = new BenchHttp(json, INTERNAL_TOKEN);
        try {
            var pool = new com.zaxxer.hikari.HikariDataSource();
            pool.setJdbcUrl(pg.getJdbcUrl());
            pool.setUsername(pg.getUsername());
            pool.setPassword(pg.getPassword());
            pool.setMaximumPoolSize(4);
            pool.setPoolName("t1-observer");
            db = new JdbcTemplate(pool);
            for (int i = 0; i < instances; i++) startInstance(i); // the first instance applies Flyway
            db.execute("CREATE EXTENSION IF NOT EXISTS pg_stat_statements");
            var environment = BenchHost.environment(EXPERIMENT);
            environment.put("postgres", db.queryForObject("SELECT version()", String.class));
            environment.put("pgImageId", pg.getContainerInfo().getImageId());
            environment.put("pgCpuset", pgCpus);
            environment.put("pgMemoryMiB", 1024);
            environment.put("pgShmMiB", 256);
            environment.put("tradeInstances", instances);
            environment.put("tradeInstanceHeapMiB", instanceHeapMiB);
            environment.put("tradeInstanceCpu", "host JVMs, -XX:ActiveProcessorCount=2, not pinned");
            environment.put("hikariPoolPerInstance", 10);
            environment.put("arrivalRatesPerSecond", rates);
            environment.put("requestsPerBatch", batch);
            environment.put("repetitions", repetitions);
            environment.put("seed", seed);
            environment.put("clockProbes", clockProbes());
            runOutput = output;
            write("environment.json", environment);
            for (double perSecond : rates) {
                rate = perSecond;
                runOutput = output.resolve(String.format(Locale.ROOT, "rate-%.0f", perSecond));
                Files.createDirectories(runOutput);
                var summaries = new ArrayList<Map<String, Object>>();
                repetition("warmup", Math.max(20, batch / 10)); // discarded from the summary
                for (int r = 1; r <= repetitions; r++) summaries.add(repetition("rep" + r, batch));
                write("summary.json", summarize(summaries));
            }
        } finally {
            for (var process : processes) {
                process.destroy();
                if (!process.waitFor(15, TimeUnit.SECONDS)) process.destroyForcibly().waitFor();
            }
            http.close();
            pg.stop();
        }
    }

    void startInstance(int index) throws Exception {
        int port;
        try (var socket = new ServerSocket(0)) { port = socket.getLocalPort(); }
        Path log = logs.resolve("trade-" + index + ".log");
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx" + instanceHeapMiB + "m", "-XX:ActiveProcessorCount=2", "-cp", System.getProperty("java.class.path"),
                TradeApplication.class.getName(), "--server.port=" + port, "--spring.main.banner-mode=off",
                "--spring.datasource.url=" + pg.getJdbcUrl(), "--spring.datasource.username=" + pg.getUsername(),
                "--spring.datasource.password=" + pg.getPassword(), "--marketplace.auth.jwk-set-uri=" + http.jwksUri(),
                "--marketplace.internal-token=" + INTERNAL_TOKEN, "--marketplace.mq.enabled=false",
                "--marketplace.trade.expiry-scan.enabled=false", "--marketplace.governance.enabled=false",
                "--logging.level.root=WARN", "--logging.level.com.melbournemarketplace.trade.TradeApplication=INFO"));
        var process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        processes.add(process);
        await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofMillis(200))
                .until(() -> !process.isAlive() || Files.readString(log).contains("Started TradeApplication"));
        assertThat(process.isAlive()).as("Trade instance %d failed; inspect %s", index, log).isTrue();
        http.ports.add(port);
    }

    List<Map<String, Object>> clockProbes() {
        var probes = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < 10; i++) {
            Instant before = Instant.now();
            Instant database = db.queryForObject("SELECT clock_timestamp()", java.sql.Timestamp.class).toInstant();
            Instant after = Instant.now();
            long rtt = Duration.between(before, after).toNanos();
            probes.add(Map.of("rttNanos", rtt, "dbMinusHostMidpointNanos", Duration.between(before.plusNanos(rtt / 2), database).toNanos()));
        }
        return probes;
    }

    // ---------------------------------------------------------------- setup (not measured)

    int instanceFor(int index) { return index % instances; }

    BenchHttp.Call call(String batch, String kind, int index, String path, UUID user, UUID key, String body, UUID listing, UUID subject) {
        return new BenchHttp.Call(batch, kind, instanceFor(index), "POST", path, user, key, body, listing, subject);
    }

    List<BenchHttp.Outcome> setup(List<BenchHttp.Call> calls, int expectedStatus) throws Exception {
        var outcomes = http.closedLoop(calls, setupConcurrency);
        for (var outcome : outcomes)
            assertThat(outcome.status()).as("setup %s %s: %s %s", outcome.call().kind(), outcome.call().path(), outcome.body(), outcome.error())
                    .isEqualTo(expectedStatus);
        return outcomes;
    }

    /** Publishes listings through Trade's internal eligibility API (as Listing's publish command does). */
    void listings(Map<UUID, UUID> sellerByListing) throws Exception {
        var calls = new ArrayList<BenchHttp.Call>();
        int i = 0;
        for (var entry : sellerByListing.entrySet())
            calls.add(new BenchHttp.Call("setup", "eligibility", instanceFor(i++), "PUT", "/internal/v1/tradable-listings/" + entry.getKey(),
                    null, UUID.randomUUID(), "{\"sellerId\":\"" + entry.getValue() + "\",\"eligible\":true,\"expectedVersion\":0}", entry.getKey(), null));
        setup(calls, 200);
    }

    /** Returns offer IDs per listing; each offer has its own buyer. */
    Map<UUID, List<UUID>> offers(Collection<UUID> listings, int perListing) throws Exception {
        var calls = new ArrayList<BenchHttp.Call>();
        int i = 0;
        for (UUID listing : listings)
            for (int k = 0; k < perListing; k++)
                calls.add(call("setup", "submit", i++, "/api/v1/listings/" + listing + "/offers", Ids.newId(), UUID.randomUUID(),
                        "{\"amountCents\":" + (1000 + random.nextInt(50_000)) + "}", listing, null));
        var result = new LinkedHashMap<UUID, List<UUID>>();
        for (var outcome : setup(calls, 201))
            result.computeIfAbsent(outcome.call().listing(), l -> new ArrayList<>()).add(id(outcome.body()));
        return result;
    }

    UUID id(String body) {
        try { return UUID.fromString(json.readTree(body).get("id").asText()); }
        catch (IOException exception) { throw new UncheckedIOException(exception); }
    }

    Map<UUID, UUID> sellers(int count) {
        var result = new LinkedHashMap<UUID, UUID>();
        for (int i = 0; i < count; i++) result.put(Ids.newId(), Ids.newId());
        return result;
    }

    UUID buyerOf(UUID offer) { return db.queryForObject("SELECT buyer_id FROM offers WHERE id=?", UUID.class, offer); }

    // ---------------------------------------------------------------- the four competing batches

    /** B1: every OPEN offer on one listing is accepted at once; exactly one may reserve it. */
    Batch singleListing(String rep, int size) throws Exception {
        var sellers = sellers(1);
        listings(sellers);
        UUID listing = sellers.keySet().iterator().next(), seller = sellers.get(listing);
        var calls = new ArrayList<BenchHttp.Call>();
        int i = 0;
        for (UUID offer : offers(List.of(listing), size).get(listing))
            calls.add(call(rep + "/single-listing", "accept", i++, "/api/v1/offers/" + offer + "/accept", seller, UUID.randomUUID(), "{}", listing, offer));
        Collections.shuffle(calls, random);
        return new Batch("single-listing", calls, Map.of(listing, seller));
    }

    /** B2: size/10 listings, ten competing accepts each, interleaved randomly. */
    Batch distributed(String rep, int size) throws Exception {
        var sellers = sellers(Math.max(1, size / 10));
        listings(sellers);
        var calls = new ArrayList<BenchHttp.Call>();
        int i = 0;
        for (var entry : offers(sellers.keySet(), 10).entrySet())
            for (UUID offer : entry.getValue())
                calls.add(call(rep + "/distributed", "accept", i++, "/api/v1/offers/" + offer + "/accept", sellers.get(entry.getKey()),
                        UUID.randomUUID(), "{}", entry.getKey(), offer));
        Collections.shuffle(calls, random);
        return new Batch("distributed", calls, new LinkedHashMap<>(sellers));
    }

    /** B3: size/10 offers, each accepted ten times with the same Idempotency-Key. */
    Batch duplicateKeys(String rep, int size) throws Exception {
        var sellers = sellers(Math.max(1, size / 10));
        listings(sellers);
        var calls = new ArrayList<BenchHttp.Call>();
        int i = 0;
        for (var entry : offers(sellers.keySet(), 1).entrySet()) {
            UUID offer = entry.getValue().getFirst(), key = UUID.randomUUID();
            for (int k = 0; k < 10; k++)
                calls.add(call(rep + "/duplicate-keys", "accept", i++, "/api/v1/offers/" + offer + "/accept", sellers.get(entry.getKey()),
                        key, "{}", entry.getKey(), offer));
        }
        Collections.shuffle(calls, random);
        return new Batch("duplicate-keys", calls, new LinkedHashMap<>(sellers));
    }

    /** B4: size/2 RESERVED trades; payment and a buyer/seller cancellation race on each. */
    Batch payCancel(String rep, int size) throws Exception {
        var sellers = sellers(Math.max(1, size / 2));
        listings(sellers);
        var accepts = new ArrayList<BenchHttp.Call>();
        int i = 0;
        for (var entry : offers(sellers.keySet(), 1).entrySet())
            accepts.add(call("setup", "accept", i++, "/api/v1/offers/" + entry.getValue().getFirst() + "/accept",
                    sellers.get(entry.getKey()), UUID.randomUUID(), "{}", entry.getKey(), entry.getValue().getFirst()));
        var pairs = new ArrayList<List<BenchHttp.Call>>();
        for (var outcome : setup(accepts, 201)) {
            UUID trade = id(outcome.body()), listing = outcome.call().listing(), buyer = buyerOf(outcome.call().subject());
            UUID canceller = random.nextBoolean() ? buyer : sellers.get(listing);
            var pair = new ArrayList<>(List.of(
                    call(rep + "/pay-cancel", "pay", i++, "/api/v1/trades/" + trade + "/payment-simulation", buyer, UUID.randomUUID(), "{}", listing, trade),
                    call(rep + "/pay-cancel", "cancel", i++, "/api/v1/trades/" + trade + "/cancel", canceller, UUID.randomUUID(), "{}", listing, trade)));
            Collections.shuffle(pair, random);
            pairs.add(pair);
        }
        Collections.shuffle(pairs, random);
        // Both commands of a pair are adjacent arrivals (1/rate apart) so they overlap in the server.
        return new Batch("pay-cancel", pairs.stream().flatMap(List::stream).toList(), new LinkedHashMap<>(sellers));
    }

    // ---------------------------------------------------------------- measurement

    Map<String, Object> pgStats() {
        var stats = new LinkedHashMap<String, Object>(db.queryForMap(
                "SELECT xact_commit,xact_rollback,deadlocks,blks_hit,blks_read,tup_inserted,tup_updated,tup_fetched"
                        + " FROM pg_stat_database WHERE datname=current_database()"));
        stats.put("statements", db.queryForList(
                "SELECT left(regexp_replace(query,'\\s+',' ','g'),140) query,calls,total_exec_time,max_exec_time,mean_exec_time"
                        + " FROM pg_stat_statements WHERE dbid=(SELECT oid FROM pg_database WHERE datname=current_database())"
                        + " ORDER BY total_exec_time DESC LIMIT 12"));
        return stats;
    }

    /** Samples lock waiters and active backends every 100 ms while a batch runs. */
    final class LockSampler implements AutoCloseable {
        final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
        final List<int[]> samples = Collections.synchronizedList(new ArrayList<>());
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        // One dedicated connection: no per-sample connection setup competing with the workload.
        final SingleConnectionDataSource connection = new SingleConnectionDataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword(), true);
        final JdbcTemplate sampler = new JdbcTemplate(connection);
        LockSampler() {
            executor.scheduleAtFixedRate(() -> {
                try {
                    var row = sampler.queryForMap("SELECT count(*) FILTER (WHERE wait_event_type='Lock') waiting,"
                            + " count(*) FILTER (WHERE state='active') active FROM pg_stat_activity WHERE datname=current_database()"
                            + " AND pid<>pg_backend_pid()");
                    samples.add(new int[] {((Number) row.get("waiting")).intValue(), ((Number) row.get("active")).intValue()});
                } catch (RuntimeException exception) { failure.compareAndSet(null, exception); }
            }, 0, 100, TimeUnit.MILLISECONDS);
        }
        Map<String, Object> summary() {
            synchronized (samples) {
                var result = new LinkedHashMap<String, Object>();
                result.put("samples", samples.size());
                result.put("peakLockWaiters", samples.stream().mapToInt(s -> s[0]).max().orElse(0));
                result.put("meanLockWaiters", samples.stream().mapToInt(s -> s[0]).average().orElse(0));
                result.put("peakActiveBackends", samples.stream().mapToInt(s -> s[1]).max().orElse(0));
                return result;
            }
        }
        @Override public void close() throws Exception {
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
            connection.destroy();
            if (failure.get() != null) throw new IllegalStateException("Lock sampler failed", failure.get());
        }
    }

    Map<String, Object> measure(String rep, Batch batch) throws Exception {
        var foreignBefore = BenchHost.foreignLoad(EXPERIMENT);
        var pgBefore = pgStats();
        db.execute("SELECT pg_stat_statements_reset()");
        var cpuBefore = BenchHost.cpuStat(pg);
        var jvmBefore = processes.stream().map(BenchHost::processCpuNanos).toList();
        List<BenchHttp.Outcome> outcomes;
        Map<String, Object> locks;
        try (var sampler = new LockSampler()) {
            outcomes = http.openLoop(batch.calls(), rate);
            locks = sampler.summary();
        }
        var cpuAfter = BenchHost.cpuStat(pg);
        var jvmAfter = processes.stream().map(BenchHost::processCpuNanos).toList();
        var pgAfter = pgStats();
        rawOutcomes(rep + "-" + batch.name(), outcomes);
        long first = outcomes.stream().mapToLong(BenchHttp.Outcome::intendedNanos).min().orElseThrow();
        long last = outcomes.stream().mapToLong(BenchHttp.Outcome::doneNanos).max().orElseThrow();
        double makespan = (last - first) / 1e9;
        // Map host nanoTime to the DB clock for this batch: wall-clock anchor plus median probed offset.
        nanoOffset = System.nanoTime() - Duration.between(Instant.EPOCH, Instant.now()).toNanos();
        dbOffsetNanos = medianDbOffsetNanos();
        var correctness = reconcile(batch, outcomes);
        long ok = outcomes.stream().filter(o -> o.status() / 100 == 2).count();
        long rejected = outcomes.stream().filter(o -> o.status() == 409 || o.status() == 422).count();
        long errors = outcomes.stream().filter(o -> o.status() < 0 || o.status() >= 500).count();
        var result = new LinkedHashMap<String, Object>();
        result.put("batch", batch.name());
        result.put("requests", outcomes.size());
        result.put("arrivalPerSecond", rate);
        result.put("makespanSeconds", makespan);
        result.put("completedPerSecond", outcomes.size() / makespan);
        result.put("effectivePerSecond", ((Number) correctness.get("effectiveOperations")).longValue() / makespan);
        result.put("http2xx", ok);
        result.put("businessRejections", rejected);
        result.put("rejectionRate", rejected / (double) outcomes.size());
        result.put("errorsOrTimeouts", errors);
        result.put("codes", codes(outcomes));
        result.put("schedulerLagMaxMillis", outcomes.stream().mapToLong(o -> o.sentNanos() - o.intendedNanos()).max().orElse(0) / 1e6);
        result.put("acceptanceLatency", BenchStats.latency(outcomes.stream().map(BenchHttp.Outcome::latencyFromIntended).toList()));
        result.put("acceptanceLatencyByKind", byKind(outcomes));
        result.put("successLatency", BenchStats.latency(outcomes.stream().filter(o -> o.status() / 100 == 2)
                .map(BenchHttp.Outcome::latencyFromIntended).toList()));
        result.put("rejectionLatency", BenchStats.latency(outcomes.stream().filter(o -> o.status() == 409)
                .map(BenchHttp.Outcome::latencyFromIntended).toList()));
        result.put("finalCommitLatency", correctness.remove("finalCommitLatency"));
        result.put("dbMinusHostOffsetNanosApplied", dbOffsetNanos);
        result.put("correctness", correctness);
        result.put("lockWaits", locks);
        result.put("pgCpuStat", Map.of("before", cpuBefore, "after", cpuAfter));
        result.put("pgCpuPercentOfOneCore", (cpuAfter.get("usage_usec") - cpuBefore.get("usage_usec")) * 1e3
                / (cpuAfter.get("hostWallNanos") - cpuBefore.get("hostWallNanos")) * 100);
        result.put("pgThrottledPeriods", cpuAfter.get("nr_throttled") - cpuBefore.get("nr_throttled"));
        var jvmCpu = new ArrayList<Double>();
        for (int i = 0; i < processes.size(); i++)
            jvmCpu.add(jvmBefore.get(i) < 0 || jvmAfter.get(i) < 0 ? null : (jvmAfter.get(i) - jvmBefore.get(i)) / 1e9 / makespan * 100);
        result.put("tradeJvmCpuPercentOfOneCore", jvmCpu);
        result.put("pgStatsBefore", pgBefore);
        result.put("pgStatsAfter", pgAfter);
        result.put("foreignLoadBefore", foreignBefore);
        result.put("foreignLoadAfter", BenchHost.foreignLoad(EXPERIMENT));
        return result;
    }

    Map<String, Long> codes(List<BenchHttp.Outcome> outcomes) {
        var result = new TreeMap<String, Long>();
        for (var o : outcomes) result.merge(o.status() + (o.code() == null ? "" : " " + o.code()), 1L, Long::sum);
        return result;
    }

    Map<String, Object> byKind(List<BenchHttp.Outcome> outcomes) {
        var result = new TreeMap<String, Object>();
        outcomes.stream().map(o -> o.call().kind()).distinct().forEach(kind -> result.put(kind, BenchStats.latency(outcomes.stream()
                .filter(o -> o.call().kind().equals(kind)).map(BenchHttp.Outcome::latencyFromIntended).toList())));
        return result;
    }

    void rawOutcomes(String name, List<BenchHttp.Outcome> outcomes) throws IOException {
        try (var out = new BufferedWriter(new OutputStreamWriter(new GZIPOutputStream(
                Files.newOutputStream(runOutput.resolve("requests-" + name + ".csv.gz"))), StandardCharsets.UTF_8))) {
            out.write("kind,instance,listing,subject,key,intendedNanos,sentNanos,doneNanos,status,code\n");
            for (var o : outcomes)
                out.write(String.join(",", o.call().kind(), String.valueOf(o.call().instance()), String.valueOf(o.call().listing()),
                        String.valueOf(o.call().subject()), o.call().key().toString(), String.valueOf(o.intendedNanos()),
                        String.valueOf(o.sentNanos()), String.valueOf(o.doneNanos()), String.valueOf(o.status()),
                        o.code() == null ? "" : o.code()) + "\n");
        }
    }

    // ---------------------------------------------------------------- reconciliation

    /**
     * Committed-state oracle per batch. TradeInvariants covers INV-01/02/03/05/08 per listing;
     * the batch-specific checks below add INV-04 (one DB-decided winner) and INV-05 receipts.
     */
    Map<String, Object> reconcile(Batch batch, List<BenchHttp.Outcome> outcomes) throws Exception {
        var result = new LinkedHashMap<String, Object>();
        assertThat(outcomes).as("no 5xx or transport failures").allMatch(o -> o.status() > 0 && o.status() < 500);
        var byListing = new LinkedHashMap<UUID, List<BenchHttp.Outcome>>();
        for (var o : outcomes) byListing.computeIfAbsent(o.call().listing(), l -> new ArrayList<>()).add(o);
        long effective = 0, paymentFirst = 0;
        var commitLatency = new ArrayList<Long>();
        for (var entry : byListing.entrySet()) {
            UUID listing = entry.getKey();
            var trades = db.queryForList("SELECT id,status FROM trades WHERE listing_id=?", listing);
            switch (batch.name()) {
                case "single-listing", "distributed" -> {
                    assertThat(trades).as("one reservation per contested listing").hasSize(1);
                    var winners = entry.getValue().stream().filter(o -> o.status() == 201).toList();
                    assertThat(winners).hasSize(1);
                    assertThat(id(winners.getFirst().body())).isEqualTo(trades.getFirst().get("id"));
                    assertThat(entry.getValue().stream().filter(o -> o.status() != 201))
                            .allMatch(o -> o.status() == 409 && "LISTING_LOCKED".equals(o.code()));
                    commitLatency.add(commitLatency(winners.getFirst()));
                    effective++;
                    if (!batch.name().equals("single-listing")) TradeInvariants.check(db, json, listing, 2, "TradeReserved");
                }
                case "duplicate-keys" -> {
                    assertThat(trades).hasSize(1);
                    UUID trade = (UUID) trades.getFirst().get("id");
                    var created = entry.getValue().stream().filter(o -> o.status() == 201).toList();
                    assertThat(created).as("at least the executing request returns the trade").isNotEmpty();
                    assertThat(created).allMatch(o -> id(o.body()).equals(trade));
                    assertThat(entry.getValue().stream().filter(o -> o.status() != 201))
                            .allMatch(o -> o.status() == 409 && "REQUEST_IN_PROGRESS".equals(o.code()));
                    var key = entry.getValue().getFirst().call().key();
                    assertThat(db.queryForObject("SELECT count(*) FROM idempotency_keys WHERE request_key=? AND status='COMPLETED'",
                            Integer.class, key)).isEqualTo(1);
                    commitLatency.add(commitLatency(created.stream().min(Comparator.comparingLong(BenchHttp.Outcome::doneNanos)).orElseThrow()));
                    effective++;
                    TradeInvariants.check(db, json, listing, 2, "TradeReserved");
                }
                case "pay-cancel" -> {
                    assertThat(trades).hasSize(1);
                    var trade = trades.getFirst();
                    assertThat(trade.get("status")).isEqualTo("CANCELLED");
                    UUID tradeId = (UUID) trade.get("id");
                    int payments = db.queryForObject("SELECT count(*) FROM simulated_payments WHERE trade_id=?", Integer.class, tradeId);
                    var pay = entry.getValue().stream().filter(o -> o.call().kind().equals("pay")).findFirst().orElseThrow();
                    var cancel = entry.getValue().stream().filter(o -> o.call().kind().equals("cancel")).findFirst().orElseThrow();
                    assertThat(cancel.status()).isEqualTo(200);
                    // Payment succeeded iff its row committed; otherwise the cancellation won first.
                    assertThat(pay.status() == 200).isEqualTo(payments == 1);
                    if (payments == 0) assertThat(pay.code()).isEqualTo("STATE_CONFLICT");
                    paymentFirst += payments;
                    effective += 1 + payments;
                    if (payments == 1) TradeInvariants.check(db, json, listing, 3, "TradeReserved", "TradePaymentSimulated", "TradeCancelled");
                    else TradeInvariants.check(db, json, listing, 3, "TradeReserved", "TradeCancelled");
                }
                default -> throw new IllegalStateException(batch.name());
            }
        }
        // INV-07: every claim reached a terminal receipt; none is left IN_PROGRESS to recover.
        assertThat(db.queryForObject("SELECT count(*) FROM idempotency_keys WHERE status<>'COMPLETED'", Integer.class)).isZero();
        result.put("listings", byListing.size());
        result.put("effectiveOperations", effective);
        if (batch.name().equals("pay-cancel")) {
            result.put("paymentWonThenRefunded", paymentFirst);
            result.put("cancellationWonPaymentRejected", byListing.size() - paymentFirst);
            result.put("refunds", db.queryForObject("SELECT count(*) FROM simulated_refunds r JOIN trades t ON t.id=r.trade_id"
                    + " WHERE t.listing_id = ANY(?)", Long.class, (Object) byListing.keySet().toArray(UUID[]::new)));
        }
        result.put("finalCommitLatency", BenchStats.latency(commitLatency));
        result.put("invariants", "INV-01..05,07,08 checked on committed rows; INV-06 holds by construction (no cache/ES/Redis on this path)");
        return result;
    }

    /** Trade row commit time (DB clock) minus the request's intended send (host clock), in ns. */
    long commitLatency(BenchHttp.Outcome winner) {
        UUID trade = id(winner.body());
        Instant commit = db.queryForObject("SELECT pg_xact_commit_timestamp(xmin) FROM trades WHERE id=?",
                java.sql.Timestamp.class, trade).toInstant();
        long intendedEpochNanos = winner.intendedNanos() - nanoOffset;
        return Duration.between(Instant.EPOCH, commit).toNanos() - dbOffsetNanos - intendedEpochNanos;
    }

    /** System.nanoTime minus host epoch nanos, and DB-minus-host clock offset; refreshed per batch. */
    long nanoOffset, dbOffsetNanos;

    long medianDbOffsetNanos() {
        var offsets = clockProbes().stream().mapToLong(p -> (Long) p.get("dbMinusHostMidpointNanos")).sorted().toArray();
        return offsets[offsets.length / 2];
    }

    /**
     * After B1: the winner pays, both parties confirm concurrently (one completion) and late
     * accepts of the losing offers must all fail: INV-02, a sold listing never trades again.
     */
    Map<String, Object> soldProbe(String rep, UUID listing, UUID seller) throws Exception {
        var trade = db.queryForMap("SELECT id,buyer_id FROM trades WHERE listing_id=?", listing);
        UUID id = (UUID) trade.get("id"), buyer = (UUID) trade.get("buyer_id");
        setup(List.of(call("setup", "pay", 0, "/api/v1/trades/" + id + "/payment-simulation", buyer, UUID.randomUUID(), "{}", listing, id)), 200);
        var confirms = http.openLoop(List.of(
                call(rep + "/sold", "confirm", 0, "/api/v1/trades/" + id + "/confirm-handover", buyer, UUID.randomUUID(), "{}", listing, id),
                call(rep + "/sold", "confirm", 1, "/api/v1/trades/" + id + "/confirm-handover", seller, UUID.randomUUID(), "{}", listing, id)), 1e6);
        assertThat(confirms).allMatch(o -> o.status() == 200);
        var late = new ArrayList<BenchHttp.Call>();
        int i = 0;
        for (UUID offer : db.queryForList("SELECT id FROM offers WHERE listing_id=? AND trade_id IS NULL LIMIT 100", UUID.class, listing))
            late.add(call(rep + "/sold", "late-accept", i++, "/api/v1/offers/" + offer + "/accept", seller, UUID.randomUUID(), "{}", listing, offer));
        var outcomes = http.openLoop(late, rate);
        assertThat(outcomes).allMatch(o -> o.status() == 409 && "LISTING_SOLD".equals(o.code()));
        TradeInvariants.check(db, json, listing, 3, "TradeReserved", "TradePaymentSimulated", "TradeHandoverConfirmed", "TradeCompleted");
        return Map.of("lateAccepts", outcomes.size(), "codes", codes(outcomes), "authority",
                db.queryForObject("SELECT status FROM tradable_listings WHERE listing_id=?", String.class, listing));
    }

    Map<String, Object> repetition(String rep, int size) throws Exception {
        System.out.println("T1 " + rep + " setup");
        var batches = List.of(singleListing(rep, size), distributed(rep, size), duplicateKeys(rep, size), payCancel(rep, size));
        var result = new LinkedHashMap<String, Object>();
        result.put("repetition", rep);
        result.put("competingRequests", batches.stream().mapToInt(b -> b.calls().size()).sum());
        var measured = new ArrayList<Map<String, Object>>();
        result.put("batches", measured);
        try {
            for (var batch : batches) {
                System.out.println("T1 " + rep + " " + batch.name());
                measured.add(measure(rep, batch));
            }
            var b1 = batches.getFirst().expectations().entrySet().iterator().next();
            result.put("soldProbe", soldProbe(rep, b1.getKey(), (UUID) b1.getValue()));
            result.put("status", "complete");
        } catch (Exception | AssertionError failure) {
            // Keep the evidence (raw requests are already written); a correctness failure ends the run.
            result.put("status", "failed");
            result.put("failure", failure.toString());
            write(rep + ".json", result);
            throw failure;
        }
        write(rep + ".json", result);
        return result;
    }

    Map<String, Object> summarize(List<Map<String, Object>> repetitions) {
        var result = new LinkedHashMap<String, Object>();
        for (String name : List.of("single-listing", "distributed", "duplicate-keys", "pay-cancel")) {
            var batches = repetitions.stream().flatMap(r -> ((List<?>) r.get("batches")).stream())
                    .map(b -> (Map<?, ?>) b).filter(b -> b.get("batch").equals(name)).toList();
            var spread = new LinkedHashMap<String, Object>();
            for (String metric : List.of("effectivePerSecond", "completedPerSecond", "rejectionRate", "pgCpuPercentOfOneCore"))
                spread.put(metric, BenchStats.spread(batches.stream().map(b -> ((Number) b.get(metric)).doubleValue()).toList()));
            for (String latency : List.of("acceptanceLatency", "finalCommitLatency"))
                for (String quantile : List.of("p50Millis", "p95Millis", "p99Millis")) {
                    var values = batches.stream().map(b -> (Number) ((Map<?, ?>) b.get(latency)).get(quantile))
                            .filter(Objects::nonNull).map(Number::doubleValue).toList();
                    if (!values.isEmpty()) spread.put(latency + "." + quantile, BenchStats.spread(values));
                }
            spread.put("peakLockWaiters", BenchStats.spread(batches.stream()
                    .map(b -> ((Number) ((Map<?, ?>) b.get("lockWaits")).get("peakLockWaiters")).doubleValue()).toList()));
            result.put(name, spread);
        }
        return result;
    }

    void write(String name, Object value) throws IOException {
        Files.writeString(runOutput.resolve(name), json.writeValueAsString(value) + "\n");
    }
}
