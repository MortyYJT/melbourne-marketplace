package com.melbournemarketplace.listing;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.testcontainers.containers.*;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.MountableFile;

import java.nio.file.*;
import java.sql.DriverManager;
import java.time.*;
import java.util.*;

/**
 * Opt-in (profile t3-http): cache groups A, B and E over real HTTP.
 *
 * <p>Everything runs in Docker on dedicated VM CPUs: the Listing service (server-lite JVM flags,
 * Tomcat 50, Hikari 5) on cpuset 0-1, PostgreSQL on 2-3, the cache Redis on 4 and the open-loop
 * generator (T3HttpLoad, its own JVM) on 5-8. The generator calls the public detail endpoint
 * directly (no gateway, so no gateway rate limits); Listing's own hot-key governance is off.
 * For each group the offered rate climbs a ladder until a step misses the bound; there is no
 * ceiling below the group's limit.
 */
class T3HttpIT {
    static final Path ROOT = Path.of("..").toAbsolutePath().normalize();
    static final Path OUT =
            Path.of(System.getProperty("t3h.output", "../docs/experiments/results/resume-remeasure-2/cache-http"));
    static final List<String> GROUPS = List.of(System.getProperty("t3h.groups", "A,B,E").split(","));
    static final List<Integer> RATES =
            Arrays.stream(System.getProperty("t3h.rates", "1000,2000,4000,6000,8000,10000,12000,14000,16000,18000,20000,25000,30000,35000,40000,50000").split(","))
                    .map(Integer::valueOf).toList();
    static final int REPEATS = Integer.getInteger("t3h.repeats", 3),
            KEYS = Integer.getInteger("t3h.keys", 50_000),
            WARM = Integer.getInteger("t3h.warmSeconds", 10),
            SECONDS = Integer.getInteger("t3h.seconds", 20),
            WRITE_EVERY = Integer.getInteger("t3h.writeEvery", 100),
            PREWARM = Integer.getInteger("t3h.prewarmSeconds", 20);
    static final double ZIPF = Double.parseDouble(System.getProperty("t3h.zipf", "0.99")),
            BOUND_MS = Double.parseDouble(System.getProperty("t3h.p99BoundMs", "100"));
    static final String LISTING_CPUS = "0,1", PG_CPUS = "2,3", REDIS_CPUS = "4", LOAD_CPUS = "5,6,7,8";
    static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void compareGroupsOverHttp() throws Exception {
        Files.createDirectories(OUT);
        var csv = OUT.resolve("measurements.csv");
        if (!Files.exists(csv))
            Files.writeString(csv, "run,group,rate,repeat,started_utc,loadavg_1m,listing_cpu_cores,expected_reads,reads_ok,"
                    + "read_errors,dropped,incomplete,achieved_rps,p50_ms,p95_ms,p99_ms,p999_ms,max_ms,max_dispatch_lag_ms,"
                    + "max_in_flight,selects,redis_commands,redis_evicted,writes_ok,write_errors,sustained,statuses\n");
        try (var network = Network.newNetwork();
                var pg = pinned(new PostgreSQLContainer<>("postgres:17"), PG_CPUS, 384)
                        .withNetwork(network).withNetworkAliases("pg")
                        .withCommand("postgres", "-c", "shared_buffers=64MB", "-c", "max_connections=50",
                                "-c", "shared_preload_libraries=pg_stat_statements", "-c", "pg_stat_statements.track=all");
                var redis = pinned(new GenericContainer<>("redis:7.4"), REDIS_CPUS, 16)
                        .withNetwork(network).withNetworkAliases("redis").withExposedPorts(6379)
                        .withCommand("redis-server", "--maxmemory", "8mb", "--maxmemory-policy", "allkeys-lru",
                                "--save", "", "--appendonly", "no");
                var load = classpathContainer(network, LOAD_CPUS, 1024).withCommand("sleep", "infinity")) {
            pg.start();
            redis.start();
            load.start();
            environment(pg, redis);
            for (int repeat = 1; repeat <= REPEATS; repeat++) {
                // Rotate the group order per repetition so no group always runs first.
                var order = new ArrayList<>(GROUPS);
                Collections.rotate(order, -(repeat - 1));
                for (String group : order) runGroup(group, repeat, network, pg, redis, load, csv);
            }
        }
    }

