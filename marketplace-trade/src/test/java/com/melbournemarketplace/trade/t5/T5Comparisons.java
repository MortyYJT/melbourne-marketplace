package com.melbournemarketplace.trade.t5;

import java.io.PrintWriter;
import java.nio.file.Files;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Executors;
import org.testcontainers.containers.GenericContainer;

/** Supplementary T5 comparisons; test-only, never production algorithms. */
final class T5Comparisons {
    // Fixed window: one counter per server-time window.
    static final String FIXED = """
            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            local window = tonumber(ARGV[2])
            local key = KEYS[1] .. ':' .. math.floor(now / window)
            local n = redis.call('INCR', key)
            if n == 1 then redis.call('PEXPIRE', key, window * 2) end
            if n <= tonumber(ARGV[1]) then return 0 end
            return 1
            """;
    // Sliding log: one sorted-set member per admitted request in the trailing window.
    static final String SLIDING = """
            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000000 + tonumber(t[2])
            local window = tonumber(ARGV[2]) * 1000
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now - window)
            if redis.call('ZCARD', KEYS[1]) >= tonumber(ARGV[1]) then return 1 end
            redis.call('ZADD', KEYS[1], now, ARGV[3])
            redis.call('PEXPIRE', KEYS[1], tonumber(ARGV[2]))
            return 0
            """;
    static final int LIMIT = 50, WINDOW_MS = 1000;

    record Arrival(double ms) {}

    /** Deterministic open-loop schedules in milliseconds, aligned to server window boundaries at 0, 1000, ... */
    static Map<String, List<Arrival>> patterns() {
        var result = new LinkedHashMap<String, List<Arrival>>();
        var steady = new ArrayList<Arrival>();
        for (int i = 0; i < 1000; i++) steady.add(new Arrival(i * 10.0));            // 100/s for 10 s
        result.put("steady-2x", steady);
        var boundary = new ArrayList<Arrival>();
        for (int pair = 0; pair < 5; pair++) {
            double edge = 1000 + pair * 2000;                                          // straddle a window edge
            for (int i = 0; i < 50; i++) boundary.add(new Arrival(edge - 50 + i));
            for (int i = 0; i < 50; i++) boundary.add(new Arrival(edge + i));
        }
        result.put("boundary-burst", boundary);
        var onOff = new ArrayList<Arrival>();
        for (int cycle = 0; cycle < 5; cycle++)
            for (int i = 0; i < 100; i++) onOff.add(new Arrival(cycle * 2000 + i * 5.0)); // 200/s for 0.5 s, idle 1.5 s
        result.put("on-off", onOff);
        return result;
    }

