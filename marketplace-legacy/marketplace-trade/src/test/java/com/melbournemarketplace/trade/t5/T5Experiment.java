package com.melbournemarketplace.trade.t5;

import java.io.*;
import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/** Opt-in standalone entry point: scripts/t5-governance.sh, never a default verify test. */
public final class T5Experiment {
    static boolean jfr;
    static final List<String> FAULTS = List.of("baseline", "hot", "slow-trade", "trade-timeout", "trade-down", "pool", "limiter-hung", "cache-hung");
    static PrintWriter writer(String name, String header) throws IOException {
        var file = new PrintWriter(Files.newBufferedWriter(T5Environment.RESULTS.resolve(name)));
        file.println(header); file.flush(); return file;
    }
    static String option(String[] args, String name, String fallback) {
        for (String arg : args) if (arg.startsWith("--" + name + "=")) return arg.substring(name.length() + 3);
        return fallback;
    }
    /** Measured window: 4 s pre-fault, 8 s fault, then recovery; Trade restart needs a longer tail. */
    static int seconds(String fault, boolean smoke) {
        return smoke ? 4 : fault.equals("trade-down") ? 30 : 24;
    }
    public static void main(String[] args) throws Exception {
        boolean smoke = List.of(args).contains("--smoke");
        String suite = option(args, "suite", "matrix");
        T5Environment.RESULTS = T5Environment.ROOT.resolve("docs/experiments/results/t5-governance")
                .resolve(option(args, "out", smoke ? "smoke" : suite));
        Files.createDirectories(T5Environment.RESULTS); Files.createDirectories(T5Environment.SCRATCH);
        // JFR (profile) on listing-a is opt-in: under the 96 MiB Metaspace cap it can cause Metaspace OOM.
        jfr = List.of(args).contains("--jfr");
        int repeats = Integer.parseInt(option(args, "repeats", smoke ? "1" : "3"));
        switch (suite) {
            case "matrix" -> matrix(smoke, repeats, smoke ? List.of("baseline")
                    : List.of(option(args, "faults", String.join(",", FAULTS)).split(",")));
            case "algorithms" -> T5Comparisons.runAlgorithms(repeats);
            case "threads" -> T5Comparisons.runThreads(repeats);
            default -> throw new IllegalArgumentException(suite);
        }
        System.out.println("T5 EXPERIMENT COMPLETE");
        System.exit(0);
    }
    static void matrix(boolean smoke, int repeats, List<String> faults) throws Exception {
        try (var requests = writer("requests.csv", "run,repeat,governance,fault,phase,kind,targeted,scheduled_ms,dispatch_ms,end_ms,status,valid,listing_id");
             var metrics = writer("metrics.csv", T5Metrics.HEADER);
             var runs = writer("runs.csv", "run,repeat,governance,fault,seconds,wall_ms,fault_started_ms,fault_restored_ms,authority_peak");
             var audits = writer("audits.csv", "run,offers,trades,payments,refunds,outbox,publication_replays,cleanup_cancels,violations")) {
            for (int repeat = 1; repeat <= repeats; repeat++) {
                // Alternate order to reduce always-first JIT/cache bias.
                for (boolean enabled : repeat % 2 == 1 ? List.of(false, true) : List.of(true, false)) {
                    String tag = "matrix-" + repeat + "-" + enabled;
                    try (var env = new T5Environment(enabled, tag, false, 50)) {
                        Runtime.getRuntime().addShutdownHook(new Thread(() -> env.apps.forEach(app -> app.process().destroyForcibly())));
                        environment(env, smoke, faults, repeats);
                        for (String fault : faults) runFault(env, smoke, repeat, enabled, tag, fault, requests, metrics, runs, audits);
                    }
                }
            }
        }
    }
    static void runFault(T5Environment env, boolean smoke, int repeat, boolean enabled, String tag, String fault,
                         PrintWriter requests, PrintWriter metrics, PrintWriter runs, PrintWriter audits) throws Exception {
        String run = tag + "-" + fault;
        var workload = new T5Workload(env, smoke ? 10 : 40, smoke ? 2 : 6, seconds(fault, smoke), fault);
        workload.seed(false);
        explain(env, run);
        workload.run(workload.all.stream().filter(w -> w.dueMs() < 0).toList(),
                System.nanoTime() + Duration.ofSeconds(workload.warmSeconds).toNanos(), env.base);
        long start = System.nanoTime();
        var faultTimes = new double[]{Double.NaN, Double.NaN};
        var listingA = env.apps.stream().filter(a -> a.name().equals("listing-a")).findFirst().orElseThrow();
        if (jfr && fault.equals("pool")) T5Metrics.jcmd(listingA, "JFR.start", "name=t5", "settings=profile", "maxsize=16m");
        env.tradeLink.peak.set(0);
        List<T5Workload.Result> results;
        try (var sampling = new T5Metrics(env, run, metrics); var control = Executors.newSingleThreadExecutor()) {
            var injection = control.submit(() -> {
                try {inject(env, fault, start, faultTimes, listingA, run);} catch (Exception error) {throw new RuntimeException(error);}
            });
            results = workload.run(workload.all.stream().filter(w -> w.dueMs() >= 0).toList(), start, env.base);
            T5Workload.until(start + Duration.ofSeconds(workload.seconds).toNanos());
            injection.get(60, TimeUnit.SECONDS);
        }
        double wall = (System.nanoTime() - start) / 1e6;
        if (jfr && fault.equals("pool")) T5Metrics.jcmd(listingA, "JFR.stop", "name=t5", "filename=" + T5Environment.ROOT.relativize(T5Environment.SCRATCH.resolve(run + ".jfr")));  // jcmd splits on spaces in the repo path
        write(requests, run, repeat, enabled, fault, results, faultTimes);
        runs.printf(Locale.ROOT, "%s,%d,%s,%s,%d,%.3f,%.3f,%.3f,%d%n", run, repeat, enabled, fault,
                workload.seconds, wall, faultTimes[0], faultTimes[1], env.tradeLink.peak.get()); runs.flush();
        audit(env, workload, results, run, audits);
        System.out.printf(Locale.ROOT, "T5 RUN %s requests=%d wall_ms=%.0f%n", run, results.size(), wall);
    }
    static void write(PrintWriter csv, String run, int repeat, boolean enabled, String fault,
                      List<T5Workload.Result> results, double[] times) {
        for (var result : results) {
            var work = result.work();
            String phase = Double.isNaN(times[0]) ? "control" : work.dueMs() < times[0] ? "pre" : work.dueMs() < times[1] ? "fault" : "recovery";
            csv.printf(Locale.ROOT, "%s,%d,%s,%s,%s,%s,%s,%.3f,%.3f,%.3f,%d,%s,%s%n", run, repeat, enabled, fault, phase,
                    work.kind(), work.targeted(), work.dueMs(), result.dispatchMs(), result.endMs(), result.status(), result.valid(), work.listing());
        }
        csv.flush();
    }
    static void inject(T5Environment env, String fault, long start, double[] times, T5Environment.App listing, String run) throws Exception {
        if (fault.equals("baseline")) return;
        T5Workload.until(start + Duration.ofSeconds(4).toNanos());
        times[0] = (System.nanoTime() - start) / 1e6;
        Connection held = null;
        if (fault.startsWith("storm:")) env.tradeLink.delayMs = Integer.parseInt(fault.split(":")[2]);
        else switch (fault) {
            case "slow-trade" -> env.tradeLink.delayMs = 1200;  // slower than the 1 s breaker threshold, inside the 1.5 s read timeout
            case "trade-timeout" -> env.tradeLink.delayMs = 2000;  // beyond the 1.5 s Listing->Trade read timeout
            case "trade-down" -> env.trade.stop();
            case "pool" -> {
                held = env.connection("listing_db"); held.setAutoCommit(false);
                held.createStatement().execute("LOCK TABLE listings IN ACCESS EXCLUSIVE MODE");
                times[0] = (System.nanoTime() - start) / 1e6;
            }
            case "limiter-hung" -> env.limiterLink.paused = true;
            case "cache-hung" -> env.cacheLink.paused = true;
            case "hot" -> {}
            default -> throw new IllegalArgumentException(fault);
        }
        if (fault.equals("pool")) {
            T5Workload.until(start + Duration.ofSeconds(8).toNanos());
            T5Metrics.jcmd(listing, "Thread.print");
            Files.copy(T5Environment.SCRATCH.resolve("jcmd.log"), T5Environment.SCRATCH.resolve(run + "-threads.txt"), StandardCopyOption.REPLACE_EXISTING);
            try (var c = env.connection("listing_db"); var statement = c.createStatement();
                 var rows = statement.executeQuery("SELECT state,wait_event_type,wait_event,count(*) FROM pg_stat_activity WHERE datname='listing_db' GROUP BY state,wait_event_type,wait_event ORDER BY count(*) DESC")) {
                try (var output = Files.newBufferedWriter(T5Environment.RESULTS.resolve(run + "-pg-waits.csv"))) {
                    output.write("state,wait_type,wait_event,count\n");
                    while (rows.next()) output.write(rows.getString(1) + "," + rows.getString(2) + "," + rows.getString(3) + "," + rows.getLong(4) + "\n");
                }
            }
        }
        T5Workload.until(start + Duration.ofSeconds(12).toNanos());
        if (held != null) {held.commit(); held.close();}
        // Restart begins at 12 s; Trade counts as restored only once its health endpoint answers.
        env.tradeLink.delayMs = 0; env.limiterLink.paused = false; env.cacheLink.paused = false;
        if (fault.equals("trade-down")) env.restartTrade();
        times[1] = (System.nanoTime() - start) / 1e6;
    }
    static long count(Connection c, String sql) throws SQLException {
        try (var statement = c.createStatement(); var result = statement.executeQuery(sql)) {result.next(); return result.getLong(1);}
    }
    static void audit(T5Environment env, T5Workload workload, List<T5Workload.Result> results, String run, PrintWriter audit) throws Exception {
        // Drain a half-open breaker before same-key owner recovery; not part of measured throughput.
        if (env.governance && (List.of("slow-trade", "trade-timeout").contains(workload.fault) || workload.fault.startsWith("storm:"))) Thread.sleep(5100);
        int replays = 0, cancels = 0;
        for (var result : results) if (result.work().kind().equals("publish") && result.status() != 200 && result.status() != 429) {
            var response = workload.publish(result.work(), env.base);
            if (response.statusCode() == 503) {Thread.sleep(5100); response = workload.publish(result.work(), env.base);}
            if (response.statusCode() != 200) throw new IllegalStateException("Publication recovery failed: " + response.statusCode() + " " + response.body());
            replays++; Thread.sleep(100);
        }
        try (var trade = env.connection("trade_db")) {
            var pending = new ArrayList<String[]>();
            try (var statement = trade.createStatement(); var rows = statement.executeQuery("SELECT id,buyer_id FROM trades WHERE status IN ('RESERVED','PAID_SIMULATED')")) {
                while (rows.next()) pending.add(new String[]{rows.getString(1), rows.getString(2)});
            }
            for (var row : pending) {
                int buyer = Arrays.asList(env.users).indexOf(UUID.fromString(row[1]));
                var response = env.call(env.base, "/api/v1/trades/" + row[0] + "/cancel", buyer, env.tokens[buyer], UUID.randomUUID(), "{}");
                if (response.statusCode() != 200) throw new IllegalStateException("Cleanup cancellation failed " + response.body());
                cancels++; Thread.sleep(100);
            }
            long violations = 0;
            violations += count(trade, "SELECT count(*) FROM (SELECT listing_id FROM trades WHERE status IN ('RESERVED','PAID_SIMULATED') GROUP BY listing_id HAVING count(*)>1) x");
            violations += count(trade, "SELECT count(*) FROM tradable_listings a LEFT JOIN trades t ON t.id=a.active_trade_id WHERE (a.status='RESERVED' AND (t.id IS NULL OR t.status NOT IN ('RESERVED','PAID_SIMULATED') OR t.listing_id<>a.listing_id)) OR (a.status<>'RESERVED' AND a.active_trade_id IS NOT NULL)");
            violations += count(trade, "SELECT count(*) FROM trades t JOIN offers o ON t.offer_id=o.id WHERE t.amount_cents<>o.amount_cents OR t.listing_id<>o.listing_id");
            violations += count(trade, "SELECT count(*) FROM simulated_refunds r JOIN simulated_payments p ON p.id=r.payment_id WHERE r.amount_cents<>p.amount_cents OR r.trade_id<>p.trade_id");
            violations += count(trade, "SELECT count(*) FROM (SELECT trade_id FROM simulated_payments GROUP BY trade_id HAVING count(*)>1) x");
            violations += count(trade, "SELECT count(*) FROM (SELECT trade_id FROM simulated_refunds GROUP BY trade_id HAVING count(*)>1) x");
            violations += count(trade, "SELECT count(*) FROM trades t JOIN simulated_payments p ON p.trade_id=t.id LEFT JOIN simulated_refunds r ON r.trade_id=t.id WHERE t.status='CANCELLED' AND r.id IS NULL");
            violations += count(trade, "SELECT count(*) FROM (SELECT aggregate_type,aggregate_id,aggregate_version,event_type FROM outbox GROUP BY 1,2,3,4 HAVING count(*)>1) x");
            violations += count(trade, "SELECT count(*) FROM trades t WHERE (SELECT count(*) FROM outbox o WHERE o.aggregate_type='Trade' AND o.aggregate_id=t.id) <> 3+(SELECT count(*) FROM simulated_payments p WHERE p.trade_id=t.id)");
            violations += count(trade, "SELECT count(*) FROM trades t WHERE t.status<>'CANCELLED'");
            try (var listing = env.connection("listing_db")) {
                violations += count(listing, "SELECT count(*) FROM idempotency_keys WHERE status IN ('IN_PROGRESS','UNCERTAIN')");
                for (var result : results) if (result.work().kind().equals("publish") && result.valid()) {
                    try (var check = listing.prepareStatement("SELECT count(*) FROM listings WHERE id=? AND status='AVAILABLE' AND tradability_version=1")) {
                        check.setObject(1, result.work().listing()); try (var row = check.executeQuery()) {row.next(); violations += row.getInt(1) == 1 ? 0 : 1;}
                    }
                }
            }
            audit.printf(Locale.ROOT, "%s,%d,%d,%d,%d,%d,%d,%d,%d%n", run, count(trade, "SELECT count(*) FROM offers"), count(trade, "SELECT count(*) FROM trades"),
                    count(trade, "SELECT count(*) FROM simulated_payments"), count(trade, "SELECT count(*) FROM simulated_refunds"), count(trade, "SELECT count(*) FROM outbox"), replays, cancels, violations); audit.flush();
            if (violations != 0) throw new IllegalStateException("DB invariant violations in " + run + ": " + violations);
        }
    }
    static void explain(T5Environment env, String run) throws Exception {
        try (var c = env.connection("listing_db"); var statement = c.createStatement(); var output = Files.newBufferedWriter(T5Environment.RESULTS.resolve(run + "-explain.txt"))) {
            for (String query : List.of("SELECT * FROM listings WHERE NOT archived AND status='AVAILABLE' ORDER BY created_at DESC,id DESC LIMIT 10", "SELECT count(*) FROM listings WHERE NOT archived AND status='AVAILABLE'", "SELECT * FROM listings WHERE NOT archived AND status='AVAILABLE' AND category='furniture' ORDER BY price_cents,created_at DESC,id DESC LIMIT 10")) {
                output.write(query + "\n");
                try (var rows = statement.executeQuery("EXPLAIN (ANALYZE, BUFFERS) " + query)) {while (rows.next()) output.write(rows.getString(1) + "\n");}
            }
        }
    }
    static void environment(T5Environment env, boolean smoke, List<String> faults, int repeats) throws Exception {
        String text = "started=" + Instant.now() + "\nsource=1751fca + test-only T5 harness\njava=" + System.getProperty("java.version")
                + " (" + System.getProperty("java.vm.name") + ")\nos=" + System.getProperty("os.name") + " " + System.getProperty("os.version") + " " + System.getProperty("os.arch")
                + "\nprocesses=2 Listing JVMs + 1 Trade + 1 Gateway on the macOS host (no container, no CPU quota, so no CFS throttling); loopback ports " + env.base + "-" + (env.base + 9)
                + "\napp_jvm_flags=-Xmx160m -XX:+UseSerialGC -XX:MaxMetaspaceSize=96m -XX:MaxDirectMemorySize=32m(gateway 64m) -XX:ReservedCodeCacheSize=48m -Xss512k -XX:ActiveProcessorCount=2"
                + "\napp_pools=Tomcat max 50 platform threads per Listing/Trade instance; Hikari max 5/min-idle 1 per instance (server-lite value); Hikari connection-timeout default"
                + "\ncontainers=postgres:17 384MiB shared_buffers=64MB max_connections=50; cache redis:7.4 16MiB maxmemory 8mb allkeys-lru; auth redis:7.4 32MiB maxmemory 12mb noeviction; no --cpus"
                + "\nauth=64 synthetic RS256 users from a JWKS fixture; real gateway/service JWT validation and denylist reads; no User JVM"
                + "\ntransport=test-only round-robin HTTP relay in front of the 2 Listing JVMs; Trade relay injects authority delay and counts concurrent /internal calls; two TCP relays to the same cache Redis isolate limiter vs listing-cache callers"
                + "\nmq=off; synchronous publication and Trade DB/outbox audited after each run; asynchronous Listing projection not measured"
                + "\nload_generator=co-located parent JVM (-Xmx512m, ActiveProcessorCount 4), one virtual thread per scheduled operation; open-loop arrival schedule, seed 503"
                + "\nload_mix=40 logical ops/s: 30% browse, 40% Zipf(1.1) detail over 63 listings, 10% offer, 10% trade (offer+accept+pay+cancel), 10% publish"
                + "\nwindow=6 s warm-up then 24 s measured (4 s pre, 8 s fault, 12 s recovery); trade-down 30 s; governance order alternates per repetition"
                + "\njfr_on_listing_a_pool_fault=" + jfr + "\nfaults=" + String.join(",", faults) + "\nrepeats_requested=" + repeats + "\nsmoke=" + smoke + "\n";
        Files.writeString(T5Environment.RESULTS.resolve("environment.txt"), text);
    }
}
