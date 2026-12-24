package com.melbournemarketplace.listing;

import static org.assertj.core.api.Assertions.*;

import org.HdrHistogram.Histogram;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.*;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.LockSupport;

/**
 * Opt-in re-measurement of the T3 read groups without the 200 reads/s pacing cap.
 *
 * <p>Reuses T3's containers, catalogue, seeding, groups and 10 commits/s writer. Two load
 * shapes: closed-loop clients with no think time (saturation), and an open-loop arrival-rate
 * ladder whose latency is measured from each request's intended start time, so queueing behind
 * a saturated backend is counted (no coordinated omission). Warm-up reads are discarded. Raw
 * per-read records are not kept: at these rates they would not fit the 768 MiB heap.
 */
class T3ThroughputIT {
    static final Path OUT =
            Path.of(
                    System.getProperty(
                            "t3.output", "../docs/experiments/results/resume-remeasure/cache"));
    static final List<String> GROUPS = strings("t3.groups", "A,B,C,D,E");
    static final List<String> DISTRIBUTIONS = strings("t3.distributions", "uniform,zipf");
    static final List<Integer> CLIENTS = ints("t3.clients", "8,32");
    static final List<Integer> RATES = ints("t3.openRates", "");
    // Explicit repeat numbers (they also fix the client seeds), e.g. to redo one contaminated rep.
    static final List<Integer> REPEAT_LIST = ints("t3.repeatList", "");
    static final int REPEATS = Integer.getInteger("t3.repeats", 3),
            WARMUP_SECONDS = Integer.getInteger("t3.warmupSeconds", 5),
            SECONDS = Integer.getInteger("t3.seconds", 15),
            OPEN_WARMUP_SECONDS = Integer.getInteger("t3.openWarmupSeconds", 3),
            OPEN_SECONDS = Integer.getInteger("t3.openSeconds", 10),
            OPEN_WORKERS = Integer.getInteger("t3.openWorkers", 64),
            WRITE_PERIOD_MS = Integer.getInteger("t3.writePeriodMs", 100);
    static final double P99_BOUND_MS = Double.parseDouble(System.getProperty("t3.p99BoundMs", "100"));
    // A request still queued this long after the window closes means the rate was not sustained.
    static final long DRAIN_NANOS = TimeUnit.SECONDS.toNanos(2),
            SPIN_NANOS = 50_000,
            PARK_SLICE_NANOS = 1_000_000;

    static List<String> strings(String key, String fallback) {
        return Arrays.stream(System.getProperty(key, fallback).split(","))
                .filter(s -> !s.isBlank())
                .toList();
    }

    static List<Integer> ints(String key, String fallback) {
        return strings(key, fallback).stream().map(Integer::valueOf).toList();
    }

    /** Per-thread tallies, merged after the window so the hot path has no shared writes. */
    static class Tally {
        final Histogram latency = new Histogram(3);
        long reads, dbReads, l1, l2, errors;

        void record(T3Support.Trace trace, long nanos) {
            latency.recordValue(nanos);
            reads++;
            if (trace.db > 0) dbReads++;
            // No Redis GET and no SELECT: served from L1 or by joining another request's load.
            else if (trace.gets == 0) l1++;
            else if (trace.hits > 0) l2++;
        }

        void add(Tally other) {
            latency.add(other.latency);
            reads += other.reads;
            dbReads += other.dbReads;
            l1 += other.l1;
            l2 += other.l2;
            errors += other.errors;
        }
    }

    final T3CacheExperimentIT seeder = new T3CacheExperimentIT();

