package com.melbournemarketplace.trade;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.melbournemarketplace.common.Ids;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.testcontainers.containers.*;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.utility.MountableFile;

/**
 * T2 round 2 (opt-in; the class name matches no Surefire/Failsafe pattern). Run
 * scripts/t2-round2.sh. Reuses round 1's topology: this JVM writes business transactions through
 * the real Trade beans, separate T2PublisherWorker JVMs run the production OutboxPublisher, and the
 * packaged Listing JVM runs its production consumer. Containers are cpuset-pinned (no CFS quota).
 *
 * <p>Broker retry delays are shortened for the whole run (messageDelayLevel, all 1 s) so the
 * consumer's default 16 reconsumes reach the DLQ in seconds; production uses the default ladder.
 */
@SpringBootTest(properties = {"marketplace.trade.expiry-scan.enabled=false", "marketplace.mq.enabled=false",
        "logging.level.root=WARN"})
class T2RoundTwoExperiment {
    static final String EXPERIMENT = "t2r2";
    static final String NAMESRV = "127.0.0.1:39876", GROUP = "listing-tradability-v1";
    static final String TOPIC = "trade_listing_tradability_v1", DLQ = "%DLQ%" + GROUP;
    /**
     * Containers start on the first infra() call, never in a static initializer: Trade's MyBatis package
     * scan initializes every class in this package (nested ones included) during ordinary verify.
     */
    static final class Infra {
        final Network NETWORK = Network.newNetwork();
        final PostgreSQLContainer<?> TRADE_PG = BenchHost.pinned(new PostgreSQLContainer<>("postgres:17")
                .withDatabaseName("trade_db").withUsername("trade_svc").withPassword("test-only-password")
                .withCommand("postgres", "-c", "track_commit_timestamp=on", "-c", "shared_buffers=128MB", "-c", "max_connections=200"),
                EXPERIMENT, System.getProperty("t2.tradePgCpus", "2,3"), 1024, 256);
        final PostgreSQLContainer<?> LISTING_PG = BenchHost.pinned(new PostgreSQLContainer<>("postgres:17")
                .withCommand("postgres", "-c", "track_commit_timestamp=on", "-c", "shared_buffers=128MB"),
                EXPERIMENT, System.getProperty("t2.listingPgCpus", "4,5"), 1024, 256);
        final GenericContainer<?> REDIS = BenchHost.pinned(new GenericContainer<>("redis:7.4").withExposedPorts(6379),
                EXPERIMENT, System.getProperty("t2.redisCpus", "6"), 256, 0);
        final GenericContainer<?> NAMESRV_CONTAINER = BenchHost.pinned(new FixedHostPortGenericContainer<>("apache/rocketmq:5.3.2")
                .withFixedExposedPort(39876, 9876).withNetwork(NETWORK).withNetworkAliases("namesrv")
                .withEnv("JAVA_OPT_EXT", "-Xms32m -Xmx48m -Xmn16m -XX:-UseConcMarkSweepGC -XX:+UseSerialGC -XX:MaxDirectMemorySize=16m -XX:ActiveProcessorCount=2")
                .withCommand("sh", "mqnamesrv").waitingFor(Wait.forLogMessage(".*Name Server boot success.*\\n", 1)),
                EXPERIMENT, System.getProperty("t2.namesrvCpus", "7"), 256, 0);
        final GenericContainer<?> BROKER = BenchHost.pinned(new FixedHostPortGenericContainer<>("apache/rocketmq:5.3.2")
                .withFixedExposedPort(33911, 33911).withFixedExposedPort(33909, 33909).withNetwork(NETWORK)
                .withEnv("NAMESRV_ADDR", "namesrv:9876")
                .withEnv("JAVA_OPT_EXT", "-Xms96m -Xmx128m -Xmn32m -XX:-UseG1GC -XX:+UseSerialGC -XX:MaxDirectMemorySize=64m -XX:ActiveProcessorCount=2")
                .withCopyFileToContainer(MountableFile.forHostPath(Path.of("../../deploy/rocketmq-broker.conf")), "/tmp/source.conf")
                .withCommand("sh", "-c", "cat /tmp/source.conf >/tmp/broker.conf; printf '\\nlistenPort=33911\\nbrokerIP1=127.0.0.1\\n"
                        + "messageDelayLevel=1s 1s 1s 1s 1s 1s 1s 1s 1s 1s 1s 1s 1s 1s 1s 1s 1s 1s\\n' >>/tmp/broker.conf;"
                        + " exec sh mqbroker -c /tmp/broker.conf")
                .waitingFor(Wait.forLogMessage(".*The broker.*boot success.*\\n", 1)).withStartupTimeout(Duration.ofMinutes(2)),
                EXPERIMENT, System.getProperty("t2.brokerCpus", "8,9"), 512, 0);

