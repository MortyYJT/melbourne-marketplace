package com.melbournemarketplace.search;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

import co.elastic.clients.elasticsearch.ElasticsearchClient;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.utility.MountableFile;

import java.nio.file.*;
import java.time.Duration;
import java.util.*;

@SpringBootTest
@Testcontainers
class CdcIntegrationTests {
    @Container
    static final PostgreSQLContainer<?> PG =
            new PostgreSQLContainer<>("postgres:17")
                    .withDatabaseName("listing_db")
                    .withCommand(
                            "postgres",
                            "-c",
                            "wal_level=logical",
                            "-c",
                            "max_replication_slots=2",
                            "-c",
                            "max_wal_senders=2",
                            "-c",
                            "max_slot_wal_keep_size=1GB");

    @Container
    static final ElasticsearchContainer ES =
            new ElasticsearchContainer("docker.elastic.co/elasticsearch/elasticsearch:8.17.4")
                    .withEnv("xpack.security.enabled", "false")
                    .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m -XX:ActiveProcessorCount=2")
                    .withCreateContainerCmdModifier(
                            cmd -> cmd.getHostConfig().withMemory(1280L * 1024 * 1024));

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        r.add("marketplace.search.es-uri", ES::getHttpHostAddress);
    }

    @Autowired ObjectMapper json;
    @Autowired SearchIndex indices;
    @Autowired CdcSnapshotMapper mapper;
    @Autowired ElasticsearchClient es;
    @Autowired RestClient rest;
    @Autowired Centroids centroids;
    @TempDir Path state;
    static JdbcTemplate admin;

    @BeforeAll
    static void database() throws Exception {
        admin =
                new JdbcTemplate(
                        new DriverManagerDataSource(
                                PG.getJdbcUrl(), PG.getUsername(), PG.getPassword()));
        PG.copyFileToContainer(
                MountableFile.forHostPath(
                        Path.of("../marketplace-listing/src/main/resources/db/migration")),
                "/tmp/migrations");
        var migrated =
                PG.execInContainer(
                        "sh",
                        "-c",
                        "for f in /tmp/migrations/V*.sql; do psql -U \"$1\" -d listing_db -v"
                                + " ON_ERROR_STOP=1 -f \"$f\" || exit $?; done",
                        "migrate",
                        PG.getUsername());
        assertThat(migrated.getExitCode()).as(migrated.getStderr()).isZero();
        PG.copyFileToContainer(
                MountableFile.forHostPath(Path.of("../../infrastructure/search/cdc-setup.sql")),
                "/tmp/setup.sql");
        var setup =
                PG.execInContainer(
                        "env",
                        "CDC_PASSWORD=cdc-test",
                        "psql",
                        "-U",
                        PG.getUsername(),
                        "-d",
                        "listing_db",
                        "-v",
                        "ON_ERROR_STOP=1",
                        "-f",
                        "/tmp/setup.sql");
        assertThat(setup.getExitCode()).as(setup.getStderr()).isZero();
    }

    @BeforeEach
    void emptyListings() {
        admin.execute("TRUNCATE listings");
    }

    @AfterEach
    void retireTestSlots() {
        await().atMost(Duration.ofSeconds(10))
                .until(
                        () ->
                                admin.queryForObject(
                                                "SELECT count(*) FROM pg_replication_slots WHERE"
                                                        + " active",
                                                Integer.class)
                                        == 0);
        admin.queryForList("SELECT slot_name FROM pg_replication_slots", String.class)
                .forEach(
                        slot ->
                                admin.queryForObject(
                                        "SELECT pg_drop_replication_slot(?)::text",
                                        String.class,
                                        slot));
    }

    CdcSettings settings(String name) {
        return new CdcSettings(
                name,
                PG.getHost(),
                PG.getMappedPort(5432),
                "listing_db",
                "listing_search_cdc",
                "cdc-test",
                state);
    }

    String insert() {
        String id = UUID.randomUUID().toString();
        String description =
                java.util.stream.IntStream.range(0, 120)
                        .mapToObj(i -> UUID.randomUUID().toString())
                        .reduce("", String::concat);
        admin.update(
                "INSERT INTO"
                    + " listings(id,seller_id,title,description,category,condition,price_cents,image_refs,suburb,status,content_version,tradability_version,created_at,updated_at)"
                    + " VALUES"
                    + " (?::uuid,?::uuid,'Chair',?,'furniture','GOOD',1000,ARRAY['demo/chair.jpg'],'Carlton','AVAILABLE',1,1,now(),now())",
                id,
                UUID.randomUUID().toString(),
                description);
        return id;
    }

    CdcEngine engine(CdcSettings s, CdcProgress progress) throws Exception {
        Files.createDirectories(s.directory());
        indices.create(s.generation());
        return new CdcEngine(
                s.engineProperties(),
                new CdcBatchConsumer(
                        json,
                        mapper,
                        new CdcBulkWriter(rest, json, s.index(), progress),
                        progress,
                        s.prefix()),
                progress);
    }

    void version(CdcSettings s, String id, long version) {
        await().atMost(Duration.ofSeconds(40))
                .untilAsserted(
                        () -> {
                            var doc = es.get(g -> g.index(s.index()).id(id), Map.class);
                            assertThat(doc.found()).isTrue();
                            assertThat(doc.version()).isEqualTo(version);
                        });
    }

    @Test
    void streamsFullToastAndRetainsArchiveVersion() throws Exception {
        String id = insert();
        String description =
                admin.queryForObject(
                        "SELECT description FROM listings WHERE id=?::uuid", String.class, id);
        var s = settings("g" + UUID.randomUUID().toString().replace("-", ""));
        var progress = new CdcProgress();
        try (var engine = engine(s, progress)) {
            engine.start();
            version(s, id, 1);
            admin.update(
                    "UPDATE listings SET status='RESERVED',tradability_version=2 WHERE id=?::uuid",
                    id);
            version(s, id, 2);
            assertThat(
                            es.get(g -> g.index(s.index()).id(id), Map.class)
                                    .source()
                                    .get("description"))
                    .isEqualTo(description);
            var old = es.get(g -> g.index(s.index()).id(id), Map.class);
            admin.update("UPDATE listings SET archived=true WHERE id=?::uuid", id);
            version(s, id, 3);
            new CdcBulkWriter(rest, json, s.index(), progress)
                    .write(
                            List.of(
                                    new CdcDocument(
                                            id,
                                            2,
                                            (com.fasterxml.jackson.databind.node.ObjectNode)
                                                    json.valueToTree(old.source()))));
            var doc = es.get(g -> g.index(s.index()).id(id), Map.class);
            assertThat(doc.source()).containsEntry("visible", false).containsEntry("deleted", true);
            assertThat(progress.failure).isNull();
        }
        assertThat(Files.size(s.directory().resolve("offsets.dat"))).isPositive();
    }

    JdbcTemplate reader(CdcSettings s) {
        return new JdbcTemplate(
                new DriverManagerDataSource(s.jdbcUrl(), s.username(), s.password()));
    }

    CdcEngine follower(CdcSettings s, CdcProgress p) {
        return new CdcEngine(
                s.engineProperties(),
                new CdcBatchConsumer(
                        json, mapper, new CdcBulkWriter(rest, json, s.index(), p), p, s.prefix()),
                p);
    }

    CdcRebuild rebuild(CdcSettings s, CdcEngine engine, CdcProgress p) {
        return new CdcRebuild(s, reader(s), es, indices, mapper, json, engine, p);
    }

    @Test
    void promoteAbortsAndReleasesTheWritePauseWhenElasticsearchStallsInsideIt() throws Exception {
        String id = insert();
        var old = settings("old" + UUID.randomUUID().toString().replace("-", ""));
        var candidate = settings("new" + UUID.randomUUID().toString().replace("-", ""));
        var progress = new CdcProgress();
        try (var oldEngine = engine(old, new CdcProgress());
                var proxy = new DelayingEsProxy("http://" + ES.getHttpHostAddress());
                var slowRest = new SearchConfiguration().searchRestClient(proxy.uri());
                var transport =
                        new co.elastic.clients.transport.rest_client.RestClientTransport(
                                slowRest,
                                new co.elastic.clients.json.jackson.JacksonJsonpMapper(json));
                var pool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            oldEngine.start();
            version(old, id, 1);
            indices.activate(old.index());
            var slowIndices =
                    new SearchIndex(new ElasticsearchClient(transport), json, centroids);
            try (var owned = CdcGeneration.open(candidate, reader(candidate), indices, json);
                    var engine = follower(candidate, progress)) {
                engine.start();
                var operation =
                        new CdcRebuild(
                                candidate, reader(candidate), es, slowIndices, mapper, json,
                                engine, progress);
                // A refresh made while the write pause is held is never answered, so the only way out is the pause budget
                // (a timeout). The refresh before the pause is forwarded normally. Nothing here races the clock.
                proxy.stallWhen = () -> shareLockHeld();
                proxy.stall = new java.util.concurrent.CountDownLatch(1);
                var promoting =
                        pool.submit(
                                () -> {
                                    try (var connection = admin.getDataSource().getConnection()) {
                                        return operation.promote(connection, Duration.ofSeconds(45));
                                    }
                                });
                long first = 0, last = 0;
                while (!promoting.isDone()) {
                    if (shareLockHeld()) {
                        if (first == 0) first = System.nanoTime();
                        last = System.nanoTime();
                    }
                    Thread.sleep(20);
                }
                var failure = catchThrowable(() -> promoting.get());
                assertThat(chain(failure)).anyMatch(java.net.SocketTimeoutException.class::isInstance);
                // The stalled refresh was still unanswered when promote gave up: the timeout ended the pause, not a reply.
                assertThat(proxy.stalled).as("a refresh was held inside the pause").hasPositiveValue();
                assertThat(first).as("the write pause was taken").isPositive();
                assertThat(shareLockHeld()).as("the write pause is released after the abort").isFalse();
                System.out.println("CDC aborted promote: SHARE lock observed for " + Duration.ofNanos(last - first).toMillis() + " ms");
                admin.update("UPDATE listings SET content_version=content_version+1 WHERE id=?::uuid", id);
                assertThat(indices.aliasTargets()).containsExactly(old.index());
            }
        }
    }

    boolean shareLockHeld() {
        return admin.queryForObject(
                "SELECT count(*)>0 FROM pg_locks l JOIN pg_class c ON c.oid=l.relation WHERE c.relname='listings'"
                        + " AND l.mode='ShareLock' AND l.granted",
                Boolean.class);
    }

    record SwapOutcome(Throwable failure, String oldIndex, String candidateIndex) {}

    /** Promote through a proxy that delays the alias swap past the pause budget. */
    SwapOutcome promoteWithDelayedSwap(String failingPrefix) throws Exception {
        String id = insert();
        var old = settings("old" + UUID.randomUUID().toString().replace("-", ""));
        var candidate = settings("new" + UUID.randomUUID().toString().replace("-", ""));
        var progress = new CdcProgress();
        try (var oldEngine = engine(old, new CdcProgress());
                var proxy = new DelayingEsProxy("http://" + ES.getHttpHostAddress());
                var slowRest = new SearchConfiguration().searchRestClient(proxy.uri());
                var transport =
                        new co.elastic.clients.transport.rest_client.RestClientTransport(
                                slowRest,
                                new co.elastic.clients.json.jackson.JacksonJsonpMapper(json))) {
            oldEngine.start();
            version(old, id, 1);
            indices.activate(old.index());
            var slowIndices = new SearchIndex(new ElasticsearchClient(transport), json, centroids);
            try (var owned = CdcGeneration.open(candidate, reader(candidate), indices, json);
                    var engine = follower(candidate, progress)) {
                engine.start();
                var operation =
                        new CdcRebuild(
                                candidate, reader(candidate), es, slowIndices, mapper, json,
                                engine, progress);
                // The swap request times out (pause budget) but still reaches ES afterwards: it is held until promote has
                // given up and only then forwarded, so no reply can win a race against the timeout.
                var release = new java.util.concurrent.CountDownLatch(1);
                proxy.delayedSuffix = "/_aliases";
                proxy.stall = release;
                proxy.forwardAfterRelease = true;
                proxy.failingPrefix = failingPrefix;
                Throwable failure;
                try (var connection = admin.getDataSource().getConnection()) {
                    failure = catchThrowable(() -> operation.promote(connection, Duration.ofSeconds(45)));
                } finally {
                    release.countDown();
                }
                return new SwapOutcome(failure, old.index(), candidate.index());
            }
        }
    }

    @Test
    void swapTimeoutReadsBackWhichGenerationTheAliasServes() throws Exception {
        var outcome = promoteWithDelayedSwap(null);
        assertThat(outcome.failure())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Promote aborted after the alias swap was sent; observed "
                        + SearchIndex.ALIAS + " -> [" + outcome.oldIndex() + "]")
                .hasMessageContaining("swap not observed; a pending update may still apply");
        assertThat(chain(outcome.failure())).anyMatch(java.net.SocketTimeoutException.class::isInstance);
    }

    static List<Throwable> chain(Throwable failure) {
        var chain = new ArrayList<Throwable>();
        for (var t = failure; t != null && !chain.contains(t); t = t.getCause()) chain.add(t);
        return chain;
    }

    @Test
    void aliasReadBackErrorKeepsTheOriginalFailure() throws Exception {
        // An ES error response is a RuntimeException, not an IOException; it must not replace
        // the swap timeout.
        var outcome = promoteWithDelayedSwap("/_alias/");
        assertThat(chain(outcome.failure())).anyMatch(java.net.SocketTimeoutException.class::isInstance);
        assertThat(outcome.failure().getSuppressed())
                .anyMatch(co.elastic.clients.elasticsearch._types.ElasticsearchException.class::isInstance);
    }

    @Test
    void rebuildSwapsAliasAfterConcurrentWritesAndReportsMismatchesWithoutPatching()
            throws Exception {
        String id = insert();
        var old = settings("old" + UUID.randomUUID().toString().replace("-", ""));
        var oldProgress = new CdcProgress();
        var candidate = settings("new" + UUID.randomUUID().toString().replace("-", ""));
        var progress = new CdcProgress();
        try (var oldEngine = engine(old, oldProgress)) {
            oldEngine.start();
            version(old, id, 1);
            indices.activate(old.index());
            var run = new java.util.concurrent.atomic.AtomicBoolean(true);
            var writes = new java.util.concurrent.atomic.AtomicInteger();
            var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
            var writer =
                    executor.submit(
                            () -> {
                                while (run.get()) {
                                    admin.update(
                                            "UPDATE listings SET"
                                                + " title=?,content_version=content_version+1 WHERE"
                                                + " id=?::uuid",
                                            "Chair " + writes.incrementAndGet(),
                                            id);
                                    try {
                                        Thread.sleep(20);
                                    } catch (InterruptedException e) {
                                        Thread.currentThread().interrupt();
                                        break;
                                    }
                                }
                            });
            try (var owned = CdcGeneration.open(candidate, reader(candidate), indices, json);
                    var engine = follower(candidate, progress)) {
                engine.start();
                var operation = rebuild(candidate, engine, progress);
                int before = writes.get();
                try (var connection = admin.getDataSource().getConnection()) {
                    var held = operation.promote(connection, Duration.ofSeconds(45));
                    // Measured, not asserted: a wall-clock bound on a shared 2-vCPU runner is a flake, and the pause is
                    // already bounded by construction (see the stalled-refresh test above).
                    System.out.println("CDC cutover SHARE lock held: " + held.toMillis() + " ms");
                    assertThat(shareLockHeld()).as("the write pause is released").isFalse();
                }
                assertThat(writes.get()).isGreaterThan(before);
                run.set(false);
                writer.get(10, java.util.concurrent.TimeUnit.SECONDS);
                operation.barrier(Duration.ofSeconds(20));
                indices.admin().refresh(r -> r.index(candidate.index()));
                assertThat(indices.admin().getAlias(a -> a.name(SearchIndex.ALIAS)).result().keySet())
                        .containsExactly(candidate.index());
                assertThat(operation.reconcile().clean()).isTrue();
                assertThat(indices.exists(old.index())).isTrue();
                es.delete(d -> d.index(candidate.index()).id(id));
                indices.admin().refresh(r -> r.index(candidate.index()));
                assertThat(operation.reconcile().missing()).containsExactly(id);
                assertThat(es.get(g -> g.index(candidate.index()).id(id), Map.class).found())
                        .isFalse();
            } finally {
                run.set(false);
                executor.shutdownNow();
            }
        }
    }

    @Test
    void lostOffsetIsRejectedRatherThanResumingAtAnInventedLsn() throws Exception {
        insert();
        var s = settings("lost" + UUID.randomUUID().toString().replace("-", ""));
        var progress = new CdcProgress();
        try (var owned = CdcGeneration.open(s, reader(s), indices, json);
                var engine = follower(s, progress)) {
            engine.start();
            rebuild(s, engine, progress).awaitSnapshot(Duration.ofSeconds(30));
            rebuild(s, engine, progress).barrier(Duration.ofSeconds(20));
        }
        Files.delete(s.directory().resolve("offsets.dat"));
        assertThatThrownBy(() -> CdcGeneration.open(s, reader(s), indices, json))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("offset file missing");
    }

    @Test
    void cdcRoleCanOnlyReadListingsAndUpdateSeededHeartbeat() {
        assertThat(
                        admin.queryForObject(
                                "SELECT"
                                    + " has_table_privilege('listing_search_cdc','listings','UPDATE')",
                                Boolean.class))
                .isFalse();
        assertThat(
                        admin.queryForObject(
                                "SELECT"
                                    + " has_table_privilege('listing_search_cdc','search_cdc_heartbeat','UPDATE')",
                                Boolean.class))
                .isTrue();
        assertThat(
                        admin.queryForObject(
                                "SELECT"
                                    + " has_table_privilege('listing_search_cdc','search_cdc_heartbeat','INSERT')",
                                Boolean.class))
                .isFalse();
        assertThat(
                        admin.queryForObject(
                                "SELECT relreplident::text FROM pg_class WHERE"
                                        + " oid='listings'::regclass",
                                String.class))
                .isEqualTo("f");
    }

    record Event(String value, String destination)
            implements io.debezium.engine.ChangeEvent<String, String> {
        public String key() {
            return null;
        }

        public Integer partition() {
            return null;
        }
    }

    Event event(String id) {
        String row =
                admin.queryForObject(
                        "SELECT row_to_json(l)::text FROM listings l WHERE id=?::uuid",
                        String.class,
                        id);
        return new Event(
                "{\"source\":{\"schema\":\"public\",\"table\":\"listings\",\"lsn\":100},\"op\":\"u\",\"after\":"
                        + row
                        + "}",
                "test.public.listings");
    }

    static class Committer
            implements io.debezium.engine.DebeziumEngine.RecordCommitter<
                    io.debezium.engine.ChangeEvent<String, String>> {
        final java.util.concurrent.atomic.AtomicInteger processed =
                new java.util.concurrent.atomic.AtomicInteger();
        boolean finished;

        public void markProcessed(io.debezium.engine.ChangeEvent<String, String> event) {
            processed.incrementAndGet();
        }

        public void markBatchFinished() {
            finished = true;
        }

        public void markProcessed(
                io.debezium.engine.ChangeEvent<String, String> event,
                io.debezium.engine.DebeziumEngine.Offsets offsets) {
            markProcessed(event);
        }

        public io.debezium.engine.DebeziumEngine.Offsets buildOffsets() {
            throw new UnsupportedOperationException();
        }
    }

    @Test
    void partialBulkRetriesBeforeAnyRecordCanAdvanceItsOffset() throws Exception {
        String first = insert(), second = insert();
        String index = indices.create("partial" + UUID.randomUUID().toString());
        var progress = new CdcProgress();
        try (var proxy = new CdcFaultProxy("http://" + ES.getHttpHostAddress(), json);
                var client =
                        RestClient.builder(org.apache.http.HttpHost.create(proxy.uri())).build();
                var executor = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            proxy.mode.set(CdcFaultProxy.Mode.PARTIAL);
            var consumer =
                    new CdcBatchConsumer(
                            json,
                            mapper,
                            new CdcBulkWriter(client, json, index, progress),
                            progress,
                            "test");
            var committer = new Committer();
            var task =
                    executor.submit(
                            () -> {
                                consumer.handleBatch(
                                        List.of(event(first), event(second)), committer);
                                return null;
                            });
            try {
                await().atMost(Duration.ofSeconds(10)).until(() -> proxy.calls.get() >= 2);
                assertThat(committer.processed.get()).isZero();
                assertThat(committer.finished).isFalse();
                assertThat(es.get(g -> g.index(index).id(first), Map.class).found()).isTrue();
                assertThat(es.get(g -> g.index(index).id(second), Map.class).found()).isFalse();
            } finally {
                proxy.mode.set(CdcFaultProxy.Mode.NORMAL);
            }
            task.get(10, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(committer.processed.get()).isEqualTo(2);
            assertThat(committer.finished).isTrue();
            assertThat(progress.superseded.get()).isPositive();
            assertThat(proxy.sizes)
                    .allSatisfy(
                            size -> assertThat(size).isLessThanOrEqualTo(CdcBulkWriter.MAX_BYTES));
            assertThat(es.get(g -> g.index(index).id(second), Map.class).version()).isEqualTo(1);
        }
    }

    @Test
    void heartbeatDoesNotWriteEsAndUnknownConflictNeverAcknowledges() throws Exception {
        String index = indices.create("control" + UUID.randomUUID().toString());
        var progress = new CdcProgress();
        try (var proxy = new CdcFaultProxy("http://" + ES.getHttpHostAddress(), json);
                var client =
                        RestClient.builder(org.apache.http.HttpHost.create(proxy.uri())).build()) {
            var consumer =
                    new CdcBatchConsumer(
                            json,
                            mapper,
                            new CdcBulkWriter(client, json, index, progress),
                            progress,
                            "test");
            var committer = new Committer();
            consumer.handleBatch(
                    List.of(
                            new Event("{}", "__debezium-heartbeat.test"),
                            new Event(
                                    "{\"source\":{\"schema\":\"public\",\"table\":\"search_cdc_heartbeat\",\"lsn\":1},\"after\":{\"marker\":\"control\"}}",
                                    "test.public.search_cdc_heartbeat")),
                    committer);
            assertThat(proxy.calls.get()).isZero();
            assertThat(committer.processed.get()).isEqualTo(2);
            proxy.mode.set(CdcFaultProxy.Mode.OTHER_CONFLICT);
            var rejected = new Committer();
            String id = insert();
            assertThatThrownBy(() -> consumer.handleBatch(List.of(event(id)), rejected))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("409");
            assertThat(rejected.processed.get()).isZero();
            assertThat(rejected.finished).isFalse();
        }
    }

    CdcEngine haltingEngine(CdcSettings s, RestClient client, CdcProgress progress) {
        return new CdcEngine(
                s.engineProperties(),
                new CdcBatchConsumer(
                        json,
                        mapper,
                        new CdcBulkWriter(client, json, s.index(), progress),
                        progress,
                        s.prefix()),
                progress);
    }

    /** The deepest cause, which is what the consumer or bulk writer actually threw. */
    static Throwable halt(CdcProgress progress) {
        return org.springframework.core.NestedExceptionUtils.getMostSpecificCause(progress.failure);
    }

    /**
     * The invariant is "the stored offset never moves past the halting record", not "offsets.dat is
     * byte-identical". Debezium legitimately rewrites the file while the engine runs: an idle
     * engine's stored LSN advanced at about 10 s intervals through heartbeat control records, each
     * a position before any later bad record. A byte comparison therefore cannot tell a legitimate
     * advance from a harmful one. Possible causes of the original flake include heartbeat-driven
     * flushes landing between the two reads; the flake was not reproduced here. In full verifies
     * the old TRUNCATE assertion failed 2 of 6 times, both at about 10.6 s of test time, which is
     * consistent with the 10 s heartbeat.
     *
     * <p>A restart on the same file must hit the same bad record again; if the offset had advanced
     * past it, the second engine would stream on. Each halt is identified by its root cause,
     * because any other non-success completion (slot still active, connection or configuration
     * error) would also set {@code failure} and make the replay check pass vacuously.
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"MAPPING", "DELETE", "TRUNCATE"})
    void mappingErrorOrPhysicalDeleteHaltsWithoutAdvancingTheOffset(String operation)
            throws Exception {
        boolean mapping = operation.equals("MAPPING");
        Class<? extends Throwable> expectedType =
                mapping ? IllegalStateException.class : IllegalArgumentException.class;
        String expectedMessage =
                mapping
                        ? "CDC Bulk halted: status=400 type=mapper_parsing_exception"
                        : "Physical Listing DELETE/TRUNCATE is unsupported; rebuild required";
        String id = insert();
        var s = settings("halt" + UUID.randomUUID().toString().replace("-", ""));
        try (var proxy = new CdcFaultProxy("http://" + ES.getHttpHostAddress(), json);
                var client =
                        RestClient.builder(org.apache.http.HttpHost.create(proxy.uri())).build()) {
            Files.createDirectories(s.directory());
            indices.create(s.generation());
            var first = new CdcProgress();
            String afterTruncate = null;
            try (var engine = haltingEngine(s, client, first)) {
                engine.start();
                version(s, id, 1);
                rebuild(s, engine, first).barrier(Duration.ofSeconds(20));
                afterTruncate =
                        switch (operation) {
                            case "DELETE" -> {
                                admin.update("DELETE FROM listings WHERE id=?::uuid", id);
                                yield null;
                            }
                            case "TRUNCATE" -> {
                                admin.execute("TRUNCATE listings");
                                yield insert();
                            }
                            default -> {
                                proxy.mode.set(CdcFaultProxy.Mode.MAPPING);
                                admin.update(
                                        "UPDATE listings SET title='Blocked change' WHERE"
                                            + " id=?::uuid",
                                        id);
                                yield null;
                            }
                        };
                await("first engine halts")
                        .atMost(Duration.ofSeconds(20))
                        .until(() -> first.failure != null);
            }
            assertThat(halt(first)).isExactlyInstanceOf(expectedType).hasMessage(expectedMessage);
            // The slot row must exist and be released before another engine may stream from it.
            await("slot exists and is released")
                    .atMost(Duration.ofSeconds(10))
                    .until(
                            () ->
                                    admin.queryForList(
                                                    "SELECT active FROM pg_replication_slots WHERE"
                                                            + " slot_name=?",
                                                    Boolean.class,
                                                    s.slot())
                                            .equals(List.of(false)));
            var second = new CdcProgress();
            try (var engine = haltingEngine(s, client, second)) {
                engine.start();
                await("replay hits the same bad record and halts again")
                        .atMost(Duration.ofSeconds(20))
                        .until(() -> second.failure != null);
            }
            assertThat(halt(second))
                    .isExactlyInstanceOf(halt(first).getClass())
                    .hasMessage(halt(first).getMessage());
            String skipped = afterTruncate;
            assertThat(es.get(g -> g.index(s.index()).id(id), Map.class).version()).isEqualTo(1);
            if (skipped != null)
                assertThat(es.get(g -> g.index(s.index()).id(skipped), Map.class).found())
                        .isFalse();
        }
    }

    @Test
    void killedProcessAfterEsWriteReplaysFromDurableFileAndAcceptsVersionConflict()
            throws Exception {
        String id = insert();
        var s = settings("crash" + UUID.randomUUID().toString().replace("-", ""));
        var firstProgress = new CdcProgress();
        try (var engine = engine(s, firstProgress)) {
            engine.start();
            version(s, id, 1);
            rebuild(s, engine, firstProgress).barrier(Duration.ofSeconds(20));
        }
        byte[] before = Files.readAllBytes(s.directory().resolve("offsets.dat"));
        try (var proxy = new CdcFaultProxy("http://" + ES.getHttpHostAddress(), json)) {
            proxy.mode.set(CdcFaultProxy.Mode.HOLD_AFTER_WRITE);
            var builder =
                    new ProcessBuilder(
                            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                            "-Xmx128m",
                            "-cp",
                            System.getProperty("java.class.path"),
                            CdcCrashWorker.class.getName(),
                            s.generation(),
                            s.host(),
                            Integer.toString(s.port()),
                            state.toString(),
                            proxy.uri());
            builder.environment().put("CDC_TEST_PASSWORD", s.password());
            builder.redirectErrorStream(true)
                    .redirectOutput(state.resolve("crash-worker.log").toFile());
            var child = builder.start();
            try {
                admin.update("UPDATE listings SET title='Before hard crash' WHERE id=?::uuid", id);
                assertThat(proxy.written.await(30, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                version(s, id, 2);
                child.destroyForcibly();
                assertThat(child.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                proxy.release.countDown();
                assertThat(Files.readAllBytes(s.directory().resolve("offsets.dat")))
                        .isEqualTo(before);
            } finally {
                if (child.isAlive()) child.destroyForcibly().waitFor();
            }
        }
        await().atMost(Duration.ofSeconds(10))
                .until(
                        () ->
                                !Boolean.TRUE.equals(
                                        admin.queryForObject(
                                                "SELECT active FROM pg_replication_slots WHERE"
                                                        + " slot_name=?",
                                                Boolean.class,
                                                s.slot())));
        var replay = new CdcProgress();
        try (var engine = follower(s, replay)) {
            engine.start();
            await().atMost(Duration.ofSeconds(30)).until(() -> replay.superseded.get() > 0);
            rebuild(s, engine, replay).barrier(Duration.ofSeconds(20));
            version(s, id, 2);
        }
    }

    @Test
    void runtimeResumesTheSameOwnedGenerationAndRetiresItDeliberately() throws Exception {
        String id = insert();
        var s = settings("runtime" + UUID.randomUUID().toString().replace("-", ""));
        var first = new CdcProgress();
        try (var runtime = new CdcRuntime(s, reader(s), indices, json, es, rest, mapper, first)) {
            runtime.start();
            version(s, id, 1);
            runtime.operations().awaitSnapshot(Duration.ofSeconds(30));
            runtime.operations().barrier(Duration.ofSeconds(20));
            assertThatThrownBy(() -> CdcGeneration.open(s, reader(s), indices, json))
                    .isInstanceOf(java.nio.channels.OverlappingFileLockException.class);
        }
        admin.update("UPDATE listings SET title='After restart' WHERE id=?::uuid", id);
        try (var runtime =
                new CdcRuntime(s, reader(s), indices, json, es, rest, mapper, new CdcProgress())) {
            runtime.start();
            version(s, id, 2);
            runtime.operations().awaitSnapshot(Duration.ofSeconds(30));
        }
        try (var runtime =
                new CdcRuntime(s, reader(s), indices, json, es, rest, mapper, new CdcProgress())) {
            runtime.retire();
        }
        assertThat(indices.exists(s.index())).isFalse();
        assertThat(Files.exists(s.directory())).isFalse();
        assertThat(
                        admin.queryForObject(
                                "SELECT count(*) FROM pg_replication_slots WHERE slot_name=?",
                                Integer.class,
                                s.slot()))
                .isZero();
    }

    @Test
    void bulkChunksStayWithinBothDocumentAndUtf8ByteBudgets() throws Exception {
        String id = insert();
        var source =
                mapper.map(
                        json.readTree(
                                admin.queryForObject(
                                        "SELECT row_to_json(l)::text FROM listings l WHERE"
                                                + " id=?::uuid",
                                        String.class,
                                        id)));
        String index = indices.create("budget" + UUID.randomUUID().toString());
        var progress = new CdcProgress();
        try (var proxy = new CdcFaultProxy("http://" + ES.getHttpHostAddress(), json);
                var client =
                        RestClient.builder(org.apache.http.HttpHost.create(proxy.uri())).build()) {
            var docs = new ArrayList<CdcDocument>();
            for (int i = 0; i < 201; i++) {
                var body = source.body().deepCopy();
                String key = UUID.randomUUID().toString();
                body.put("id", key).put("description", "🦘".repeat(5000));
                docs.add(new CdcDocument(key, 1, body));
            }
            new CdcBulkWriter(client, json, index, progress).write(docs);
            assertThat(proxy.calls.get()).isGreaterThan(2);
            assertThat(proxy.counts)
                    .allSatisfy(count -> assertThat(count).isLessThanOrEqualTo(100));
            assertThat(proxy.sizes)
                    .allSatisfy(size -> assertThat(size).isLessThanOrEqualTo(1024 * 1024));
            indices.admin().refresh(r -> r.index(index));
            assertThat(es.count(c -> c.index(index)).count()).isEqualTo(201);
        }
    }

    @Test
    void explicitLocalProfileStartsOneOwnedEngineAndPublishesPrivateHealth() throws Exception {
        String id = insert();
        String generation =
                "profile" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        try (var context =
                new org.springframework.boot.builder.SpringApplicationBuilder(
                                SearchApplication.class)
                        .run(
                                "--spring.profiles.active=cdc-local",
                                "--server.port=0",
                                "--marketplace.search.es-uri=http://" + ES.getHttpHostAddress(),
                                "--marketplace.cdc.generation=" + generation,
                                "--marketplace.cdc.host=" + PG.getHost(),
                                "--marketplace.cdc.port=" + PG.getMappedPort(5432),
                                "--marketplace.cdc.database=listing_db",
                                "--marketplace.cdc.username=listing_search_cdc",
                                "--marketplace.cdc.password=cdc-test",
                                "--marketplace.cdc.state-directory=" + state,
                                "--marketplace.cdc.action=follow")) {
            assertThat(context.getBeansOfType(CdcRuntime.class)).hasSize(1);
            var runtime = context.getBean(CdcRuntime.class);
            assertThat(runtime.running()).isTrue();
            var actual = context.getBean(CdcSettings.class);
            version(actual, id, 1);
            runtime.operations().awaitSnapshot(Duration.ofSeconds(30));
            runtime.operations().barrier(Duration.ofSeconds(20));
            assertThat(
                            context.getBean(
                                            "cdcHealthIndicator",
                                            org.springframework.boot.actuate.health.HealthIndicator
                                                    .class)
                                    .health()
                                    .getStatus())
                    .isEqualTo(org.springframework.boot.actuate.health.Status.UP);
            assertThat(Files.size(actual.directory().resolve("offsets.dat"))).isPositive();
        }
    }

    @Test
    void retirementRefusesTheCurrentlyReadGeneration() throws Exception {
        var s = settings("active" + UUID.randomUUID().toString().replace("-", ""));
        try (var owned = CdcGeneration.open(s, reader(s), indices, json)) {
            indices.activate(s.index());
        }
        try (var runtime =
                new CdcRuntime(s, reader(s), indices, json, es, rest, mapper, new CdcProgress())) {
            assertThatThrownBy(runtime::retire)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("read alias");
        }
        assertThat(indices.exists(s.index())).isTrue();
    }
}