    @Test
    void measureUnpacedThroughput() throws Exception {
        Files.createDirectories(OUT);
        try (var pg =
                        new PostgreSQLContainer<>("postgres:17")
                                .withCommand(
                                        "postgres",
                                        "-c",
                                        "track_commit_timestamp=on",
                                        "-c",
                                        "shared_preload_libraries=pg_stat_statements",
                                        "-c",
                                        "pg_stat_statements.track=all")
                                .withCreateContainerCmdModifier(
                                        c -> c.getHostConfig().withMemory(512L * 1024 * 1024));
                var redis =
                        new GenericContainer<>("redis:7.4")
                                .withExposedPorts(6379)
                                .withCommand(
                                        "redis-server",
                                        "--maxmemory",
                                        "8mb",
                                        "--maxmemory-policy",
                                        "allkeys-lru",
                                        "--save",
                                        "",
                                        "--appendonly",
                                        "no")
                                .withCreateContainerCmdModifier(
                                        c -> c.getHostConfig().withMemory(16L * 1024 * 1024))) {
            pg.start();
            redis.start();
            Files.writeString(
                    OUT.resolve("environment.txt"),
                    "java="
                            + System.getProperty("java.runtime.version")
                            + "\nos="
                            + System.getProperty("os.name")
                            + " "
                            + System.getProperty("os.version")
                            + " arch="
                            + System.getProperty("os.arch")
                            + "\njvm_processors="
                            + Runtime.getRuntime().availableProcessors()
                            + "\nmax_heap_bytes="
                            + Runtime.getRuntime().maxMemory()
                            + "\nlayout=two Listing Spring contexts in one JVM; service-layer"
                            + " calls, no HTTP/JWT; load generator threads share the JVM\n"
                            + "PG cap=512MiB pg_stat_statements; Redis cap=16MiB/maxmemory8mb/"
                            + "allkeys-lru\n"
                            + "keys="
                            + T3CacheExperimentIT.KEYS
                            + " groups="
                            + GROUPS
                            + " distributions="
                            + DISTRIBUTIONS
                            + " closed_clients="
                            + CLIENTS
                            + " open_rates="
                            + RATES
                            + " open_workers="
                            + OPEN_WORKERS
                            + "\nrepeats="
                            + REPEATS
                            + " warmup_s="
                            + WARMUP_SECONDS
                            + " measure_s="
                            + SECONDS
                            + " open_warmup_s="
                            + OPEN_WARMUP_SECONDS
                            + " open_measure_s="
                            + OPEN_SECONDS
                            + " write_period_ms="
                            + WRITE_PERIOD_MS
                            + " p99_bound_ms="
                            + P99_BOUND_MS
                            + "\npostgres="
                            + pg.execInContainer("postgres", "--version").getStdout().trim()
                            + "\nredis="
                            + redis.execInContainer("redis-server", "--version").getStdout().trim()
                            + "\n");
            sql(pg, "CREATE EXTENSION IF NOT EXISTS pg_stat_statements");
            Files.writeString(
                    OUT.resolve("measurements.csv"),
                    "run,mode,group,distribution,load,repeat,loadavg_1m,reads,seconds,"
                            + "throughput_rps,p50_ms,p95_ms,p99_ms,p999_ms,max_ms,db_reads,"
                            + "selects,pg_listing_selects,redis_commands,l1_hits,l2_hits,"
                            + "errors,writes,write_errors,expected,completed\n");
            // Repetition is the outer loop so each group's repeats are spread over the session.
            var repeats =
                    REPEAT_LIST.isEmpty()
                            ? java.util.stream.IntStream.rangeClosed(1, REPEATS).boxed().toList()
                            : REPEAT_LIST;
            for (int repeat : repeats) {
                for (String group : GROUPS) {
                    try (var a = new T3CacheExperimentIT.Node(group, pg, redis.getMappedPort(6379), 0);
                            var b =
                                    new T3CacheExperimentIT.Node(
                                            group, pg, redis.getMappedPort(6379), 1)) {
                        var nodes = new T3CacheExperimentIT.Node[] {a, b};
                        for (String distribution : DISTRIBUTIONS) {
                            for (int clients : CLIENTS)
                                cell("closed", group, distribution, clients, repeat, nodes, pg, redis);
                            for (int rate : RATES) {
                                var row = cell("open", group, distribution, rate, repeat, nodes, pg, redis);
                                // Higher steps cannot pass once a lower one failed; save the time.
                                if (!row.sustained()) break;
                            }
                        }
                    }
                }
            }
        }
    }

    record Row(boolean sustained) {}