        {
            Startables.deepStart(TRADE_PG, LISTING_PG, REDIS, NAMESRV_CONTAINER).join();
            BROKER.dependsOn(NAMESRV_CONTAINER).start();
        }
    }

    private static Infra infra;

    static synchronized Infra infra() {
        if (infra == null) infra = new Infra();
        return infra;
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", infra().TRADE_PG::getJdbcUrl);
        properties.add("spring.datasource.username", infra().TRADE_PG::getUsername);
        properties.add("spring.datasource.password", infra().TRADE_PG::getPassword);
        properties.add("spring.datasource.hikari.maximum-pool-size", () -> 24);
    }

    @Autowired JdbcTemplate trade;
    @Autowired ObjectMapper json;
    @Autowired TradabilityService authority;
    @Autowired OfferService offers;
    @Autowired TradeService trades;

    final int repetitions = Integer.getInteger("t2.reps", 3);
    final int scaleEvents = Integer.getInteger("t2.scaleEvents", 100_000);
    final int faultTrades = Integer.getInteger("t2.faultTrades", 1000);
    final int writers = Integer.getInteger("t2.writers", 8);
    final int publishers = Integer.getInteger("t2.publishers", 2);
    final long pollMs = Long.getLong("t2.pollMs", 25);
    final int outageMinutes = Integer.getInteger("t2.brokerMinutes", 1);
    final int windowSeconds = Integer.getInteger("t2.recoverySeconds", 180);
    // The Listing consumer effectively has one thread (core 1, unbounded queue), so 42,858 events
    // drain in minutes, not within the 180 s fault window. The scale phase gets its own bound.
    final int scaleWindowSeconds = Integer.getInteger("t2.scaleWindowSeconds", 1800);
    final int failedReps = Integer.getInteger("t2.failedReps", 1);
    // A resumed run (e.g. after an interrupted invocation) continues at this repetition number.
    final int firstRep = Integer.getInteger("t2.firstRep", 1);
    final List<String> phases = List.of(System.getProperty("t2.phases", String.join(",", ALL_PHASES)).split(","));
    static final List<String> ALL_PHASES = List.of("scale", "crash-before-send", "broker-down", "lost-send-ack",
            "crash-before-writeback", "consumer-crash-before-commit", "consumer-crash-after-commit", "consumer-retry-dlq",
            "out-of-order", "duplicate", "outbox-failed-replay");
    final Path output = Path.of(System.getProperty("t2.output", "../docs/experiments/results/t2-round2"));
    final Path work = Path.of("target/t2-round2");
    final ObjectMapper pretty = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    JdbcTemplate listing;
    Process consumer;
    final List<Process> running = new ArrayList<>();
    final Map<String, GenericContainer<?>> containers = new LinkedHashMap<>();

    // ------------------------------------------------------------------ processes

    List<String> java(String heap) {
        return new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx" + heap, "-XX:MaxDirectMemorySize=32m"));
    }