    void runGroup(String group, int repeat, Network network, PostgreSQLContainer<?> pg,
            GenericContainer<?> redis, GenericContainer<?> load, Path csv) throws Exception {
        try (var listing = service(network, group)) {
            listing.start();
            seed(pg);
            redis.execInContainer("redis-cli", "FLUSHALL");
            // Discarded service warm-up (JIT, pools, caches) so the first ladder step is not a cold start.
            load.execInContainer("java", "-Xmx768m", "-XX:+UseParallelGC", "-cp", CLASSPATH, T3HttpLoad.class.getName(),
                    "--url=http://listing:8080", "--jdbc=jdbc:postgresql://pg:5432/test", "--redis=redis:6379",
                    "--rate=" + RATES.getFirst(), "--warm=" + PREWARM, "--seconds=1", "--keys=" + KEYS, "--zipf=" + ZIPF,
                    "--writeEvery=" + WRITE_EVERY, "--seed=" + repeat);
            redis.execInContainer("redis-cli", "CONFIG", "RESETSTAT");
            for (int rate : RATES) {
                String run = group + "-" + rate + "-" + repeat;
                String started = Instant.now().toString(), loadavg = loadAverage();
                var cpuBefore = cpuMicros(listing);
                long wallBefore = System.nanoTime();
                var exec = load.execInContainer("java", "-Xmx768m", "-XX:+UseParallelGC", "-cp", CLASSPATH,
                        T3HttpLoad.class.getName(), "--url=http://listing:8080",
                        "--jdbc=jdbc:postgresql://pg:5432/test", "--redis=redis:6379", "--rate=" + rate,
                        "--warm=" + WARM, "--seconds=" + SECONDS, "--keys=" + KEYS, "--zipf=" + ZIPF,
                        "--writeEvery=" + WRITE_EVERY, "--seed=" + (1000L * repeat + rate));
                double cores = (cpuMicros(listing) - cpuBefore) / 1e6 / ((System.nanoTime() - wallBefore) / 1e9);
                String line = exec.getStdout().lines().filter(l -> l.startsWith("RESULT ")).findFirst()
                        .orElseThrow(() -> new IllegalStateException(run + " generator failed:\n" + exec.getStderr()));
                var r = JSON.readTree(line.substring(7));
                boolean sustained = r.path("incomplete").asLong() == 0 && r.path("dropped").asLong() == 0
                        && r.path("readErrors").asLong() == 0 && !r.path("p99Ms").isNull()
                        && r.path("p99Ms").asDouble() <= BOUND_MS;
                String row = String.join(",", run, group, Integer.toString(rate), Integer.toString(repeat), started,
                        loadavg, String.format(Locale.ROOT, "%.3f", cores),
                        r.path("expectedReads").asText(), r.path("readsOk").asText(), r.path("readErrors").asText(),
                        r.path("dropped").asText(), r.path("incomplete").asText(),
                        String.format(Locale.ROOT, "%.1f", r.path("achievedReadsPerSecond").asDouble()),
                        r.path("p50Ms").asText(), r.path("p95Ms").asText(), r.path("p99Ms").asText(),
                        r.path("p999Ms").asText(), r.path("maxMs").asText(), r.path("maxDispatchLagMs").asText(),
                        r.path("maxInFlight").asText(), r.path("selects").asText(), r.path("redisCommands").asText(),
                        r.path("redisEvicted").asText(), r.path("writesOk").asText(), r.path("writeErrors").asText(),
                        Boolean.toString(sustained), "\"" + r.path("statuses").toString().replace("\"", "'") + "\"");
                Files.writeString(csv, row + "\n", StandardOpenOption.APPEND);
                // Which Redis commands each group issues (cumulative since the group's FLUSHALL/CONFIG RESETSTAT).
                Files.writeString(OUT.resolve("redis-commandstats.txt"), "## " + run + "\n"
                        + redis.execInContainer("redis-cli", "INFO", "commandstats").getStdout().replace("\r", ""),
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                System.out.println("T3H " + row);
                // The ladder stops at the first step that misses the bound: that is this group's limit.
                if (!sustained) break;
            }
            Files.writeString(OUT.resolve("listing-" + group + "-" + repeat + ".log"), listing.getLogs());
        }
    }

    static final String CLASSPATH = "/app/classes:/app/test-classes:/app/lib/*";

    static <T extends GenericContainer<?>> T pinned(T container, String cpus, long memoryMiB) {
        container.withLabel("marketplace.experiment", "t3-http").withCreateContainerCmdModifier(c -> c.getHostConfig()
                .withCpusetCpus(cpus).withMemory(memoryMiB * 1024 * 1024));
        return container;
    }

    static GenericContainer<?> classpathContainer(Network network, String cpus, long memoryMiB) {
        var target = ROOT.resolve("marketplace-listing/target");
        // Copied in at creation, not bind-mounted: Docker Desktop file sharing intermittently hid
        // class files from the JVM (ClassNotFoundException in two pilot starts).
        return pinned(new GenericContainer<>("eclipse-temurin:21-jre"), cpus, memoryMiB).withNetwork(network)
                .withCopyFileToContainer(MountableFile.forHostPath(target.resolve("classes")), "/app/classes")
                .withCopyFileToContainer(MountableFile.forHostPath(target.resolve("test-classes")), "/app/test-classes")
                .withCopyFileToContainer(MountableFile.forHostPath(target.resolve("t3http-lib")), "/app/lib");
    }

    /** Server-lite JVM flags and pools, as deploy/compose.server-lite.yaml runs Listing. */
    static GenericContainer<?> service(Network network, String group) {
        return classpathContainer(network, LISTING_CPUS, 384).withNetworkAliases("listing").withExposedPorts(8080)
                .withCommand("java", "-Xmx160m", "-XX:+UseSerialGC", "-XX:MaxMetaspaceSize=96m",
                        "-XX:MaxDirectMemorySize=32m", "-XX:ReservedCodeCacheSize=48m", "-Xss512k",
                        "-XX:ActiveProcessorCount=2", "-cp", CLASSPATH, T3HttpService.class.getName(),
                        "--server.port=8080", "--server.tomcat.threads.max=50",
                        "--spring.datasource.url=jdbc:postgresql://pg:5432/test",
                        "--spring.datasource.username=test", "--spring.datasource.password=test",
                        "--spring.datasource.hikari.maximum-pool-size=5", "--spring.datasource.hikari.minimum-idle=1",
                        "--marketplace.redis.address=redis://redis:6379",
                        "--marketplace.governance.enabled=false", "--marketplace.mq.enabled=false",
                        "--management.tracing.enabled=false", "--marketplace.internal-token=t3-local-only",
                        "--marketplace.auth.jwk-set-uri=http://localhost:9/jwks",
                        "--logging.level.root=WARN",
                        "--t3.group=" + group, "--t3.variant=" + !group.equals("E"))
                .waitingFor(Wait.forHttp("/actuator/health").forPort(8080).withStartupTimeout(Duration.ofMinutes(2)));
    }

    /** Fresh catalogue per group: KEYS AVAILABLE listings, ~500-character descriptions as in T3. */
    static void seed(PostgreSQLContainer<?> pg) throws Exception {
        try (var c = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
                var s = c.createStatement()) {
            s.execute("TRUNCATE listings,inbox,idempotency_keys");
            s.execute("INSERT INTO listings(id,seller_id,title,description,category,condition,price_cents,image_refs,"
                    + "suburb,status,content_version,tradability_version,archived,created_at,updated_at) "
                    + "SELECT md5('t3http-'||i)::uuid,'01950000-0000-7000-8000-000000000001','r-1',"
                    + "'Synthetic description '||repeat('desk ',100),'furniture','GOOD',100,ARRAY['image'],'Carlton',"
                    + "'AVAILABLE',1,1,false,now(),now() FROM generate_series(0," + (KEYS - 1) + ") i");
            s.execute("VACUUM ANALYZE listings");
            s.execute("CREATE EXTENSION IF NOT EXISTS pg_stat_statements");
            s.execute("SELECT pg_stat_statements_reset()");
        }
    }

    static long cpuMicros(GenericContainer<?> container) throws Exception {
        var stat = container.execInContainer("cat", "/sys/fs/cgroup/cpu.stat").getStdout();
        return stat.lines().filter(l -> l.startsWith("usage_usec")).mapToLong(l -> Long.parseLong(l.split("\\s+")[1]))
                .findFirst().orElseThrow();
    }

    static String loadAverage() throws Exception {
        var process = new ProcessBuilder("sysctl", "-n", "vm.loadavg").start();
        String text = new String(process.getInputStream().readAllBytes()).trim();
        process.waitFor();
        return text.replace("{", "").replace("}", "").trim().split("\\s+")[0];
    }

    void environment(PostgreSQLContainer<?> pg, GenericContainer<?> redis) throws Exception {
        Files.writeString(OUT.resolve("environment.txt"), "java=" + System.getProperty("java.runtime.version")
                + "\nlayout=Listing service container (eclipse-temurin:21-jre, cpuset " + LISTING_CPUS
                + ", 384 MiB, -Xmx160m SerialGC ActiveProcessorCount=2, Tomcat 50, Hikari 5) <- HTTP <- generator container (own JVM, cpuset "
                + LOAD_CPUS + "); PG cpuset " + PG_CPUS + " 384 MiB shared_buffers=64MB pg_stat_statements; Redis cpuset "
                + REDIS_CPUS + " 16 MiB maxmemory 8mb allkeys-lru"
                + "\npath=generator -> Listing GET /api/v1/listings/{id} directly (no gateway); Listing governance (hot keys) off"
                + "\ngroups=" + GROUPS + " keys=" + KEYS + " zipf=" + ZIPF + " write_every=" + WRITE_EVERY
                + " (writes = " + String.format(Locale.ROOT, "%.1f", 100.0 / WRITE_EVERY) + "% of arrivals, Zipf-chosen keys)"
                + "\nrates=" + RATES + " warm_s=" + WARM + " measure_s=" + SECONDS + " repeats=" + REPEATS
                + " p99_bound_ms=" + BOUND_MS + " prewarm_s=" + PREWARM + " generator_connections=100 (requests beyond that wait client-side; the wait counts)"
                + "\npostgres=" + pg.execInContainer("postgres", "--version").getStdout().trim()
                + "\nredis=" + redis.execInContainer("redis-server", "--version").getStdout().trim() + "\n");
    }
}
