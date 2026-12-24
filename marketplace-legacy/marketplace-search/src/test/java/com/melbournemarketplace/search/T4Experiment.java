package com.melbournemarketplace.search;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

import co.elastic.clients.elasticsearch.ElasticsearchClient;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.*;

import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.*;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterUtils;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.*;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.utility.MountableFile;

import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.zip.GZIPOutputStream;

import javax.sql.DataSource;

/** Opt-in only: the ordinary Surefire patterns never select this class. */
@SpringBootTest(
        properties = {"logging.level.io.debezium=WARN", "logging.level.org.apache.kafka=WARN"})
@ActiveProfiles("pg-baseline")
@Import(T4Experiment.Pool.class)
@Testcontainers
class T4Experiment {
    // Dedicated Docker VM CPUs instead of a CFS quota: a 2-CPU quota throttles bursts in 100 ms
    // periods, which dominated the tail of the first run.
    static final String PG_CPUS = "2,3", ES_CPUS = "4,5";
    static final int SOLO_SAMPLES = 60;
    // Re-measurement knobs; the defaults reproduce the original T4 run.
    static final int PG_MEMORY_MIB = Integer.getInteger("t4.pgMemoryMiB", 768);
    static final String PG_SHARED_BUFFERS = System.getProperty("t4.pgSharedBuffers", "128MB"),
            PG_EFFECTIVE_CACHE_SIZE = System.getProperty("t4.pgEffectiveCacheSize", "");

    static String[] pgCommand() {
        var command =
                new ArrayList<>(
                        List.of(
                                "postgres",
                                "-c",
                                "wal_level=logical",
                                "-c",
                                "max_replication_slots=2",
                                "-c",
                                "max_wal_senders=2",
                                "-c",
                                "max_slot_wal_keep_size=1GB",
                                "-c",
                                "track_commit_timestamp=on",
                                "-c",
                                "shared_buffers=" + PG_SHARED_BUFFERS));
        if (!PG_EFFECTIVE_CACHE_SIZE.isBlank())
            command.addAll(List.of("-c", "effective_cache_size=" + PG_EFFECTIVE_CACHE_SIZE));
        return command.toArray(String[]::new);
    }

    @Container
    static final PostgreSQLContainer<?> PG =
            new PostgreSQLContainer<>("postgres:17")
                    .withDatabaseName("listing_db")
                    .withCommand(pgCommand())
                    .withLabel("marketplace.experiment", "t4")
                    // Docker's 64 MiB /dev/shm ran out of parallel-query DSM at 1M rows.
                    .withSharedMemorySize(256L * 1024 * 1024)
                    .withCreateContainerCmdModifier(
                            c ->
                                    c.getHostConfig()
                                            .withMemory(PG_MEMORY_MIB * 1024L * 1024)
                                            .withCpusetCpus(PG_CPUS));