    Process publisher(int index, String mode) throws Exception {
        String ready = "ready-" + index;
        Files.deleteIfExists(work.resolve(ready));
        var command = java("160m");
        command.addAll(List.of("-Dt2.worker.dir=" + work, "-Dt2.worker.mode=" + mode, "-Dt2.worker.ready=" + ready, "-Dt2.worker.pollMs=" + pollMs,
                "-cp", BenchHost.childClasspath(workerClasses()), T2PublisherWorker.class.getName(), "--spring.main.web-application-type=none",
                "--spring.main.banner-mode=off", "--spring.datasource.url=" + infra().TRADE_PG.getJdbcUrl(), "--spring.datasource.username=" + infra().TRADE_PG.getUsername(),
                "--spring.datasource.password=" + infra().TRADE_PG.getPassword(), "--marketplace.mq.enabled=false", "--marketplace.trade.expiry-scan.enabled=false"));
        var process = new ProcessBuilder(command).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(work.resolve("publisher-" + index + ".log").toFile())).start();
        await().atMost(Duration.ofSeconds(60)).until(() -> Files.exists(work.resolve(ready)) || !process.isAlive());
        assertThat(process.isAlive()).as("publisher %d (%s) startup; inspect %s", index, mode, work).isTrue();
        running.add(process);
        return process;
    }

    /** Only the worker class is copied from test-classes; see BenchHost.childClasspath. */
    Path workerClasses() throws java.io.IOException {
        var directory = work.resolve("worker-classes");
        var name = T2PublisherWorker.class.getName().replace('.', '/') + ".class";
        var target = directory.resolve(name);
        Files.createDirectories(target.getParent());
        try (var input = T2PublisherWorker.class.getClassLoader().getResourceAsStream(name)) {
            Files.copy(input, target, StandardCopyOption.REPLACE_EXISTING);
        }
        return directory;
    }

    List<Process> publishers(String firstMode, String othersMode) throws Exception {
        var result = new ArrayList<Process>();
        for (int i = 0; i < publishers; i++) result.add(publisher(i, i == 0 ? firstMode : othersMode));
        return result;
    }

    Process consumer() throws Exception {
        Path jar;
        try (var candidates = Files.list(Path.of("../marketplace-listing/target"))) {
            jar = candidates.filter(p -> p.getFileName().toString().matches("marketplace-listing-.*\\.jar")).findFirst()
                    .orElseThrow(() -> new IllegalStateException("Package Listing first: scripts/t2-round2.sh does this"));
        }
        Path log = work.resolve("listing.log");
        long offset = Files.exists(log) ? Files.size(log) : 0;
        var command = java("160m");
        command.addAll(List.of("-jar", jar.toString(), "--server.port=0", "--spring.datasource.url=" + infra().LISTING_PG.getJdbcUrl(),
                "--spring.datasource.username=" + infra().LISTING_PG.getUsername(), "--spring.datasource.password=" + infra().LISTING_PG.getPassword(),
                "--marketplace.redis.address=redis://" + infra().REDIS.getHost() + ":" + infra().REDIS.getMappedPort(6379),
                "--marketplace.mq.enabled=true", "--marketplace.mq.name-server=" + NAMESRV));
        var process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile())).start();
        await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(250)).until(() -> !process.isAlive() || appended(log, offset).contains("Started ListingApplication"));
        assertThat(process.isAlive()).as("Listing startup; inspect %s", log).isTrue();
        running.add(process);
        return process;
    }

    /** Bytes appended after `offset`; the log grows by one line per consumed event. */
    static String appended(Path log, long offset) throws java.io.IOException {
        try (var channel = Files.newByteChannel(log)) {
            channel.position(offset);
            var buffer = java.nio.ByteBuffer.allocate((int) Math.max(0, channel.size() - offset));
            while (buffer.hasRemaining() && channel.read(buffer) > 0) { }
            return new String(buffer.array(), 0, buffer.position(), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    static void stop(Process process) throws Exception {
        if (process != null && process.isAlive()) {
            process.destroy();
            if (!process.waitFor(15, TimeUnit.SECONDS)) process.destroyForcibly().waitFor();
        }
    }

    /** SIGKILL: no graceful shutdown, so the consumer cannot persist offsets or finish a transaction. */
    static void kill(Process process) throws Exception {
        process.destroyForcibly().waitFor();
    }

    void mqadmin(String... arguments) throws Exception {
        var command = new ArrayList<>(List.of("env", "JAVA_OPT_EXT=-Xms32m -Xmx64m", "sh", "mqadmin"));
        command.addAll(List.of(arguments));
        var result = infra().BROKER.execInContainer(command.toArray(String[]::new));
        assertThat(result.getExitCode()).as(result.getStdout() + result.getStderr()).isZero();
    }

    // ------------------------------------------------------------------ workload

    /** One listing's lifecycle through the real beans: publish, offer, accept, pay, cancel = 7 outbox events. */
    void seedOne(UUID id, int i) throws Exception {
        UUID seller = Ids.newId(), buyer = Ids.newId();
        listing.update("INSERT INTO listings VALUES (?,?,'Desk','Desk','furniture','GOOD',9999,ARRAY['image'],'Carlton','DRAFT',1,0,false,"
                + "clock_timestamp(),clock_timestamp())", id, seller);
        authority.command(id, UUID.randomUUID(), new EligibilityCommand(seller, true, 0L));
        var offer = json.readValue(offers.execute(id, buyer, UUID.randomUUID(), OfferExecution.Operation.SUBMIT, 1200L + i % 1000).body(), Offer.class);
        var reservation = json.readValue(offers.execute(offer.id(), seller, UUID.randomUUID(), OfferExecution.Operation.ACCEPT, null).body(), TradeView.class);
        assertThat(trades.execute(reservation.id(), buyer, UUID.randomUUID(), TradeExecution.Operation.PAY).status()).isEqualTo(200);
        assertThat(trades.execute(reservation.id(), buyer, UUID.randomUUID(), TradeExecution.Operation.CANCEL).status()).isEqualTo(200);
    }

    double seed(List<UUID> ids) throws Exception {
        long began = System.nanoTime();
        try (var pool = Executors.newFixedThreadPool(writers)) {
            var futures = new ArrayList<Future<?>>();
            for (int i = 0; i < ids.size(); i++) {
                int index = i;
                futures.add(pool.submit(() -> { seedOne(ids.get(index), index); return null; }));
            }
            for (var future : futures) future.get();
        }
        return (System.nanoTime() - began) / 1e9;
    }

    void reconcileTrades(List<UUID> ids) throws Exception {
        try (var pool = Executors.newFixedThreadPool(writers)) {
            var futures = new ArrayList<Future<?>>();
            for (UUID id : ids)
                futures.add(pool.submit(() -> { TradeInvariants.check(trade, json, id, 3, "TradeReserved", "TradePaymentSimulated", "TradeCancelled"); return null; }));
            for (var future : futures) future.get();
        }
        assertThat(listing.queryForObject("SELECT count(*) FROM listings WHERE id = ANY(?) AND (status<>'AVAILABLE' OR tradability_version<>3)",
                Long.class, (Object) ids.toArray(UUID[]::new))).as("final projection equals authority").isZero();
    }

    /** Re-sends one event through a separate producer with its unchanged ID and payload. */
    void republish(RocketOutboxSender sender, UUID id, String payload) throws Exception {
        sender.send(new OutboxEvent(id, "ListingTradabilityChanged", payload, 1, "{}", "t2r2-replay"));
    }

    long deliveries(UUID event) {
        return listing.queryForObject("SELECT count(*) FROM t2r2_deliveries WHERE event_id=?", Long.class, event);
    }

    UUID eventFor(UUID listingId, long version) {
        return trade.queryForObject("SELECT event_id FROM outbox WHERE aggregate_id=? AND aggregate_version=? AND event_type='ListingTradabilityChanged'",
                UUID.class, listingId, version);
    }

    /** pid -> total CPU nanos; a restarted process appears with a new pid, so deltas pair by pid. */
    Map<String, Long> childCpu(List<Process> pubs) {
        var result = new LinkedHashMap<String, Long>();
        result.put("consumer:" + consumer.pid(), BenchHost.processCpuNanos(consumer));
        for (int i = 0; i < pubs.size(); i++) result.put("publisher-" + i + ":" + pubs.get(i).pid(), BenchHost.processCpuNanos(pubs.get(i)));
        return result;
    }

    // ------------------------------------------------------------------ one phase

    Map<String, Object> phase(String name, int rep, RocketOutboxSender replaySender, Map<String, MessageExt> dlq) throws Exception {
        var result = new LinkedHashMap<String, Object>();
        try {
            runPhase(name, rep, replaySender, dlq, result);
            result.put("status", "complete");
            return result;
        } catch (Exception | AssertionError failure) {
            // Later phases are scoped by start time and assume a drained system, so a failure ends the run.
            result.put("status", "failed");
            result.put("failure", failure.toString());
            throw failure;
        } finally {
            Files.writeString(output.resolve("phase-" + name + "-rep" + rep + ".json"), pretty.writeValueAsString(result) + "\n");
            System.out.println("T2R2 " + result.get("status") + " " + name + " rep" + rep + " " + result.get("reconciliation"));
        }
    }

    void runPhase(String name, int rep, RocketOutboxSender replaySender, Map<String, MessageExt> dlq, Map<String, Object> result) throws Exception {
        System.out.println("T2R2 START " + name + " rep" + rep);
        int count = name.equals("scale") ? (scaleEvents + 6) / 7 : faultTrades;
        var ids = new ArrayList<UUID>();
        for (int i = 0; i < count; i++) ids.add(Ids.newId());
        for (String file : List.of("crashed-event.txt", "ack-lost.txt", "failed-attempts.txt", "fail-listings.txt", "fail-active")) Files.deleteIfExists(work.resolve(file));
        result.put("phase", name);
        result.put("repetition", rep);
        result.put("trades", count);
        result.put("foreignLoadBefore", BenchHost.foreignLoad(EXPERIMENT));
        var selected = ids.subList(0, 5);
        if (name.equals("outbox-failed-replay")) {
            Files.write(work.resolve("fail-listings.txt"), selected.stream().map(UUID::toString).toList());
            Files.writeString(work.resolve("fail-active"), "on");
        }
        List<Process> pubs = switch (name) {
            case "crash-before-send" -> publishers("halt-before-send", "normal");
            case "lost-send-ack" -> publishers("producer-ack", "normal");
            case "crash-before-writeback" -> publishers("restart", "normal");
            case "out-of-order" -> publishers("delay-v2", "delay-v2");
            case "outbox-failed-replay" -> publishers("fail-selected", "fail-selected");
            default -> publishers("normal", "normal");
        };
        // Baselines first: a stopped container has no readable cgroup (its counters restart with it).
        var cpuBefore = BenchHost.cpuStats(containers);
        var jvmBefore = childCpu(pubs);
        if (name.equals("broker-down")) infra().BROKER.getDockerClient().stopContainerCmd(infra().BROKER.getContainerId()).exec();
        if (name.equals("consumer-crash-before-commit")) listing.update("INSERT INTO t2r2_hold VALUES (?)", ids.getFirst());
        if (name.equals("consumer-retry-dlq")) for (UUID id : selected) listing.update("INSERT INTO t2r2_fail VALUES (?)", id);
        // A slowed consumer (50 ms per projection) keeps pulled messages queued locally, so it still
        // commits some after the broker is paused; the pilot's consumer otherwise kept up (~200+/s).
        if (name.equals("consumer-crash-after-commit")) listing.update("INSERT INTO t2r2_slow VALUES (0.05)");
        long phaseStart = System.nanoTime();
        try (var ledger = new T2Ledger(trade, listing, Long.getLong("t2.sampleMs", 1000));
             var writer = Executors.newSingleThreadExecutor()) {
            var seeding = writer.submit(() -> seed(ids));
            if (!name.startsWith("crash-")) result.put("seedSeconds", seeding.get());
            var evidence = new LinkedHashMap<String, Object>();
            long repairAt;
            switch (name) {
                case "broker-down" -> {
                    long elapsed = System.nanoTime() - phaseStart;
                    Thread.sleep(Math.max(0, Duration.ofMinutes(outageMinutes).toMillis() - elapsed / 1_000_000));
                    evidence.put("brokerStoppedSeconds", (System.nanoTime() - phaseStart) / 1e9);
                    repairAt = System.nanoTime();
                    infra().BROKER.getDockerClient().startContainerCmd(infra().BROKER.getContainerId()).exec();
                }
                case "crash-before-send", "crash-before-writeback" -> {
                    var crashed = pubs.getFirst();
                    await().atMost(Duration.ofSeconds(60)).until(() -> !crashed.isAlive());
                    assertThat(crashed.exitValue()).isEqualTo(77);
                    UUID event = UUID.fromString(Files.readString(work.resolve("crashed-event.txt")).trim());
                    evidence.put("crashedEvent", event);
                    // Checked as soon as the worker exits, well inside the 60 s lease, while writes continue.
                    evidence.put("statusAfterCrash", trade.queryForObject("SELECT status FROM outbox WHERE event_id=?", String.class, event));
                    evidence.put("consumerDeliveriesAfterCrash", deliveries(event));
                    assertThat(evidence.get("statusAfterCrash")).isEqualTo("SENDING");
                    if (name.equals("crash-before-send")) assertThat(deliveries(event)).as("nothing reached the broker").isZero();
                    result.put("seedSeconds", seeding.get());
                    repairAt = System.nanoTime();
                    pubs.set(0, publisher(0, "normal")); // the real 60-second lease must expire first
                }
                case "consumer-crash-before-commit" -> {
                    // The consumer transaction for the first listing is inside its projection UPDATE.
                    // Every snapshot of the held listing blocks inside its consumer transaction, so none can commit.
                    await().atMost(Duration.ofSeconds(120)).until(() -> listing.queryForObject(
                            "SELECT count(*) FROM pg_stat_activity WHERE wait_event='PgSleep'", Integer.class) >= 1);
                    var held = List.of(eventFor(ids.getFirst(), 1), eventFor(ids.getFirst(), 2), eventFor(ids.getFirst(), 3));
                    kill(consumer);
                    evidence.put("terminatedBackends", listing.queryForList(
                            "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE wait_event='PgSleep'").size());
                    listing.update("DELETE FROM t2r2_hold");
                    evidence.put("heldEvents", held);
                    evidence.put("inboxRowsForHeldListingAfterKill", listing.queryForObject("SELECT count(*) FROM inbox WHERE event_id = ANY(?)",
                            Long.class, (Object) held.toArray(UUID[]::new)));
                    assertThat(evidence.get("inboxRowsForHeldListingAfterKill")).isEqualTo(0L);
                    repairAt = System.nanoTime();
                    consumer = consumer();
                }
                case "consumer-crash-after-commit" -> {
                    // Kill mid-stream, after a sixth of the phase's 3*count projection events committed.
                    await().atMost(Duration.ofSeconds(120)).until(() -> ledger.projectionEvents() - ledger.unprocessed() >= count / 2);
                    // Pull requests piggy-back offset commits, so pause the broker: the consumer keeps committing
                    // already-pulled messages in its DB but cannot report their offsets. Then SIGKILL it.
                    var docker = infra().BROKER.getDockerClient();
                    long processedAtPause = ledger.projectionEvents() - ledger.unprocessed();
                    docker.pauseContainerCmd(infra().BROKER.getContainerId()).exec();
                    try {
                        await().atMost(Duration.ofSeconds(30)).until(() -> listing.queryForObject(
                                "SELECT count(*) FROM inbox WHERE received_at>=?", Long.class, ledger.listingStart) >= processedAtPause + 20);
                        evidence.put("committedWhileBrokerPaused", listing.queryForObject(
                                "SELECT count(*) FROM inbox WHERE received_at>=?", Long.class, ledger.listingStart) - processedAtPause);
                        kill(consumer);
                    } finally {
                        listing.update("DELETE FROM t2r2_slow");
                        docker.unpauseContainerCmd(infra().BROKER.getContainerId()).exec();
                    }
                    repairAt = System.nanoTime();
                    consumer = consumer();
                }
                case "consumer-retry-dlq" -> {
                    // 5 listings x 3 snapshots fail every reconsume until the broker moves them to the DLQ.
                    var expected = new HashSet<UUID>();
                    for (UUID id : selected) for (long v = 1; v <= 3; v++) expected.add(eventFor(id, v));
                    long waitStart = System.nanoTime();
                    await().atMost(Duration.ofMinutes(10)).pollInterval(Duration.ofSeconds(1))
                            .until(() -> expected.stream().allMatch(e -> dlq.containsKey(e.toString())));
                    evidence.put("secondsUntilAllInDlq", (System.nanoTime() - waitStart) / 1e9);
                    evidence.put("dlqMessages", expected.size());
                    evidence.put("reconsumeTimes", expected.stream().map(e -> dlq.get(e.toString()).getReconsumeTimes()).distinct().toList());
                    listing.update("DELETE FROM t2r2_fail");
                    repairAt = System.nanoTime();
                    for (UUID event : expected) {
                        var message = dlq.get(event.toString());
                        String body = new String(message.getBody(), java.nio.charset.StandardCharsets.UTF_8);
                        assertThat(json.readTree(body).get("eventId").asText()).isEqualTo(event.toString());
                        republish(replaySender, event, body);
                    }
                }
                case "outbox-failed-replay" -> {
                    var failing = new HashSet<UUID>();
                    for (UUID id : selected) failing.add(eventFor(id, 1));
                    long waitStart = System.nanoTime();
                    // Real backoff to attempt 10 is about 8.5-17 minutes; nothing is accelerated in SQL.
                    await().atMost(Duration.ofMinutes(25)).pollInterval(Duration.ofSeconds(5)).until(() -> failing.stream().allMatch(e ->
                            "FAILED".equals(trade.queryForObject("SELECT status FROM outbox WHERE event_id=?", String.class, e))));
                    evidence.put("secondsUntilFailed", (System.nanoTime() - waitStart) / 1e9);
                    var before = new HashMap<UUID, String>();
                    for (UUID e : failing) before.put(e, trade.queryForObject("SELECT payload::text FROM outbox WHERE event_id=?", String.class, e));
                    Files.deleteIfExists(work.resolve("fail-active"));
                    repairAt = System.nanoTime();
                    infra().TRADE_PG.copyFileToContainer(MountableFile.forHostPath(Path.of("scripts/replay-outbox.sql")), "/tmp/replay-outbox.sql");
                    for (UUID e : failing) {
                        var replay = infra().TRADE_PG.execInContainer("psql", "-U", infra().TRADE_PG.getUsername(), "-d", infra().TRADE_PG.getDatabaseName(),
                                "-v", "ON_ERROR_STOP=1", "-v", "event_id=" + e, "-f", "/tmp/replay-outbox.sql");
                        assertThat(replay.getExitCode()).as(replay.getStderr()).isZero();
                        assertThat(replay.getStdout()).contains(e.toString()).contains("PENDING");
                    }
                    evidence.put("replayedEvents", failing.size());
                    evidence.put("payloadsUnchanged", failing.stream().allMatch(e -> before.get(e).equals(
                            trade.queryForObject("SELECT payload::text FROM outbox WHERE event_id=?", String.class, e))));
                    assertThat(evidence.get("payloadsUnchanged")).isEqualTo(true);
                    evidence.put("failedEvents", failing);
                }
                default -> repairAt = System.nanoTime(); // scale, lost-send-ack, out-of-order, duplicate: clock starts after seeding
            }
            int window = name.equals("scale") ? scaleWindowSeconds : windowSeconds;
            await().atMost(Duration.ofSeconds(window)).pollInterval(Duration.ofSeconds(1)).until(ledger::drained);
            double recovery = (System.nanoTime() - repairAt) / 1e9;
            if (name.equals("duplicate")) {
                long replayStart = System.nanoTime();
                var events = ledger.events();
                for (var e : events)
                    republish(replaySender, e.id(), trade.queryForObject("SELECT payload::text FROM outbox WHERE event_id=?", String.class, e.id()));
                await().atMost(Duration.ofSeconds(120)).until(() -> listing.queryForObject("SELECT count(*) FROM (SELECT event_id FROM t2r2_deliveries"
                        + " WHERE event_id = ANY(?) GROUP BY event_id HAVING count(*)>=2) x", Long.class,
                        (Object) events.stream().map(T2Ledger.Event::id).toArray(UUID[]::new)) == events.size());
                evidence.put("republished", events.size());
                evidence.put("replaySeconds", (System.nanoTime() - replayStart) / 1e9);
            }
            if (name.equals("lost-send-ack")) {
                var lost = Files.readAllLines(work.resolve("ack-lost.txt")).stream().map(UUID::fromString).toList();
                await().atMost(Duration.ofSeconds(60)).until(() -> lost.stream().allMatch(e -> deliveries(e) >= 2));
                evidence.put("ackLostEvents", lost.size());
            }
            if (name.startsWith("crash-")) {
                UUID event = (UUID) evidence.get("crashedEvent");
                evidence.put("attemptsOfCrashedEvent", trade.queryForObject("SELECT attempts FROM outbox WHERE event_id=?", Integer.class, event));
                evidence.put("consumerDeliveriesOfCrashedEvent", deliveries(event));
                assertThat((Integer) evidence.get("attemptsOfCrashedEvent")).as("reclaimed after the lease").isGreaterThanOrEqualTo(2);
                if (name.equals("crash-before-send")) assertThat(deliveries(event)).as("first delivery is the resend").isEqualTo(1);
                else assertThat(deliveries(event)).as("original send plus resend with the same ID").isGreaterThanOrEqualTo(2);
            }
            if (name.equals("consumer-crash-before-commit")) {
                // Each was published once (attempts) yet committed after the restart: broker redelivery, not a resend.
                @SuppressWarnings("unchecked") var held = (List<UUID>) evidence.get("heldEvents");
                evidence.put("heldEventAttempts", held.stream().map(e -> trade.queryForObject("SELECT attempts FROM outbox WHERE event_id=?", Integer.class, e)).toList());
                evidence.put("heldEventInboxRows", listing.queryForObject("SELECT count(*) FROM inbox WHERE event_id = ANY(?)", Long.class,
                        (Object) held.toArray(UUID[]::new)));
                assertThat((List<?>) evidence.get("heldEventAttempts")).as("published once each").allMatch(a -> a.equals(1));
                assertThat(evidence.get("heldEventInboxRows")).isEqualTo(3L);
            }
            result.put("repairToDrainedSeconds", recovery);
            result.put("recoveryWindowSeconds", window);
            result.put("evidence", evidence);
            var reconciliation = ledger.reconcile(output.resolve("latency-" + name + "-rep" + rep + ".csv.gz"));
            ledger.writeBacklog(output.resolve("backlog-" + name + "-rep" + rep + ".csv"));
            result.put("reconciliation", reconciliation);
            assertThat(reconciliation.get("missing")).isEqualTo(0L);
            assertThat(reconciliation.get("extra")).isEqualTo(0L);
            assertThat(reconciliation.get("unsent")).isEqualTo(0L);
            assertThat(reconciliation.get("duplicateEffects")).isEqualTo(0L);
            assertThat(reconciliation.get("projectionRegressions")).isEqualTo(0L);
            if (name.equals("consumer-crash-after-commit"))
                assertThat((Long) reconciliation.get("duplicateDeliveryAttempts")).as("SIGKILL left committed but unacknowledged messages to redeliver").isPositive();
            if (name.equals("out-of-order"))
                assertThat((Long) reconciliation.get("reorderedListings")).as("reordering actually happened").isPositive();
            long reconcileStart = System.nanoTime();
            reconcileTrades(ids);
            result.put("tradeInvariantSeconds", (System.nanoTime() - reconcileStart) / 1e9);
            result.put("childJvmCpuNanos", Map.of("before", jvmBefore, "after", childCpu(pubs)));
        } finally {
            for (var p : pubs) { stop(p); running.remove(p); }
        }
        var cpuAfter = BenchHost.cpuStats(containers);
        result.put("cpuStat", Map.of("before", cpuBefore, "after", cpuAfter));
        result.put("foreignLoadAfter", BenchHost.foreignLoad(EXPERIMENT));
        result.put("phaseSeconds", (System.nanoTime() - phaseStart) / 1e9);
    }

    @Test
    void roundTwo() throws Exception {
        Files.createDirectories(work);
        Files.createDirectories(output);
        containers.putAll(Map.of("trade-pg", infra().TRADE_PG, "listing-pg", infra().LISTING_PG, "redis", infra().REDIS, "namesrv", infra().NAMESRV_CONTAINER, "broker", infra().BROKER));
        var pool = new com.zaxxer.hikari.HikariDataSource();
        pool.setJdbcUrl(infra().LISTING_PG.getJdbcUrl());
        pool.setUsername(infra().LISTING_PG.getUsername());
        pool.setPassword(infra().LISTING_PG.getPassword());
        pool.setMaximumPoolSize(writers + 2);
        listing = new JdbcTemplate(pool);
        Flyway.configure().dataSource(pool).locations("filesystem:../marketplace-listing/src/main/resources/db/migration").load().migrate();
        T2Ledger.install(trade, listing);
        for (String topic : List.of(TOPIC, "trade_lifecycle_v1", "trade_expiration_v1"))
            mqadmin("updateTopic", "-n", "namesrv:9876", "-b", "127.0.0.1:33911", "-t", topic, "-r", "1", "-w", "1");
        // Readable DLQ (the broker would otherwise create it write-only on first dead letter).
        mqadmin("updateTopic", "-n", "namesrv:9876", "-b", "127.0.0.1:33911", "-t", DLQ, "-r", "1", "-w", "1", "-p", "6");
        var environment = BenchHost.environment(EXPERIMENT);
        environment.put("postgres", trade.queryForObject("SELECT version()", String.class));
        environment.put("images", Map.of("postgres", "postgres:17", "rocketmq", "apache/rocketmq:5.3.2", "redis", "redis:7.4"));
        environment.put("cpusets", containers.entrySet().stream().collect(java.util.stream.Collectors.toMap(Map.Entry::getKey,
                e -> e.getValue().getContainerInfo().getHostConfig().getCpusetCpus())));
        environment.put("childHeaps", "publishers/consumer -Xmx160m, host JVMs, not pinned");
        environment.put("brokerMessageDelayLevel", "1s x18 (test-only; shortens reconsume/DLQ timing)");
        environment.put("parameters", Map.of("reps", repetitions, "scaleEvents", scaleEvents, "faultTrades", faultTrades, "writers", writers,
                "publishers", publishers, "pollMs", pollMs, "brokerMinutes", outageMinutes, "recoverySeconds", windowSeconds,
                "scaleWindowSeconds", scaleWindowSeconds, "failedReps", failedReps));
        environment.put("firstRep", firstRep);
        environment.put("testOnlyIndexes", trade.queryForList(
                "SELECT indexname FROM pg_indexes WHERE schemaname='public' AND indexname LIKE 't2r2\\_%' ORDER BY 1", String.class));
        environment.put("phases", phases);
        Files.writeString(output.resolve("environment.json"), pretty.writeValueAsString(environment) + "\n");
        var replayTemplate = new RocketMQTemplate();
        var producer = new DefaultMQProducer("t2r2-replay-" + Ids.newId());
        producer.setNamesrvAddr(NAMESRV);
        replayTemplate.setProducer(producer);
        replayTemplate.afterPropertiesSet();
        var replaySender = new RocketOutboxSender(replayTemplate, json, new com.melbournemarketplace.common.MessageTelemetry(
                io.micrometer.tracing.Tracer.NOOP, io.micrometer.tracing.propagation.Propagator.NOOP), new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        // Collects dead letters by message key (= eventId); consuming them does not replay anything.
        var dlq = new ConcurrentHashMap<String, MessageExt>();
        var dlqReader = new DefaultMQPushConsumer("t2r2-dlq-reader");
        dlqReader.setNamesrvAddr(NAMESRV);
        dlqReader.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        dlqReader.subscribe(DLQ, "*");
        dlqReader.registerMessageListener((MessageListenerConcurrently) (messages, context) -> {
            messages.forEach(m -> dlq.put(m.getKeys(), m));
            return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
        });
        dlqReader.start();
        var results = new ArrayList<Map<String, Object>>();
        try {
            consumer = consumer();
            for (int rep = firstRep; rep <= repetitions; rep++)
                for (String name : phases)
                    if (!name.equals("outbox-failed-replay") || rep <= failedReps)
                        results.add(phase(name, rep, replaySender, dlq));
        } finally {
            for (var p : running) stop(p);
            dlqReader.shutdown();
            replayTemplate.destroy();
            pool.close();
        }
        Files.writeString(output.resolve("summary.json"), pretty.writeValueAsString(summarize(results)) + "\n");
    }

    Map<String, Object> summarize(List<Map<String, Object>> results) {
        var summary = new LinkedHashMap<String, Object>();
        for (String name : phases) {
            var runs = results.stream().filter(r -> r.get("phase").equals(name)).toList();
            if (runs.isEmpty()) continue;
            var phase = new LinkedHashMap<String, Object>();
            phase.put("repairToDrainedSeconds", BenchStats.spread(runs.stream().map(r -> ((Number) r.get("repairToDrainedSeconds")).doubleValue()).toList()));
            for (String metric : List.of("peakUnsent", "peakUnprocessed", "outboxRetries", "duplicateDeliveryAttempts", "publishPerSecond")) {
                var values = runs.stream().map(r -> (Number) ((Map<?, ?>) r.get("reconciliation")).get(metric)).filter(Objects::nonNull)
                        .map(Number::doubleValue).toList();
                if (!values.isEmpty()) phase.put(metric, BenchStats.spread(values));
            }
            for (String quantile : List.of("p50Millis", "p95Millis", "p99Millis", "maxMillis"))
                phase.put("endToEnd." + quantile, BenchStats.spread(runs.stream().map(r -> ((Number) ((Map<?, ?>) ((Map<?, ?>) r.get("reconciliation"))
                        .get("endToEndLatency")).get(quantile)).doubleValue()).toList()));
            phase.put("missingExtraUnsentDuplicateEffects", runs.stream().map(r -> {
                var c = (Map<?, ?>) r.get("reconciliation");
                return List.of(c.get("missing"), c.get("extra"), c.get("unsent"), c.get("duplicateEffects"));
            }).toList());
            summary.put(name, phase);
        }
        return summary;
    }
}