    Row cell(
            String mode,
            String group,
            String distribution,
            int load,
            int repeat,
            T3CacheExperimentIT.Node[] nodes,
            PostgreSQLContainer<?> pg,
            GenericContainer<?> redis)
            throws Exception {
        boolean open = mode.equals("open");
        var ids = seeder.seed(nodes);
        double[] cdf = seeder.cdf(ids.size());
        String run = mode + "-" + group + "-" + distribution + "-" + load + "-" + repeat;
        String loadavg = loadAverage();
        var startedAt = java.time.Instant.now();
        int threads = open ? OPEN_WORKERS : load;
        int warmup = open ? OPEN_WARMUP_SECONDS : WARMUP_SECONDS,
                seconds = open ? OPEN_SECONDS : SECONDS;
        var tallies = new Tally[threads];
        var stop = new AtomicBoolean();
        var writes = new AtomicLong();
        var writeErrors = new AtomicLong();
        var ticket = new AtomicLong();
        var firstError = new AtomicReference<String>();
        var completed = new AtomicLong();
        long period = open ? Math.round(1e9 / load) : 0;
        long origin = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100);
        long measureStart = origin + TimeUnit.SECONDS.toNanos(warmup),
                measureEnd = measureStart + TimeUnit.SECONDS.toNanos(seconds);
        // Tickets k with measureStart <= origin + k * period < measureEnd.
        long expected =
                open
                        ? Math.ceilDiv(measureEnd - origin, period)
                                - Math.ceilDiv(measureStart - origin, period)
                        : 0;
        long selectsBefore, redisBefore, selectsAfter, redisAfter;
        long pgBefore, pgAfter;
        try (var pool = Executors.newFixedThreadPool(threads + 1)) {
            var jobs = new ArrayList<Future<?>>();
            for (int t = 0; t < threads; t++) {
                final int thread = t;
                var tally = tallies[t] = new Tally();
                var rng = new Random(1000L * repeat + thread);
                jobs.add(
                        pool.submit(
                                () -> {
                                    long seq = thread;
                                    while (!stop.get()) {
                                        long intended, k = 0;
                                        if (open) {
                                            k = ticket.getAndIncrement();
                                            intended = origin + k * period;
                                            if (intended >= measureEnd) break;
                                            if (System.nanoTime() > measureEnd + DRAIN_NANOS) break;
                                            awaitStart(intended);
                                            seq = k;
                                        } else {
                                            intended = System.nanoTime();
                                        }
                                        int index =
                                                distribution.equals("uniform")
                                                        ? rng.nextInt(ids.size())
                                                        : seeder.sample(rng.nextDouble(), cdf);
                                        var node = nodes[(int) (seq++ % 2)];
                                        var trace = new T3Support.Trace();
                                        node.stats.trace.set(trace);
                                        boolean measured =
                                                intended >= measureStart && intended < measureEnd;
                                        try {
                                            node.service.get(ids.get(index), null);
                                            long took = System.nanoTime() - intended;
                                            if (measured) {
                                                tally.record(trace, took);
                                                if (open) completed.incrementAndGet();
                                            }
                                        } catch (RuntimeException e) {
                                            if (measured) tally.errors++;
                                            firstError.compareAndSet(null, e.toString());
                                        }
                                        if (!open && System.nanoTime() >= measureEnd) break;
                                    }
                                }));
            }
            jobs.add(
                    pool.submit(
                            () -> {
                                int next = 1;
                                while (!stop.get()) {
                                    long begin = System.nanoTime();
                                    try {
                                        nodes[next % 2].write(
                                                ids.get(1 + (next++ % Math.min(16, ids.size() - 1))));
                                        writes.incrementAndGet();
                                    } catch (RuntimeException e) {
                                        writeErrors.incrementAndGet();
                                    }
                                    long sleep =
                                            TimeUnit.MILLISECONDS.toNanos(WRITE_PERIOD_MS)
                                                    - (System.nanoTime() - begin);
                                    if (sleep > 0) LockSupport.parkNanos(sleep);
                                }
                            }));
            sleepUntil(measureStart);
            selectsBefore = selects(nodes);
            redisBefore = seeder.commands(redis);
            pgBefore = pgListingSelects(nodes[0]);
            sleepUntil(measureEnd);
            selectsAfter = selects(nodes);
            redisAfter = seeder.commands(redis);
            pgAfter = pgListingSelects(nodes[0]);
            // Closed-loop clients stop on their own at measureEnd; open-loop workers drain.
            for (int t = 0; t < threads; t++) jobs.get(t).get(DRAIN_NANOS + 10_000_000_000L, TimeUnit.NANOSECONDS);
            stop.set(true);
            jobs.getLast().get(5, TimeUnit.SECONDS);
        } finally {
            stop.set(true);
        }
        var total = new Tally();
        for (var tally : tallies) total.add(tally);
        double elapsed = (measureEnd - measureStart) / 1e9;
        // Open loop: every ticket intended inside the window must have finished.
        long done = open ? completed.get() : total.reads;
        boolean sustained =
                !open
                        || (done + total.errors >= expected
                                && total.errors == 0
                                && total.latency.getValueAtPercentile(99) / 1e6 <= P99_BOUND_MS);
        String row =
                String.format(
                        Locale.ROOT,
                        "%s,%s,%s,%s,%d,%d,%s,%d,%.3f,%.1f,%.3f,%.3f,%.3f,%.3f,%.3f,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d%n",
                        run,
                        mode,
                        group,
                        distribution,
                        load,
                        repeat,
                        loadavg,
                        total.reads,
                        elapsed,
                        total.reads / elapsed,
                        ms(total.latency, 50),
                        ms(total.latency, 95),
                        ms(total.latency, 99),
                        ms(total.latency, 99.9),
                        total.latency.getMaxValue() / 1e6,
                        total.dbReads,
                        selectsAfter - selectsBefore,
                        // INFO and pg_stat_statements probes are excluded from both counters.
                        pgAfter - pgBefore,
                        redisAfter - redisBefore - 1,
                        total.l1,
                        total.l2,
                        total.errors,
                        writes.get(),
                        writeErrors.get(),
                        expected,
                        done);
        Files.writeString(OUT.resolve("measurements.csv"), row, StandardOpenOption.APPEND);
        // Errors are results here (e.g. Hikari lease timeouts when 32 clients share 2x10
        // connections), not harness failures: they are recorded and reported.
        System.out.print("T3T " + row);
        Files.writeString(
                OUT.resolve("cell-times.csv"),
                run + "," + startedAt + "," + java.time.Instant.now() + "\n",
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND);
        if (firstError.get() != null)
            Files.writeString(
                    OUT.resolve("errors.txt"),
                    run + ": " + firstError.get() + "\n",
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        return new Row(sustained);
    }

