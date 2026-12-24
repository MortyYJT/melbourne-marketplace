package com.melbournemarketplace.listing;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;

import org.junit.jupiter.api.Test;
import org.redisson.api.*;
import org.redisson.client.codec.StringCodec;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.*;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.*;

import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

class T3CacheExperimentIT {
    static final Path OUT =
            Path.of(System.getProperty("t3.output", "../docs/experiments/results/t3-cache"));
    static final int KEYS = Integer.getInteger("t3.keys", 128), CLIENTS = 8;
    static final UUID OWNER = UUID.fromString("01950000-0000-7000-8000-000000000001");

    record Read(
            String run,
            int client,
            UUID id,
            long version,
            long start,
            long end,
            long nanos,
            boolean l1,
            boolean l2,
            boolean shared) {}

    record Write(UUID id, long version, long commit) {}

    static class Node implements AutoCloseable {
        final ConfigurableApplicationContext context;
        final ListingService service;
        final ListingDetailCache cache;
        final T3Support.Stats stats;
        final JdbcTemplate jdbc;
        final RedissonClient redis;
        final TransactionTemplate tx;

        Node(String group, PostgreSQLContainer<?> pg, int redisPort, int n) {
            context =
                    new SpringApplicationBuilder(ListingApplication.class, T3Support.Config.class)
                            .properties(
                                    Map.of(
                                            "server.port",
                                            "0",
                                            "spring.datasource.url",
                                            pg.getJdbcUrl(),
                                            "spring.datasource.username",
                                            pg.getUsername(),
                                            "spring.datasource.password",
                                            pg.getPassword(),
                                            "marketplace.redis.address",
                                            "redis://127.0.0.1:" + redisPort,
                                            "t3.group",
                                            group,
                                            "t3.variant",
                                            Boolean.toString(!group.equals("E")),
                                            "spring.jmx.enabled",
                                            "false",
                                            "logging.level.root",
                                            "ERROR",
                                            "spring.main.banner-mode",
                                            "off"))
                            .run(
                                    "--server.address=127.0.0.1",
                                    "--server.port=0",
                                    "--spring.datasource.url=" + pg.getJdbcUrl(),
                                    "--spring.datasource.username=" + pg.getUsername(),
                                    "--spring.datasource.password=" + pg.getPassword(),
                                    "--marketplace.redis.address=redis://127.0.0.1:" + redisPort);
            service = context.getBean(ListingService.class);
            cache = context.getBean(ListingDetailCache.class);
            stats = context.getBean(T3Support.Stats.class);
            jdbc = context.getBean(JdbcTemplate.class);
            redis = context.getBean(RedissonClient.class);
            tx = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        }

        @SuppressWarnings("unchecked")
        Cache<UUID, Object> local() {
            Object target = AopTestUtils.getUltimateTargetObject(cache);
            return (Cache<UUID, Object>)
                    (target instanceof T3Support.Variant v
                            ? v.l1
                            : ReflectionTestUtils.getField(target, "local"));
        }

        boolean completed(UUID id) {
            Object slot = local().getIfPresent(id);
            if (slot == null) return false;
            return cache instanceof T3Support.Variant
                    || ((CompletableFuture<?>) ReflectionTestUtils.getField(slot, "value"))
                            .isDone();
        }

        Read read(String run, int client, UUID id) {
            long start = System.currentTimeMillis(), nano = System.nanoTime();
            boolean before = completed(id);
            stats.trace.set(new T3Support.Trace());
            Listing result = service.get(id, null);
            var trace = stats.trace.get();
            return new Read(
                    run,
                    client,
                    id,
                    Long.parseLong(result.title().substring(2)),
                    start,
                    System.currentTimeMillis(),
                    System.nanoTime() - nano,
                    before && trace.db == 0 && trace.gets == 0,
                    trace.hits > 0,
                    !before && trace.db == 0 && trace.gets == 0);
        }

        Write write(UUID id) {
            long version =
                    tx.execute(
                            status -> {
                                long v =
                                        jdbc.queryForObject(
                                                "UPDATE listings SET title='r-'||(read_version+1)"
                                                        + " WHERE id=? RETURNING read_version",
                                                Long.class,
                                                id);
                                cache.evictAfterCommit(id, v);
                                return v;
                            });
            Instant committed =
                    jdbc.queryForObject(
                            "SELECT pg_xact_commit_timestamp(xmin) FROM listings WHERE id=?",
                            (rs, row) -> rs.getTimestamp(1).toInstant(),
                            id);
            return new Write(id, version, committed.toEpochMilli());
        }