    static void runAlgorithms(int repeats) throws Exception {
        var tokenBucket = Files.readString(T5Environment.ROOT.resolve(
                "marketplace-gateway/src/main/resources/governance/token-bucket.lua"));
        try (var redis = new GenericContainer<>("redis:7.4").withExposedPorts(6379)
                .withCommand("redis-server", "--maxmemory", "8mb", "--maxmemory-policy", "allkeys-lru", "--save", "", "--appendonly", "no")
                .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withMemory(16L * 1024 * 1024))) {
            redis.start();
            try (var client = new T5Redis(redis.getHost(), redis.getMappedPort(6379));
                 var out = new PrintWriter(Files.newBufferedWriter(T5Environment.RESULTS.resolve("algorithms.csv")));
                 var memory = new PrintWriter(Files.newBufferedWriter(T5Environment.RESULTS.resolve("algorithms-memory.csv")))) {
                out.println("pattern,algorithm,repeat,scheduled_ms,sent_ms,latency_us,admitted");
                memory.println("pattern,algorithm,repeat,key_bytes");
                var shas = Map.of("fixed-window", (String) client.call("SCRIPT", "LOAD", FIXED),
                        "sliding-log", (String) client.call("SCRIPT", "LOAD", SLIDING),
                        "token-bucket", (String) client.call("SCRIPT", "LOAD", tokenBucket));
                for (int repeat = 1; repeat <= repeats; repeat++)
                    for (var pattern : patterns().entrySet())
                        for (String algorithm : List.of("fixed-window", "sliding-log", "token-bucket")) {
                            String key = "t5:" + algorithm + ":" + pattern.getKey() + ":" + repeat;
                            // Align local schedule 0 with a server-time second so fixed windows start at 0, 1000, ...
                            var time = (List<?>) client.call("TIME");
                            long serverUs = Long.parseLong((String) time.get(0)) * 1_000_000 + Long.parseLong((String) time.get(1));
                            long start = System.nanoTime() + (1_000_000 - serverUs % 1_000_000) * 1000 + 1_000_000_000L;
                            long sequence = 0;
                            for (var arrival : pattern.getValue()) {
                                T5Workload.until(start + (long) (arrival.ms() * 1e6));
                                long sent = System.nanoTime();
                                Object decision = switch (algorithm) {
                                    case "fixed-window" -> client.call("EVALSHA", shas.get(algorithm), "1", key, Integer.toString(LIMIT), Integer.toString(WINDOW_MS));
                                    case "sliding-log" -> client.call("EVALSHA", shas.get(algorithm), "1", key, Integer.toString(LIMIT), Integer.toString(WINDOW_MS), Long.toString(sequence++));
                                    default -> client.call("EVALSHA", shas.get(algorithm), "1", key, Double.toString(LIMIT * 1000.0 / WINDOW_MS), Integer.toString(LIMIT));
                                };
                                long done = System.nanoTime();
                                out.printf(Locale.ROOT, "%s,%s,%d,%.3f,%.3f,%.1f,%s%n", pattern.getKey(), algorithm, repeat, arrival.ms(),
                                        (sent - start) / 1e6, (done - sent) / 1e3, ((Long) decision) == 0);
                            }
                            // Fixed window keys are per window; report the current one (same size for every window).
                            String measured = algorithm.equals("fixed-window") ? firstKey(client, key + ":*") : key;
                            Object bytes = measured == null ? null : client.call("MEMORY", "USAGE", measured);
                            memory.printf(Locale.ROOT, "%s,%s,%d,%s%n", pattern.getKey(), algorithm, repeat, bytes == null ? "" : bytes);
                            out.flush(); memory.flush();
                        }
            }
        }
        Files.writeString(T5Environment.RESULTS.resolve("environment.txt"),
                "suite=algorithms\nredis=redis:7.4 container 16MiB, maxmemory 8mb allkeys-lru, no --cpus\n"
                        + "client=single blocking RESP connection over Docker Desktop port mapping, EVALSHA, open-loop schedule paced on the client\n"
                        + "limit=" + LIMIT + " per " + WINDOW_MS + " ms (token bucket rate " + LIMIT + "/s, capacity " + LIMIT + ")\n"
                        + "token_bucket=production marketplace-gateway governance/token-bucket.lua with one key\n"
                        + "java=" + System.getProperty("java.version") + "\nrepeats=" + repeats + "\n");
    }

    static String firstKey(T5Redis client, String pattern) throws Exception {
        var reply = (List<?>) client.call("SCAN", "0", "MATCH", pattern, "COUNT", "1000");
        var keys = (List<?>) reply.get(1);
        return keys.isEmpty() ? null : (String) keys.getFirst();
    }

    /**
     * IO-bound Listing publish: Listing waits on the Trade authority relay (400 ms) outside any DB transaction.
     * Platform arm caps each Listing Tomcat at 20 threads; virtual arm uses Spring's virtual-thread executor.
     * Governance is off so the Sentinel bulkhead does not cap authority concurrency; Hikari stays at 5.
     */
    static void runThreads(int repeats) throws Exception {
        try (var requests = T5Experiment.writer("requests.csv", "run,repeat,governance,fault,phase,kind,targeted,scheduled_ms,dispatch_ms,end_ms,status,valid,listing_id");
             var metrics = T5Experiment.writer("metrics.csv", T5Metrics.HEADER);
             var runs = T5Experiment.writer("runs.csv", "run,repeat,governance,fault,seconds,wall_ms,fault_started_ms,fault_restored_ms,authority_peak");
             var audits = T5Experiment.writer("audits.csv", "run,offers,trades,payments,refunds,outbox,publication_replays,cleanup_cancels,violations")) {
            for (boolean virtual : List.of(false, true)) {
                String arm = virtual ? "virtual" : "platform-20";
                try (var env = new T5Environment(false, "threads-" + arm, virtual, 20)) {
                    Runtime.getRuntime().addShutdownHook(new Thread(() -> env.apps.forEach(app -> app.process().destroyForcibly())));
                    for (int repeat = 1; repeat <= repeats; repeat++)
                        for (int rate : List.of(40, 80, 160)) {
                            String run = "threads-" + arm + "-" + rate + "-" + repeat;
                            var workload = new T5Workload(env, rate, 5, 15, "threads");
                            workload.seed(true);
                            env.tradeLink.delayMs = 400;
                            workload.run(workload.all.stream().filter(w -> w.dueMs() < 0).toList(),
                                    System.nanoTime() + Duration.ofSeconds(workload.warmSeconds).toNanos(), env.base);
                            env.tradeLink.peak.set(0);
                            long start = System.nanoTime();
                            List<T5Workload.Result> results;
                            try (var sampling = new T5Metrics(env, run, metrics)) {
                                results = workload.run(workload.all.stream().filter(w -> w.dueMs() >= 0).toList(), start, env.base);
                            }
                            double wall = (System.nanoTime() - start) / 1e6;
                            env.tradeLink.delayMs = 0;
                            T5Experiment.write(requests, run, repeat, false, arm + "@" + rate, results, new double[]{Double.NaN, Double.NaN});
                            runs.printf(Locale.ROOT, "%s,%d,%s,%s,%d,%.3f,NaN,NaN,%d%n", run, repeat, arm, arm + "@" + rate,
                                    workload.seconds, wall, env.tradeLink.peak.get());
                            runs.flush();
                            T5Experiment.audit(env, workload, results, run, audits);
                            System.out.printf(Locale.ROOT, "T5 RUN %s requests=%d wall_ms=%.0f%n", run, results.size(), wall);
                        }
                }
            }
        }
        Files.writeString(T5Environment.RESULTS.resolve("environment.txt"),
                "suite=threads\nworkload=publish only (owner publish -> Listing -> Trade authority), open-loop 40/80/160 per s, 5 s warm-up + 15 s measured, 3 repeats\n"
                        + "injected=400 ms delay on every Trade /internal call at the test relay (below the 1.5 s read timeout)\n"
                        + "listing=2 instances; platform arm server.tomcat.threads.max=20; virtual arm spring.threads.virtual.enabled=true; Hikari max 5; governance off\n"
                        + "gateway=reactive Netty event loop in both arms (not a blocking thread model)\n"
                        + "java=" + System.getProperty("java.version") + "\n");
    }

    private T5Comparisons() {}
}