    /**
     * macOS adds timer slack proportional to a long park (about 3 ms on a 30 ms wait in the
     * pilot), which would be charged to the request. Park in short slices, then spin briefly.
     */
    static void awaitStart(long intended) {
        long wait;
        while ((wait = intended - System.nanoTime()) > 0) {
            if (wait > SPIN_NANOS) LockSupport.parkNanos(Math.min(wait - SPIN_NANOS, PARK_SLICE_NANOS));
            else Thread.onSpinWait();
        }
    }

    static double ms(Histogram histogram, double percentile) {
        return histogram.getTotalCount() == 0
                ? Double.NaN
                : histogram.getValueAtPercentile(percentile) / 1e6;
    }

    static void sleepUntil(long deadline) throws InterruptedException {
        long wait;
        while ((wait = deadline - System.nanoTime()) > 0)
            TimeUnit.NANOSECONDS.sleep(Math.min(wait, 20_000_000));
    }

    static long selects(T3CacheExperimentIT.Node[] nodes) {
        return Arrays.stream(nodes).mapToLong(n -> n.stats.selects.get()).sum();
    }

    /** Server-side cross-check of ListingMapper.find; excludes the writer's commit-time probe. */
    static long pgListingSelects(T3CacheExperimentIT.Node node) {
        return node.jdbc.queryForObject(
                "SELECT coalesce(sum(calls),0) FROM pg_stat_statements WHERE query LIKE"
                        + " 'SELECT %FROM listings WHERE id=$1' AND query NOT LIKE"
                        + " '%pg_xact_commit_timestamp%'",
                Long.class);
    }

    static String sql(PostgreSQLContainer<?> pg, String statement) throws Exception {
        var result =
                pg.execInContainer(
                        "psql", "-U", pg.getUsername(), "-d", pg.getDatabaseName(), "-tAc", statement);
        assertThat(result.getExitCode()).as(result.getStderr()).isZero();
        return result.getStdout().trim();
    }

    static String loadAverage() throws Exception {
        var process = new ProcessBuilder("sysctl", "-n", "vm.loadavg").start();
        String text = new String(process.getInputStream().readAllBytes()).trim();
        process.waitFor();
        // "{ 1.23 1.10 0.98 }" on macOS.
        var parts = text.replace("{", "").replace("}", "").trim().split("\\s+");
        return parts.length > 0 ? parts[0] : "";
    }
}