        void dropSignals() {
            Object target = AopTestUtils.getUltimateTargetObject(cache);
            if (target instanceof T3Support.Variant v) {
                v.dropSignals = true;
                return;
            }
            Integer listener = (Integer) ReflectionTestUtils.getField(target, "messageListener");
            if (listener == null) throw new IllegalStateException("Subscriber was not ready");
            redis.getTopic(ListingDetailCache.CHANNEL, StringCodec.INSTANCE)
                    .removeListener(listener);
        }

        void restoreSignals() {
            Object target = AopTestUtils.getUltimateTargetObject(cache);
            if (target instanceof T3Support.Variant v) {
                v.dropSignals = false;
                return;
            }
            int id =
                    redis.getTopic(ListingDetailCache.CHANNEL, StringCodec.INSTANCE)
                            .addListener(
                                    String.class,
                                    (channel, message) -> {
                                        try {
                                            local().invalidate(
                                                            UUID.fromString(
                                                                    context.getBean(
                                                                                    ObjectMapper
                                                                                            .class)
                                                                            .readTree(message)
                                                                            .path("listingId")
                                                                            .asText()));
                                        } catch (java.io.IOException e) {
                                            throw new IllegalStateException(e);
                                        }
                                    });
            ReflectionTestUtils.setField(target, "messageListener", id);
        }

        public void close() {
            context.close();
        }
    }

    @Test
    void compareGroupsAndFaults() throws Exception {
        Files.createDirectories(OUT);
        try (var pg =
                        new PostgreSQLContainer<>("postgres:17")
                                .withCommand("postgres", "-c", "track_commit_timestamp=on")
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
            try (var connection =
                            java.sql.DriverManager.getConnection(
                                    pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
                    var statement = connection.createStatement()) {
                long before = System.currentTimeMillis();
                try (var result =
                        statement.executeQuery(
                                "SELECT floor(extract(epoch from"
                                    + " clock_timestamp())*1000)::bigint")) {
                    result.next();
                    long clock = result.getLong(1);
                    long after = System.currentTimeMillis();
                    Files.writeString(
                            OUT.resolve("clock.txt"),
                            "host_before_ms="
                                    + before
                                    + "\npg_clock_ms="
                                    + clock
                                    + "\nhost_after_ms="
                                    + after
                                    + "\npg_minus_host_offset_bracket_ms=["
                                    + (clock - after)
                                    + ","
                                    + (clock - before)
                                    + "]\n"
                                    + "method=one JDBC setup clock probe; not continuous"
                                    + " clock-drift monitoring\n");
                }
            }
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
                            + "\nprocessors="
                            + Runtime.getRuntime().availableProcessors()
                            + "\nmax_heap_bytes="
                            + Runtime.getRuntime().maxMemory()
                            + "\n"
                            + "layout=two independent Listing Spring/Tomcat contexts, one JVM;"
                            + " service-layer calls, no HTTP/JWT load\n"
                            + "PG cap=512MiB; Redis cap=16MiB/maxmemory8mb/allkeys-lru; client JVM"
                            + " heap=768MiB shared\n"
                            + "keys="
                            + KEYS
                            + " clients=8 read_cap_rps=200 write_target_rps=10"
                            + " zipf_exponent=1.2\n");
            Files.writeString(
                    OUT.resolve("environment.txt"),
                    "postgres="
                            + pg.execInContainer("postgres", "--version").getStdout().trim()
                            + "\nredis="
                            + redis.execInContainer("redis-server", "--version").getStdout().trim()
                            + "\n",
                    StandardOpenOption.APPEND);
            Files.writeString(
                    OUT.resolve("measurements.csv"),
                    "run,group,distribution,fault,repeat,reads,l1_hits,l2_hits,shared,selects,redis_commands,p50_ms,p95_ms,p99_ms,throughput_rps,select_peak_1s,stale_reads,max_stale_ms,max_postcommit_stale_ms,regressions_over_7s,postcommit_regressions_over_7s,precommit_late_reads,errors,writes\n");
            Files.writeString(
                    OUT.resolve("reads.csv"),
                    "run,client,id,version,start_ms,end_ms,latency_ns,l1,l2,shared\n");
            Files.writeString(OUT.resolve("writes.csv"), "run,id,version,pg_commit_ms\n");
            Files.writeString(
                    OUT.resolve("key-writes.csv"), "group,node,patch_db_guard,archive_db_guard\n");
            for (String group : System.getProperty("t3.groups", "A,B,C,D,E").split(",")) {
                try (var a = new Node(group, pg, redis.getMappedPort(6379), 0);
                        var b = new Node(group, pg, redis.getMappedPort(6379), 1)) {
                    var nodes = new Node[] {a, b};
                    for (String distribution : List.of("uniform", "zipf")) {
                        for (String fault :
                                System.getProperty(
                                                "t3.faults",
                                                "baseline,backfill,lost-invalidation,avalanche,redis-paused")
                                        .split(",")) {
                            int repetitions =
                                    fault.equals("baseline")
                                            ? Integer.getInteger("t3.repeats", 2)
                                            : 1;
                            for (int repeat = 1; repeat <= repetitions; repeat++)
                                run(group, distribution, fault, repeat, nodes, redis);
                        }
                    }
                    keyWrites(group, nodes);
                    if (group.equals("D")) T3Comparisons.hotRebuild(nodes, OUT);
                    if (group.equals("E")) T3Comparisons.negativePlacement(nodes, OUT);
                }
            }
        }
    }