    @Container
    static final ElasticsearchContainer ES =
            new ElasticsearchContainer("docker.elastic.co/elasticsearch/elasticsearch:8.17.4")
                    .withEnv("xpack.security.enabled", "false")
                    .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m -XX:ActiveProcessorCount=2")
                    .withLabel("marketplace.experiment", "t4")
                    .withCreateContainerCmdModifier(
                            c ->
                                    c.getHostConfig()
                                            .withMemory(1280L * 1024 * 1024)
                                            .withCpusetCpus(ES_CPUS));

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        r.add("marketplace.search.es-uri", ES::getHttpHostAddress);
        r.add("marketplace.baseline.url", PG::getJdbcUrl);
        r.add("marketplace.baseline.username", () -> "listing_search_baseline");
        r.add("marketplace.baseline.password", () -> "t4-reader");
    }

    @TestConfiguration
    static class Pool {
        @Bean
        @Primary
        DataSource experimentPool(Environment env) {
            var config = new HikariConfig();
            config.setJdbcUrl(env.getProperty("marketplace.baseline.url"));
            config.setUsername("listing_search_baseline");
            config.setPassword("t4-reader");
            config.setMaximumPoolSize(Integer.getInteger("t4.concurrency", 8));
            config.setMinimumIdle(config.getMaximumPoolSize());
            config.setReadOnly(true);
            config.setPoolName("t4-indexed-baseline");
            return new HikariDataSource(config);
        }
    }

    static JdbcTemplate admin;

    @BeforeAll
    static void setup() throws Exception {
        admin =
                new JdbcTemplate(
                        new DriverManagerDataSource(
                                PG.getJdbcUrl(), PG.getUsername(), PG.getPassword()));
        PG.copyFileToContainer(
                MountableFile.forHostPath(
                        Path.of("../marketplace-listing/src/main/resources/db/migration")),
                "/tmp/migrations");
        check(
                PG.execInContainer(
                        "sh",
                        "-c",
                        "for f in /tmp/migrations/V*.sql; do psql -U \"$1\" -d listing_db -v"
                                + " ON_ERROR_STOP=1 -f \"$f\" || exit $?; done",
                        "migrate",
                        PG.getUsername()));
        for (String file : List.of("pg-baseline.sql", "cdc-setup.sql")) {
            PG.copyFileToContainer(
                    MountableFile.forHostPath(Path.of("../../infrastructure/search/" + file)),
                    "/tmp/" + file);
            check(
                    PG.execInContainer(
                            "env",
                            "BASELINE_PASSWORD=t4-reader",
                            "CDC_PASSWORD=t4-cdc",
                            "psql",
                            "-U",
                            PG.getUsername(),
                            "-d",
                            "listing_db",
                            "-v",
                            "ON_ERROR_STOP=1",
                            "-f",
                            "/tmp/" + file));
        }
        for (String line :
                Files.readAllLines(Path.of("src/main/resources/search/suburb-centroids-v1.csv"))
                        .subList(1, 7)) {
            var row = line.split(",");
            admin.update(
                    "INSERT INTO baseline_suburb_centroids VALUES (?,?,?)",
                    row[0],
                    Double.parseDouble(row[1]),
                    Double.parseDouble(row[2]));
        }
    }

    static void check(org.testcontainers.containers.Container.ExecResult result) {
        assertThat(result.getExitCode()).as(result.getStderr()).isZero();
    }

    @Autowired ObjectMapper json;
    @Autowired ElasticsearchClient es;
    @Autowired RestClient rest;
    @Autowired SearchIndex indices;
    @Autowired CdcSnapshotMapper mapper;
    @Autowired ElasticsearchSearch search;
    @Autowired PgBaseline pg;
    @Autowired CursorCodec cursors;
    @Autowired org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate baselineJdbc;
    @TempDir Path state;
    Path output;
    CdcRuntime runtime;
    CdcSettings current;
    T4Resources resources;
    // Empty = the original fixed run list (pg, es, pg-serial). Otherwise any of pg, pg-custom, es.
    static final List<String> RUNS =
            Arrays.stream(System.getProperty("t4.runs", "").split(","))
                    .filter(s -> !s.isBlank())
                    .toList();
    static final int REPEATS = Integer.getInteger("t4.repeats", 1);
    // Test-only cube/earthdistance GiST index and a geo query that can use it (run pg-geo*).
    static final boolean GEO_INDEX = Boolean.parseBoolean(System.getProperty("t4.geoIndex", "false"));
    static final boolean SOLO = Boolean.parseBoolean(System.getProperty("t4.solo", "true")),
            VISIBILITY = Boolean.parseBoolean(System.getProperty("t4.visibility", "true"));
    final int concurrency = Integer.getInteger("t4.concurrency", 8),
            seconds = Integer.getInteger("t4.seconds", 20),
            publishSamples = Integer.getInteger("t4.publishSamples", 60);

    record Case(String name, SearchQuery query) {}

    List<Case> cases() {
        return List.of(
                new Case(
                        "text-newest",
                        query(
                                "garden chair",
                                "furniture",
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                SearchQuery.Sort.NEWEST)),
                new Case(
                        "filters-newest",
                        query(
                                "desk",
                                "furniture",
                                1000L,
                                25000L,
                                SearchQuery.Condition.GOOD,
                                SearchQuery.Status.AVAILABLE,
                                null,
                                null,
                                SearchQuery.Sort.NEWEST)),
                new Case(
                        "geo-distance",
                        query(
                                "bicycle",
                                "sports",
                                null,
                                null,
                                null,
                                SearchQuery.Status.AVAILABLE,
                                "Carlton",
                                5.0,
                                SearchQuery.Sort.DISTANCE)));
    }

    SearchQuery query(
            String q,
            String category,
            Long min,
            Long max,
            SearchQuery.Condition condition,
            SearchQuery.Status status,
            String suburb,
            Double radius,
            SearchQuery.Sort sort) {
        return new SearchQuery(
                q, category, min, max, condition, status, suburb, radius, sort, 20, null);
    }

    static String id(long number) {
        String hex = String.format("%032x", number);
        return hex.substring(0, 8)
                + "-"
                + hex.substring(8, 12)
                + "-"
                + hex.substring(12, 16)
                + "-"
                + hex.substring(16, 20)
                + "-"
                + hex.substring(20);
    }

    CdcSettings generation() {
        return new CdcSettings(
                "g" + UUID.randomUUID().toString().replace("-", "").substring(0, 20),
                PG.getHost(),
                PG.getMappedPort(5432),
                "listing_db",
                "listing_search_cdc",
                "t4-cdc",
                state);
    }

    CdcRuntime follower(CdcSettings settings, RestClient client) {
        return new CdcRuntime(
                settings,
                new JdbcTemplate(
                        new DriverManagerDataSource(
                                settings.jdbcUrl(), settings.username(), settings.password())),
                indices,
                json,
                es,
                client,
                mapper,
                new CdcProgress());
    }

    void write(String file, Object value) throws Exception {
        Files.writeString(
                output.resolve(file),
                json.writerWithDefaultPrettyPrinter().writeValueAsString(value) + "\n");
    }

    void stage(String name) {
        if (resources.failure != null)
            throw new IllegalStateException("Resource observation failed", resources.failure);
        System.out.println("T4 phase: " + name);
        resources.phase.set(name);
    }

    @Test
    void runExperiment() throws Exception {
        output = Path.of(System.getProperty("t4.output", "../docs/experiments/results/t4-search"));
        Files.createDirectories(output);
        var environment = new LinkedHashMap<String, Object>();
        environment.put("java", System.getProperty("java.version"));
        environment.put(
                "os",
                System.getProperty("os.name")
                        + " "
                        + System.getProperty("os.version")
                        + " "
                        + System.getProperty("os.arch"));
        environment.put(
                "host",
                T4Resources.command(
                        "sysctl", "-n", "machdep.cpu.brand_string", "hw.memsize", "hw.logicalcpu"));
        environment.put(
                "docker",
                T4Resources.command(
                        "docker",
                        "info",
                        "--format",
                        "{{.ServerVersion}} {{.MemTotal}} {{.NCPU}}"));
        environment.put("pgVersion", admin.queryForObject("SELECT version()", String.class));
        environment.put("esVersion", es.info().version().number());
        environment.put("pgImageId", PG.getContainerInfo().getImageId());
        environment.put("esImageId", ES.getContainerInfo().getImageId());
        environment.put(
                "limits",
                Map.of(
                        "pgMiB",
                        PG_MEMORY_MIB,
                        "pgSharedBuffers",
                        admin.queryForObject("SHOW shared_buffers", String.class),
                        "pgEffectiveCacheSize",
                        admin.queryForObject("SHOW effective_cache_size", String.class),
                        "pgShmMiB",
                        256,
                        "esMiB",
                        1280,
                        "esHeapMiB",
                        512,
                        "pgCpuset",
                        PG_CPUS,
                        "esCpuset",
                        ES_CPUS,
                        "driverHeapMiB",
                        768,
                        "driverActiveProcessors",
                        4));
        environment.put(
                "coResidentContainersAtStart",
                T4Resources.command("docker", "ps", "--format", "{{.Names}} {{.Image}}"));
        environment.put("concurrency", concurrency);
        environment.put("measureSeconds", seconds);
        environment.put("publishSamples", publishSamples);
        environment.put(
                "publishJitter", "seed=20261203+rows; uniform 0..999ms after previous observation");
        environment.put("cache", "warm; no host/VM page-cache eviction");
        assertThat(baselineJdbc.getJdbcTemplate().getDataSource())
                .isInstanceOf(HikariDataSource.class);
        var clocks = new ArrayList<Object>();
        for (int i = 0; i < 10; i++) {
            Instant before = Instant.now();
            Instant db =
                    admin.queryForObject("SELECT clock_timestamp()", java.sql.Timestamp.class)
                            .toInstant();
            Instant after = Instant.now();
            long roundtrip = Duration.between(before, after).toNanos();
            clocks.add(
                    Map.of(
                            "rttNanos",
                            roundtrip,
                            "dbMinusHostMidpointNanos",
                            Duration.between(before.plusNanos(roundtrip / 2), db).toNanos()));
        }
        environment.put("clockProbes", clocks);
        write("environment.json", environment);
        try (var observer =
                new T4Resources(output, json, PG.getContainerId(), ES.getContainerId())) {
            resources = observer;
            current = generation();
            int previous = 0;
            try {
                for (String scaleText :
                        System.getProperty("t4.scales", "10000,100000,1000000").split(",")) {
                    int scale = Integer.parseInt(scaleText);
                    stage("seed-" + scale);
                    long began = System.nanoTime();
                    try {
                        seed(previous + 1, scale);
                        if (runtime == null) {
                            runtime = follower(current, rest);
                            runtime.start();
                            runtime.operations().awaitSnapshot(Duration.ofMinutes(3));
                            indices.activate(current.index());
                        }
                        sync();
                        admin.execute("VACUUM (ANALYZE) listings");
                        if (GEO_INDEX) geoIndex(scale);
                        stage("reconcile-" + scale);
                        var equal = runtime.operations().reconcile();
                        assertThat(equal.clean()).as(equal.toString()).isTrue();
                        write(
                                "seed-" + scale + ".json",
                                Map.of(
                                        "rows",
                                        scale,
                                        "elapsedSeconds",
                                        (System.nanoTime() - began) / 1e9,
                                        "wal",
                                        wal(),
                                        "storage",
                                        storage(),
                                        "reconciliation",
                                        Map.of(
                                                "missing",
                                                equal.missing().size(),
                                                "extra",
                                                equal.extra().size(),
                                                "changed",
                                                equal.changed().size())));
                        assertSemantics(scale);
                        plans(scale);
                        if (RUNS.isEmpty()) {
                            var order =
                                    scale == 100000 ? List.of("es", "pg") : List.of("pg", "es");
                            for (String backend : order) measure(scale, backend, "");
                            parallelWorkers(false);
                            measure(scale, "pg-serial", "");
                            parallelWorkers(true);
                        } else {
                            // Rotate the order per repeat so no variant always runs first.
                            for (int r = 0; r < REPEATS; r++) {
                                var order = new ArrayList<>(RUNS);
                                Collections.rotate(order, -r);
                                for (String run : order) {
                                    customPlans(run.equals("pg-custom") || run.equals("pg-geo-custom"));
                                    measure(scale, run, REPEATS > 1 ? "-r" + (r + 1) : "");
                                }
                            }
                            customPlans(false);
                        }
                        if (SOLO) solo(scale);
                        if (VISIBILITY) visibility(scale);
                        if (scale == 10000
                                && Boolean.parseBoolean(System.getProperty("t4.faults", "true")))
                            faults();
                        write(
                                "scale-" + scale + ".json",
                                Map.of(
                                        "status",
                                        "complete",
                                        "rows",
                                        scale,
                                        "storage",
                                        storage(),
                                        "wal",
                                        wal()));
                        previous = scale;
                    } catch (Exception | AssertionError failed) {
                        write(
                                "scale-" + scale + ".json",
                                Map.of(
                                        "status",
                                        "failed",
                                        "rows",
                                        scale,
                                        "reason",
                                        failed.toString(),
                                        "largestCompleted",
                                        previous,
                                        "pgState",
                                        PG.getDockerClient()
                                                .inspectContainerCmd(PG.getContainerId())
                                                .exec()
                                                .getState()
                                                .toString(),
                                        "esState",
                                        ES.getDockerClient()
                                                .inspectContainerCmd(ES.getContainerId())
                                                .exec()
                                                .getState()
                                                .toString()));
                        if (scale <= 100000) throw failed;
                        break;
                    }
                }
            } finally {
                if (runtime != null) runtime.close();
            }
        }
    }

    void seed(int first, int last) {
        for (int start = first; start <= last; start += 2000) {
            int end = Math.min(last, start + 1999);
            admin.update(
                    """
WITH source AS (SELECT i,
  (ARRAY['Garden chair','Study desk','Mountain bicycle','Garden table','Desk lamp','Road bicycle','Garden chair','Book shelf','Office chair','Laptop computer'])[i%%10+1] title,
  CASE WHEN i%%10 IN (2,5) THEN 'sports' WHEN i%%10 IN (4,9) THEN 'electronics' ELSE 'furniture' END category
  FROM generate_series(%d,%d) i)
INSERT INTO listings(id,seller_id,title,description,category,condition,price_cents,image_refs,suburb,status,content_version,tradability_version,archived,created_at,updated_at)
SELECT lpad(to_hex(i),32,'0')::uuid,'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid,title,
  title||' kept indoors for local collection. '||md5(i::text)||repeat(' Practical durable item with clear photographs.',4),category,
  (ARRAY['NEW','LIKE_NEW','GOOD','FAIR','POOR'])[(i/10)%%5+1],(i::bigint*137)%%50000+1000,
  ARRAY['demo/item.jpg'],(ARRAY['Carlton','Fitzroy','Brunswick','Melbourne','Southbank','Richmond'])[i%%6+1],
  CASE WHEN (i/50)%%20<16 THEN 'AVAILABLE' WHEN (i/50)%%20<18 THEN 'RESERVED' WHEN (i/50)%%20=18 THEN 'SOLD' ELSE 'OFFLINE' END,
  1,1,i%%37=0,'2026-12-01T00:00:00Z'::timestamptz+(i%%10000)*interval '1 second','2026-12-01T00:00:00Z'::timestamptz
FROM source
"""
                            .formatted(start, end));
            if (runtime != null && end % 20000 == 0) {
                int watermark = end - 10000;
                await().atMost(Duration.ofMinutes(2))
                        .until(
                                () -> {
                                    if (runtime.progress.failure != null)
                                        throw new IllegalStateException(
                                                "CDC failed during seed", runtime.progress.failure);
                                    return es.count(c -> c.index(current.index())).count()
                                            >= watermark;
                                });
            }
            if (end % 10000 == 0) System.out.println("T4 inserted " + end);
        }
    }

    void sync() throws Exception {
        runtime.operations().barrier(Duration.ofMinutes(3));
        indices.admin().refresh(r -> r.index(current.index()));
    }

    Map<String, Object> wal() {
        return admin.queryForMap(
                "SELECT"
                    + " active,wal_status::text,pg_wal_lsn_diff(pg_current_wal_lsn(),restart_lsn)::bigint"
                    + " retained_bytes,pg_wal_lsn_diff(pg_current_wal_lsn(),confirmed_flush_lsn)::bigint"
                    + " lag_bytes FROM pg_replication_slots WHERE slot_name=?",
                current.slot());
    }

    Map<String, Object> storage() throws Exception {
        var pgSize =
                admin.queryForMap(
                        "SELECT pg_total_relation_size('listings')"
                            + " total_bytes,pg_indexes_size('listings')"
                            + " index_bytes,pg_relation_size('listings_search_english') gin_bytes");
        var response =
                rest.performRequest(
                        new org.elasticsearch.client.Request(
                                "GET", "/" + current.index() + "/_stats/store,docs"));
        try (var input = response.getEntity().getContent()) {
            return Map.of("pg", pgSize, "es", json.readTree(input).path("_all").path("total"));
        }
    }

    SearchPage call(String backend, SearchQuery q) throws Exception {
        if (backend.equals("pg-geo"))
            return q.sort() == SearchQuery.Sort.DISTANCE ? geoSearch(q) : pg.search(q);
        if (backend.equals("pg")) return pg.search(q);
        var page = search.search(q);
        if (page.nextCursor() != null) {
            var next =
                    new SearchQuery(
                            q.q(),
                            q.category(),
                            q.minPriceCents(),
                            q.maxPriceCents(),
                            q.condition(),
                            q.status(),
                            q.originSuburb(),
                            q.radiusKm(),
                            q.sort(),
                            q.size(),
                            page.nextCursor());
            String pit = cursors.decode(next, "es").pit();
            es.closePointInTime(p -> p.id(pit));
        }
        return page;
    }

    SearchQuery withCursor(SearchQuery q, String token) {
        return new SearchQuery(
                q.q(),
                q.category(),
                q.minPriceCents(),
                q.maxPriceCents(),
                q.condition(),
                q.status(),
                q.originSuburb(),
                q.radiusKm(),
                q.sort(),
                q.size(),
                token);
    }

    void assertSemantics(int scale) throws Exception {
        var proofs = new ArrayList<Object>();
        for (var c : cases()) {
            var pgIds = new ArrayList<String>();
            var esIds = new ArrayList<String>();
            SearchPage pgPage = null, esPage = null;
            try {
                for (int page = 0; page < 3; page++) {
                    pgPage =
                            pg.search(
                                    withCursor(
                                            c.query(),
                                            pgPage == null ? null : pgPage.nextCursor()));
                    esPage =
                            search.search(
                                    withCursor(
                                            c.query(),
                                            esPage == null ? null : esPage.nextCursor()));
                    pgIds.addAll(pgPage.items().stream().map(SearchPage.Item::id).toList());
                    esIds.addAll(esPage.items().stream().map(SearchPage.Item::id).toList());
                    assertThat(pgIds).isNotEmpty().isEqualTo(esIds);
                    if (pgPage.nextCursor() == null || esPage.nextCursor() == null) break;
                }
            } finally {
                if (esPage != null && esPage.nextCursor() != null) {
                    String pit =
                            cursors.decode(withCursor(c.query(), esPage.nextCursor()), "es").pit();
                    es.closePointInTime(p -> p.id(pit));
                }
            }
            proofs.add(
                    Map.of(
                            "query",
                            c.name(),
                            "parameters",
                            c.query(),
                            "pgIds",
                            pgIds,
                            "esIds",
                            esIds));
        }
        write("semantics-" + scale + ".json", proofs);
    }

    HikariDataSource pool() {
        return (HikariDataSource) baselineJdbc.getJdbcTemplate().getDataSource();
    }

    /** Role-level switch picked up by fresh pool connections; the pool is evicted per run. */
    void parallelWorkers(boolean enabled) {
        admin.execute(
                "ALTER ROLE listing_search_baseline "
                        + (enabled ? "RESET" : "SET")
                        + " max_parallel_workers_per_gather"
                        + (enabled ? "" : "=0"));
        pool().getHikariPoolMXBean().softEvictConnections();
    }

    /** Role-level plan cache switch, picked up by fresh pool connections like parallelWorkers. */
    void customPlans(boolean forced) {
        admin.execute(
                "ALTER ROLE listing_search_baseline "
                        + (forced ? "SET plan_cache_mode=force_custom_plan" : "RESET plan_cache_mode"));
        pool().getHikariPoolMXBean().softEvictConnections();
    }

    /** Per-session pg_prepared_statements: which plan type each pooled connection executed. */
    Map<String, Object> preparedPlans() throws Exception {
        var held = new ArrayList<java.sql.Connection>();
        var totals = new TreeMap<String, Map<String, Long>>();
        var parallel = new TreeSet<String>();
        try {
            for (int i = 0; i < concurrency; i++) held.add(pool().getConnection());
            for (var connection : held) {
                try (var sql = connection.createStatement();
                        var rows =
                                sql.executeQuery(
                                        "SELECT statement,generic_plans,custom_plans,"
                                                + " current_setting("
                                                + "'max_parallel_workers_per_gather')"
                                                + " FROM pg_prepared_statements"
                                                + " WHERE statement LIKE '%FROM listings l%'")) {
                    while (rows.next()) {
                        String text = rows.getString(1);
                        String name =
                                text.contains("radians") || text.contains("t4_suburb_earth")
                                        ? "geo-distance"
                                        : text.contains("price_cents>=")
                                                ? "filters-newest"
                                                : "text-newest";
                        var counts =
                                totals.computeIfAbsent(
                                        name,
                                        n -> new TreeMap<>(Map.of("generic", 0L, "custom", 0L)));
                        counts.merge("generic", rows.getLong(2), Long::sum);
                        counts.merge("custom", rows.getLong(3), Long::sum);
                        parallel.add(rows.getString(4));
                    }
                }
            }
        } finally {
            for (var connection : held) connection.close();
        }
        return Map.of("byQuery", totals, "maxParallelWorkersPerGather", parallel);
    }

    void measure(int scale, String run, String suffix) throws Exception {
        String backend = run.startsWith("pg-geo") ? "pg-geo" : run.startsWith("pg") ? "pg" : "es";
        if (!backend.equals("es")) pool().getHikariPoolMXBean().softEvictConnections();
        stage("warm-" + run + "-" + scale);
        long warm = System.nanoTime() + Duration.ofSeconds(Math.min(5, seconds)).toNanos();
        int w = 0;
        while (System.nanoTime() < warm) call(backend, cases().get(w++ % cases().size()).query());
        stage("query-" + run + "-" + scale);
        var samples = new ConcurrentHashMap<String, List<Long>>();
        for (var c : cases())
            samples.put(c.name(), Collections.synchronizedList(new ArrayList<>()));
        var sequence = new AtomicInteger();
        var errors = new AtomicInteger();
        var firstError = new AtomicReference<Exception>();
        var cpuBefore = resources.cpuStat();
        Instant startedAt = Instant.now();
        long start = System.nanoTime(), end = start + Duration.ofSeconds(seconds).toNanos();
        try (var raw =
                        new BufferedWriter(
                                new OutputStreamWriter(
                                        new GZIPOutputStream(
                                                Files.newOutputStream(
                                                        output.resolve(
                                                                "query-" + run + "-" + scale
                                                                        + suffix
                                                                        + ".csv.gz"))),
                                        java.nio.charset.StandardCharsets.UTF_8));
                var workers = Executors.newFixedThreadPool(concurrency)) {
            raw.write("sequence,query,latencyNanos,success,items\n");
            var tasks = new ArrayList<Future<?>>();
            for (int t = 0; t < concurrency; t++)
                tasks.add(
                        workers.submit(
                                () -> {
                                    while (System.nanoTime() < end) {
                                        int number = sequence.getAndIncrement();
                                        var c = cases().get(number % cases().size());
                                        long begin = System.nanoTime();
                                        boolean success = true;
                                        int count = 0;
                                        try {
                                            count = call(backend, c.query()).items().size();
                                        } catch (Exception failed) {
                                            success = false;
                                            errors.incrementAndGet();
                                            firstError.compareAndSet(null, failed);
                                        }
                                        long took = System.nanoTime() - begin;
                                        if (success) samples.get(c.name()).add(took);
                                        try {
                                            synchronized (raw) {
                                                raw.write(
                                                        number + "," + c.name() + "," + took + ","
                                                                + success + "," + count + "\n");
                                            }
                                        } catch (IOException e) {
                                            throw new UncheckedIOException(e);
                                        }
                                    }
                                }));
            for (var task : tasks) task.get();
        }
        long elapsed = System.nanoTime() - start;
        Instant endedAt = Instant.now();
        var cpuAfter = resources.cpuStat();
        var all = new ArrayList<Long>();
        var summaries = new LinkedHashMap<String, Object>();
        for (var entry : samples.entrySet()) {
            all.addAll(entry.getValue());
            summaries.put(entry.getKey(), T4Stats.summarize(entry.getValue(), elapsed));
        }
        var result = new LinkedHashMap<String, Object>();
        result.put("startedAt", startedAt.toString());
        result.put("endedAt", endedAt.toString());
        result.put("run", run);
        result.put("backend", backend);
        result.put("rows", scale);
        result.put("concurrency", concurrency);
        result.put("planCacheMode", run.equals("pg-custom") ? "force_custom_plan" : "auto");
        result.put("errors", errors.get());
        result.put("firstError", firstError.get() == null ? "" : firstError.get().toString());
        result.put("overall", T4Stats.summarize(all, elapsed));
        result.put("queries", summaries);
        result.put("cpuStat", Map.of("before", cpuBefore, "after", cpuAfter));
        if (!backend.equals("es")) result.put("preparedPlans", preparedPlans());
        write("query-" + run + "-" + scale + suffix + ".json", result);
        assertThat(errors.get()).isZero();
    }

    /** Single-client latency per case: intrinsic cost without closed-loop queueing. */
    void solo(int scale) throws Exception {
        stage("solo-" + scale);
        var result = new LinkedHashMap<String, Object>();
        try (var raw = Files.newBufferedWriter(output.resolve("solo-" + scale + ".csv"))) {
            raw.write("backend,query,sample,latencyNanos\n");
            for (String backend : List.of("pg", "es")) {
                var byCase = new LinkedHashMap<String, Object>();
                for (var c : cases()) {
                    for (int i = 0; i < 10; i++) call(backend, c.query());
                    var samples = new ArrayList<Long>();
                    long began = System.nanoTime();
                    for (int i = 0; i < SOLO_SAMPLES; i++) {
                        long begin = System.nanoTime();
                        call(backend, c.query());
                        long took = System.nanoTime() - begin;
                        samples.add(took);
                        raw.write(backend + "," + c.name() + "," + i + "," + took + "\n");
                    }
                    byCase.put(c.name(), T4Stats.summarize(samples, System.nanoTime() - began));
                }
                result.put(backend, byCase);
            }
        }
        write("solo-" + scale + ".json", result);
    }

    /**
     * EXPLAIN ANALYZE of PgBaseline's own SQL and parameters through PREPARE/EXECUTE, so the
     * custom plan (pgjdbc's first executions) and the generic plan (server-side prepared
     * statements after pgjdbc's prepareThreshold) are both visible.
     */
    void plans(int scale) throws Exception {
        var plans = new LinkedHashMap<String, Object>();
        try (var connection = admin.getDataSource().getConnection();
                var sql = connection.createStatement()) {
            for (var c : cases()) {
                var statement = pg.statement(c.query());
                var parsed = NamedParameterUtils.parseSqlStatement(statement.sql());
                var source = new MapSqlParameterSource(statement.params());
                String positional = NamedParameterUtils.substituteNamedParameters(parsed, source);
                var numbered = new StringBuilder();
                int n = 0;
                for (char ch : positional.toCharArray())
                    numbered.append(ch == '?' ? "$" + ++n : String.valueOf(ch));
                String arguments =
                        Arrays.stream(NamedParameterUtils.buildValueArray(parsed, source, null))
                                .map(
                                        v ->
                                                v instanceof Number
                                                        ? v.toString()
                                                        : "'"
                                                                + v.toString().replace("'", "''")
                                                                + "'")
                                .collect(java.util.stream.Collectors.joining(","));
                sql.execute("PREPARE t4_plan AS " + numbered);
                var variants = new LinkedHashMap<String, Object>();
                for (var variant :
                        List.of(
                                List.of("custom", "force_custom_plan", "DEFAULT"),
                                List.of("generic", "force_generic_plan", "DEFAULT"),
                                List.of("customSerial", "force_custom_plan", "0"))) {
                    sql.execute("SET plan_cache_mode=" + variant.get(1));
                    sql.execute("SET max_parallel_workers_per_gather=" + variant.get(2));
                    String explain =
                            "EXPLAIN (ANALYZE,BUFFERS,FORMAT JSON) EXECUTE t4_plan("
                                    + arguments
                                    + ")";
                    sql.execute(explain); // warm buffers; the recorded run is the second one
                    try (var rows = sql.executeQuery(explain)) {
                        rows.next();
                        variants.put(variant.get(0), json.readTree(rows.getString(1)));
                    }
                }
                sql.execute("DEALLOCATE t4_plan");
                sql.execute("RESET ALL");
                plans.put(
                        c.name(),
                        Map.of(
                                "sql",
                                statement.sql(),
                                "parameters",
                                statement.params(),
                                "plans",
                                variants));
            }
        }
        write("pg-plan-" + scale + ".json", plans);
        write(
                "pg-indexes-" + scale + ".json",
                admin.queryForList(
                        "SELECT indexname,indexdef FROM pg_indexes WHERE tablename='listings' ORDER"
                                + " BY indexname"));
    }

    void visibility(int scale) throws Exception {
        stage("visibility-" + scale);
        var jitter = new Random(20261203L + scale);
        long began = System.nanoTime();
        var samples = new ArrayList<Long>();
        try (var raw = Files.newBufferedWriter(output.resolve("visibility-" + scale + ".csv"))) {
            raw.write("sample,commitUtc,observedUtc,pollCount,latencyNanos\n");
            for (int i = 0; i < publishSamples; i++) {
                Thread.sleep(jitter.nextInt(1000));
                String token = "visibilityprobe" + scale + "x" + i;
                admin.update(
                        "UPDATE listings SET title=?,content_version=content_version+1 WHERE"
                                + " id=?::uuid",
                        token,
                        id(1));
                Instant committed =
                        admin.queryForObject(
                                        "SELECT pg_xact_commit_timestamp(xmin) FROM listings WHERE"
                                                + " id=?::uuid",
                                        java.sql.Timestamp.class,
                                        id(1))
                                .toInstant();
                int polls = 0;
                Instant observed;
                long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
                var q =
                        query(
                                token,
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                SearchQuery.Sort.NEWEST);
                while (true) {
                    polls++;
                    var page = call("es", q);
                    observed = Instant.now();
                    if (page.items().stream()
                            .anyMatch(
                                    item -> item.id().equals(id(1)) && item.title().equals(token)))
                        break;
                    if (System.nanoTime() > deadline)
                        throw new IllegalStateException("Visibility probe timed out");
                    Thread.sleep(10);
                }
                long lag = Duration.between(committed, observed).toNanos();
                samples.add(lag);
                raw.write(i + "," + committed + "," + observed + "," + polls + "," + lag + "\n");
                raw.flush();
            }
        }
        write(
                "visibility-" + scale + ".json",
                T4Stats.summarize(samples, System.nanoTime() - began));
    }

    @Autowired Centroids centroidTable;

    @Autowired
    @org.springframework.beans.factory.annotation.Qualifier("baselineTransaction")
    org.springframework.transaction.support.TransactionTemplate baselineTransaction;

    /**
     * Listing location is a suburb centroid, so the index is an expression index over an
     * IMMUTABLE suburb-to-earth function built from the pinned centroid table (fixed test data).
     */
    void geoIndex(int scale) throws Exception {
        admin.execute("CREATE EXTENSION IF NOT EXISTS cube");
        admin.execute("CREATE EXTENSION IF NOT EXISTS earthdistance");
        var cases = new StringBuilder("CASE lower(s)");
        for (var row : admin.queryForList("SELECT lower(suburb) suburb,lat,lon FROM baseline_suburb_centroids"))
            cases.append(" WHEN '").append(row.get("suburb")).append("' THEN ll_to_earth(")
                    .append(row.get("lat")).append("::float8,").append(row.get("lon")).append("::float8)");
        // PG 17 builds indexes with a restricted search_path, so the function pins its own.
        admin.execute("CREATE OR REPLACE FUNCTION t4_suburb_earth(s text) RETURNS public.earth LANGUAGE sql IMMUTABLE"
                + " PARALLEL SAFE SET search_path = public, pg_catalog AS $$ SELECT " + cases + " END $$");
        long began = System.nanoTime();
        admin.execute("CREATE INDEX IF NOT EXISTS listings_t4_geo ON listings USING gist (t4_suburb_earth(suburb))"
                + " WHERE NOT archived");
        double buildSeconds = (System.nanoTime() - began) / 1e9;
        admin.execute("ANALYZE listings");
        var geo = cases().stream().filter(c -> c.query().sort() == SearchQuery.Sort.DISTANCE).findFirst().orElseThrow();
        // The measured page must be identical to PgBaseline's: same IDs in the same order.
        assertThat(geoSearch(geo.query()).items().stream().map(SearchPage.Item::id).toList())
                .isEqualTo(pg.search(geo.query()).items().stream().map(SearchPage.Item::id).toList());
        var statement = geoStatement(geo.query());
        var plans = new LinkedHashMap<String, Object>();
        plans.put("sql", statement.getKey());
        plans.put("parameters", statement.getValue());
        plans.put("indexBuildSeconds", buildSeconds);
        plans.put("indexBytes", admin.queryForObject("SELECT pg_relation_size('listings_t4_geo')", Long.class));
        try (var connection = admin.getDataSource().getConnection(); var sql = connection.createStatement()) {
            var parsed = NamedParameterUtils.parseSqlStatement(statement.getKey());
            var source = new MapSqlParameterSource(statement.getValue());
            String positional = NamedParameterUtils.substituteNamedParameters(parsed, source);
            var numbered = new StringBuilder();
            int n = 0;
            for (char ch : positional.toCharArray()) numbered.append(ch == '?' ? "$" + ++n : String.valueOf(ch));
            String arguments = Arrays.stream(NamedParameterUtils.buildValueArray(parsed, source, null))
                    .map(v -> v instanceof Number ? v.toString() : "'" + v.toString().replace("'", "''") + "'")
                    .collect(java.util.stream.Collectors.joining(","));
            sql.execute("PREPARE t4_geo AS " + numbered);
            for (var mode : List.of("force_custom_plan", "force_generic_plan")) {
                sql.execute("SET plan_cache_mode=" + mode);
                String explain = "EXPLAIN (ANALYZE,BUFFERS,FORMAT JSON) EXECUTE t4_geo(" + arguments + ")";
                sql.execute(explain);
                try (var rows = sql.executeQuery(explain)) {
                    rows.next();
                    plans.put(mode, json.readTree(rows.getString(1)));
                }
            }
            sql.execute("DEALLOCATE t4_geo");
            sql.execute("RESET ALL");
        }
        write("pg-geo-plan-" + scale + ".json", plans);
    }

    /**
     * PgBaseline's geo-distance semantics (first page) rewritten for the GiST index: same filters,
     * radius and (distance, id) order. earthdistance uses a 6,378,168 m sphere and PgBaseline
     * 6,371.0087714 km, so the radius is scaled to the same angle; the cube distance (<->) is a
     * chord length, monotonic in that angle, so the order is the same.
     */
    Map.Entry<String, Map<String, Object>> geoStatement(SearchQuery query) {
        var origin = centroidTable.find(query.originSuburb());
        var params = new HashMap<String, Object>();
        var where = new StringBuilder("NOT l.archived AND l.status IN ('AVAILABLE','RESERVED','SOLD')");
        if (query.category() != null) {where.append(" AND l.category=:category"); params.put("category", query.category());}
        if (query.condition() != null) {where.append(" AND l.condition=:condition"); params.put("condition", query.condition().toString());}
        if (query.status() != null) {where.append(" AND l.status=:status"); params.put("status", query.status().toString());}
        if (query.minPriceCents() != null) {where.append(" AND l.price_cents>=:min"); params.put("min", query.minPriceCents());}
        if (query.maxPriceCents() != null) {where.append(" AND l.price_cents<=:max"); params.put("max", query.maxPriceCents());}
        if (query.q() != null) {
            where.append(" AND to_tsvector('english',l.title || ' ' || l.description) @@ plainto_tsquery('english',:q)");
            params.put("q", query.q());
        }
        params.put("lat", origin.lat());
        params.put("lon", origin.lon());
        params.put("radius", query.radiusKm() * 1000 * 6378168 / 6371008.7714);
        params.put("size", query.size() + 1);
        where.append(" AND t4_suburb_earth(l.suburb) IS NOT NULL")
                .append(" AND earth_box(ll_to_earth(:lat,:lon),:radius) @> t4_suburb_earth(l.suburb)")
                .append(" AND earth_distance(t4_suburb_earth(l.suburb),ll_to_earth(:lat,:lon))<=:radius");
        String sql = "SELECT l.*, earth_distance(t4_suburb_earth(l.suburb),ll_to_earth(:lat,:lon))"
                + " * 6371.0087714 / 6378168 AS distance FROM listings l WHERE " + where
                + " ORDER BY t4_suburb_earth(l.suburb) <-> ll_to_earth(:lat,:lon), l.id LIMIT :size";
        return Map.entry(sql, params);
    }

    SearchPage geoSearch(SearchQuery query) {
        var statement = geoStatement(query);
        var rows = baselineTransaction.execute(status -> baselineJdbc.query(statement.getKey(), statement.getValue(),
                (rs, n) -> new SearchPage.Item(rs.getString("id"), rs.getString("seller_id"), rs.getString("title"),
                        rs.getString("description"), rs.getString("category"), rs.getString("condition"),
                        rs.getString("status"), rs.getString("suburb"), rs.getLong("price_cents"),
                        Arrays.asList((String[]) rs.getArray("image_refs").getArray()),
                        rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant(),
                        Math.round(rs.getDouble("distance") * 10) / 10.0)));
        // First page only, like the measured load; no continuation cursor is needed here.
        return new SearchPage(rows.subList(0, Math.min(rows.size(), query.size())), null, null);
    }

    void faults() throws Exception {
        new T4Faults(this).run();
    }
}