    List<UUID> seed(Node[] nodes) {
        nodes[0].redis.getKeys().flushdb();
        for (var n : nodes) {
            n.local().invalidateAll();
            if (AopTestUtils.getUltimateTargetObject(n.cache) instanceof T3Support.Variant v)
                v.dropSignals = false;
        }
        nodes[0].jdbc.execute("TRUNCATE listings,inbox,idempotency_keys");
        var ids = new ArrayList<UUID>();
        for (int i = 0; i < KEYS; i++) {
            var id =
                    UUID.nameUUIDFromBytes(
                            ("t3-" + i).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            ids.add(id);
            nodes[0].jdbc.update(
                    "INSERT INTO"
                        + " listings(id,seller_id,title,description,category,condition,price_cents,image_refs,suburb,status,content_version,tradability_version,archived,created_at,updated_at)"
                        + " VALUES"
                        + " (?,?,'r-1',?,'furniture','GOOD',100,ARRAY['image'],'Carlton','AVAILABLE',1,1,false,now(),now())",
                    id,
                    OWNER,
                    "Synthetic description " + "desk ".repeat(100));
        }
        for (var node : nodes) for (var id : ids) node.read("warm", -1, id);
        // Let asynchronous subscriber acknowledgements settle before fault injection.
        if (!(nodes[0].cache instanceof T3Support.Variant))
            org.awaitility.Awaitility.await()
                    .atMost(Duration.ofSeconds(6))
                    .until(
                            () -> {
                                return Arrays.stream(nodes)
                                        .allMatch(
                                                n -> {
                                                    Object target =
                                                            AopTestUtils.getUltimateTargetObject(
                                                                    n.cache);
                                                    return Boolean.TRUE.equals(
                                                            ReflectionTestUtils.getField(
                                                                    target, "listenersInstalled"));
                                                });
                            });
        for (var n : nodes) n.stats.reset();
        return ids;
    }

    void run(
            String group,
            String distribution,
            String fault,
            int repeat,
            Node[] nodes,
            GenericContainer<?> redis)
            throws Exception {
        var ids = seed(nodes);
        String run = group + "-" + distribution + "-" + fault + "-" + repeat;
        var reads = new ConcurrentLinkedQueue<Read>();
        var writes = new ConcurrentLinkedQueue<Write>();
        var errors = new AtomicLong();
        var stop = new AtomicBoolean();
        var randomSeed = 1000L + repeat;
        int seconds =
                fault.equals("baseline")
                        ? Integer.getInteger("t3.seconds", 6)
                        : fault.equals("backfill") ? 14 : 12;
        long redisBefore = commands(redis), started = System.nanoTime();
        try (var pool = Executors.newFixedThreadPool(11)) {
            Future<?> held = null;
            if (fault.equals("backfill")) {
                for (var n : nodes) n.local().invalidateAll();
                nodes[0].redis.getKeys().flushdb();
                var stats = nodes[0].stats;
                stats.heldId = ids.getFirst();
                stats.loaded = new CountDownLatch(1);
                stats.release = new CountDownLatch(1);
                stats.holdOnce.set(true);
                held = pool.submit(() -> reads.add(nodes[0].read(run, 0, ids.getFirst())));
                assertThat(stats.loaded.await(3, TimeUnit.SECONDS)).isTrue();
                writes.add(nodes[1].write(ids.getFirst()));
            }
            if (fault.equals("lost-invalidation")) nodes[0].dropSignals();
            var jobs = new ArrayList<Future<?>>();
            for (int client = 0; client < CLIENTS; client++) {
                final int c = client;
                var rng = new Random(randomSeed + c);
                double[] cdf = cdf(ids.size());
                jobs.add(
                        pool.submit(
                                () -> {
                                    long seq = 0;
                                    while (!stop.get()) {
                                        long begin = System.nanoTime();
                                        int index =
                                                distribution.equals("uniform")
                                                        ? rng.nextInt(ids.size())
                                                        : sample(rng.nextDouble(), cdf);
                                        try {
                                            reads.add(
                                                    nodes[(int) (seq++ % 2)].read(
                                                            run, c, ids.get(index)));
                                        } catch (RuntimeException e) {
                                            errors.incrementAndGet();
                                        }
                                        long sleep = 40_000_000 - (System.nanoTime() - begin);
                                        if (sleep > 0)
                                            java.util.concurrent.locks.LockSupport.parkNanos(sleep);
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
                                        writes.add(
                                                nodes[next % 2].write(
                                                        ids.get(
                                                                1
                                                                        + (next++
                                                                                % Math.min(
                                                                                        16,
                                                                                        KEYS
                                                                                                - 1)))));
                                    } catch (RuntimeException e) {
                                        errors.incrementAndGet();
                                    }
                                    long sleep = 100_000_000 - (System.nanoTime() - begin);
                                    if (sleep > 0)
                                        java.util.concurrent.locks.LockSupport.parkNanos(sleep);
                                }
                            }));
            Thread.sleep(2000);
            if (fault.equals("avalanche")) {
                for (var n : nodes) n.local().invalidateAll();
                nodes[0].redis.getKeys().flushdb();
            }
            if (fault.equals("redis-paused")) {
                redis.getDockerClient().pauseContainerCmd(redis.getContainerId()).exec();
                try {
                    Thread.sleep(2000);
                } finally {
                    redis.getDockerClient().unpauseContainerCmd(redis.getContainerId()).exec();
                }
            }
            if (fault.equals("backfill")) {
                // A fresh request observes v2 while the older request is held. It shares client 0
                // deliberately.
                reads.add(nodes[1].read(run, 0, ids.getFirst()));
                while (System.nanoTime() - started < TimeUnit.SECONDS.toNanos(8)) Thread.sleep(20);
                nodes[0].stats.release.countDown();
            }
            while (System.nanoTime() - started < TimeUnit.SECONDS.toNanos(seconds))
                Thread.sleep(20);
            stop.set(true);
            for (var job : jobs) job.get(5, TimeUnit.SECONDS);
            if (held != null) held.get(5, TimeUnit.SECONDS);
        } finally {
            stop.set(true);
            nodes[0].stats.release.countDown();
        }
        long elapsed = System.nanoTime() - started, ops = commands(redis) - redisBefore - 1;
        measure(
                run,
                group,
                distribution,
                fault,
                repeat,
                reads,
                writes,
                nodes,
                ops,
                elapsed,
                errors.get());
        if (fault.equals("lost-invalidation")) nodes[0].restoreSignals();
    }

    long commands(GenericContainer<?> redis) throws Exception {
        String info = redis.execInContainer("redis-cli", "INFO", "stats").getStdout();
        return Long.parseLong(
                info.lines()
                        .filter(s -> s.startsWith("total_commands_processed:"))
                        .findFirst()
                        .orElseThrow()
                        .split(":")[1]
                        .trim());
    }

    double[] cdf(int n) {
        double sum = 0;
        var c = new double[n];
        for (int i = 0; i < n; i++) {
            sum += 1 / Math.pow(i + 1, 1.2);
            c[i] = sum;
        }
        for (int i = 0; i < n; i++) c[i] /= sum;
        return c;
    }

    int sample(double p, double[] c) {
        int i = Arrays.binarySearch(c, p);
        return i < 0 ? -i - 1 : i;
    }

    void measure(
            String run,
            String group,
            String distribution,
            String fault,
            int repeat,
            Collection<Read> input,
            Collection<Write> writes,
            Node[] nodes,
            long ops,
            long elapsed,
            long errors)
            throws Exception {
        var reads = input.stream().sorted(Comparator.comparingLong(Read::end)).toList();
        var history = new HashMap<UUID, TreeMap<Long, Long>>();
        for (var w : writes)
            history.computeIfAbsent(w.id(), id -> new TreeMap<>()).put(w.version(), w.commit());
        long stale = 0, max = 0, post = 0, regressions = 0, postRegressions = 0, late = 0;
        var seen = new HashMap<String, Long>();
        for (var r : reads) {
            var versions = history.get(r.id());
            var missing = versions == null ? null : versions.higherEntry(r.version());
            long window = missing == null ? 0 : Math.max(0, r.end() - missing.getValue());
            if (window > 0) {
                stale++;
                max = Math.max(max, window);
                if (r.start() >= missing.getValue()) post = Math.max(post, window);
                else if (window > 7000) late++;
            }
            String client = r.client() + ":" + r.id();
            long previous = seen.getOrDefault(client, 0L);
            if (r.version() < previous && window > 7000) {
                regressions++;
                if (r.start() >= missing.getValue()) postRegressions++;
            }
            seen.put(client, Math.max(previous, r.version()));
        }
        long[] latency = reads.stream().mapToLong(Read::nanos).sorted().toArray();
        long selects = Arrays.stream(nodes).mapToLong(n -> n.stats.selects.get()).sum();
        var peak = new HashMap<Long, Long>();
        for (var n : nodes)
            n.stats.selectSeconds.forEach((s, v) -> peak.merge(s, v.get(), Long::sum));
        String row =
                String.format(
                        Locale.ROOT,
                        "%s,%s,%s,%s,%d,%d,%d,%d,%d,%d,%d,%.3f,%.3f,%.3f,%.2f,%d,%d,%d,%d,%d,%d,%d,%d,%d%n",
                        run,
                        group,
                        distribution,
                        fault,
                        repeat,
                        reads.size(),
                        reads.stream().filter(Read::l1).count(),
                        reads.stream().filter(Read::l2).count(),
                        reads.stream().filter(Read::shared).count(),
                        selects,
                        ops,
                        percentile(latency, .5),
                        percentile(latency, .95),
                        percentile(latency, .99),
                        reads.size() * 1e9 / elapsed,
                        peak.values().stream().mapToLong(Long::longValue).max().orElse(0),
                        stale,
                        max,
                        post,
                        regressions,
                        postRegressions,
                        late,
                        errors,
                        writes.size());
        Files.writeString(OUT.resolve("measurements.csv"), row, StandardOpenOption.APPEND);
        try (var out =
                Files.newBufferedWriter(OUT.resolve("reads.csv"), StandardOpenOption.APPEND)) {
            for (var r : reads)
                out.write(
                        r.run()
                                + ","
                                + r.client()
                                + ","
                                + r.id()
                                + ","
                                + r.version()
                                + ","
                                + r.start()
                                + ","
                                + r.end()
                                + ","
                                + r.nanos()
                                + ","
                                + r.l1()
                                + ","
                                + r.l2()
                                + ","
                                + r.shared()
                                + "\n");
        }
        try (var out =
                Files.newBufferedWriter(OUT.resolve("writes.csv"), StandardOpenOption.APPEND)) {
            for (var w : writes)
                out.write(run + "," + w.id() + "," + w.version() + "," + w.commit() + "\n");
        }
        System.out.print("T3 " + row);
        assertThat(errors).as(run + " request/write errors").isZero();
    }

    double percentile(long[] values, double p) {
        return values[Math.min(values.length - 1, (int) Math.ceil(values.length * p) - 1)] / 1e6;
    }

    void keyWrites(String group, Node[] nodes) throws Exception {
        for (int i = 0; i < nodes.length; i++) {
            var n = nodes[i];
            var id = UUID.randomUUID();
            n.jdbc.update(
                    "INSERT INTO"
                        + " listings(id,seller_id,title,description,category,condition,price_cents,image_refs,suburb,status,content_version,tradability_version,archived,created_at,updated_at)"
                        + " VALUES (?,?,'r-1','Key write"
                        + " probe','furniture','GOOD',100,ARRAY['image'],'Carlton','AVAILABLE',1,1,false,now(),now())",
                    id,
                    OWNER);
            n.read("key-probe", -2, id);
            n.jdbc.update(
                    "UPDATE listings SET"
                        + " status='RESERVED',tradability_version=2,title='r-'||(read_version+1)"
                        + " WHERE id=?",
                    id);
            var patch = new ListingPatch();
            patch.expectedContentVersion = 1L;
            patch.title = "must not apply";
            assertThatThrownBy(() -> n.service.patch(id, OWNER, patch))
                    .isInstanceOf(com.melbournemarketplace.common.BusinessException.class)
                    .hasMessageContaining("reserved");
            assertThatThrownBy(() -> n.service.archive(id, OWNER, 1))
                    .isInstanceOf(com.melbournemarketplace.common.BusinessException.class)
                    .hasMessageContaining("reserved");
            assertThat(
                            n.jdbc.queryForObject(
                                    "SELECT status FROM listings WHERE id=?", String.class, id))
                    .isEqualTo("RESERVED");
            Files.writeString(
                    OUT.resolve("key-writes.csv"),
                    group + "," + i + ",PASS,PASS\n",
                    StandardOpenOption.APPEND);
        }
    }
}
