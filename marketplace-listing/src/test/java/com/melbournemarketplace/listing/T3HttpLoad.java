package com.melbournemarketplace.listing;

import org.HdrHistogram.ConcurrentHistogram;

import java.io.*;
import java.net.Socket;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.LockSupport;

/**
 * Experiment-only open-loop HTTP load generator for T3HttpIT. It runs in its own JVM (in its own
 * pinned container), so it does not share CPUs with the Listing service.
 *
 * <p>Arrival k is due at origin + k / rate whatever happened to earlier requests. Latency runs
 * from that intended time to the response, so queueing behind a saturated server counts (no
 * coordinated omission). Every writeEvery-th arrival is a fixture write instead of a read.
 * Counters (pg_stat_statements, Redis INFO) are read at the exact window boundaries by a
 * separate thread so the dispatcher never blocks on them.
 */
public final class T3HttpLoad {
    static final long SPIN_NANOS = 50_000, PARK_SLICE_NANOS = 1_000_000;

    record Counters(long selects, long redisCommands, long evicted, long keyspaceHits, long keyspaceMisses) {}

    public static void main(String[] args) throws Exception {
        var options = new HashMap<String, String>();
        for (String arg : args) options.put(arg.substring(2, arg.indexOf('=')), arg.substring(arg.indexOf('=') + 1));
        String url = options.get("url"), jdbc = options.get("jdbc"), redis = options.get("redis");
        double rate = Double.parseDouble(options.get("rate"));
        int warm = Integer.parseInt(options.get("warm")), seconds = Integer.parseInt(options.get("seconds"));
        int keys = Integer.parseInt(options.get("keys")), writeEvery = Integer.parseInt(options.get("writeEvery"));
        double zipf = Double.parseDouble(options.get("zipf"));
        long seed = Long.parseLong(options.get("seed"));
        int maxInFlight = Integer.parseInt(options.getOrDefault("maxInFlight", "4000"));
        // Like a reverse proxy's upstream pool: at most this many requests (so HTTP/1.1 connections)
        // are open; later arrivals wait client-side and that wait is part of their latency. Unbounded
        // connections caused SYN-backlog overflow and 1 s retransmits in the first attempt.
        int connections = Integer.parseInt(options.getOrDefault("connections", "100"));

        // The same deterministic IDs the orchestrator seeded; popularity rank i maps to row i.
        var ids = new ArrayList<UUID>(keys);
        try (var c = DriverManager.getConnection(jdbc, "test", "test");
                var s = c.createStatement();
                var r = s.executeQuery("SELECT md5('t3http-'||i)::uuid FROM generate_series(0," + (keys - 1) + ") i ORDER BY i")) {
            while (r.next()) ids.add((UUID) r.getObject(1));
        }
        double[] cdf = new double[keys];
        double sum = 0;
        for (int i = 0; i < keys; i++) cdf[i] = sum += 1 / Math.pow(i + 1, zipf);
        for (int i = 0; i < keys; i++) cdf[i] /= sum;
        var reads = new HttpRequest[keys];
        var writes = new HttpRequest[keys];
        for (int i = 0; i < keys; i++) {
            reads[i] = HttpRequest.newBuilder(URI.create(url + "/api/v1/listings/" + ids.get(i)))
                    .timeout(Duration.ofSeconds(10)).GET().build();
            writes[i] = HttpRequest.newBuilder(URI.create(url + "/t3/write/" + ids.get(i)))
                    .timeout(Duration.ofSeconds(10)).POST(HttpRequest.BodyPublishers.noBody()).build();
        }
        var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(2)).executor(Executors.newFixedThreadPool(4)).build();

        var histogram = new ConcurrentHistogram(3);
        var readsOk = new AtomicLong();
        var readErrors = new AtomicLong();
        var writesOk = new AtomicLong();
        var writeErrors = new AtomicLong();
        var inFlight = new AtomicInteger();
        var statuses = new ConcurrentHashMap<String, AtomicLong>();
        var permits = new Semaphore(connections);
        var waiting = new ConcurrentLinkedQueue<Runnable>();
        long period = Math.round(1e9 / rate);
        long origin = System.nanoTime() + 200_000_000L;
        long measureStart = origin + TimeUnit.SECONDS.toNanos(warm);
        long measureEnd = measureStart + TimeUnit.SECONDS.toNanos(seconds);
        var boundaries = new Counters[2];
        var counterThread = new Thread(() -> {
            try {
                sleepUntil(measureStart);
                boundaries[0] = counters(jdbc, redis);
                sleepUntil(measureEnd);
                boundaries[1] = counters(jdbc, redis);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        counterThread.start();

        var rng = new Random(seed);
        long expectedReads = 0, dropped = 0, maxLag = 0;
        int maxSeen = 0;
        for (long k = 0; ; k++) {
            long intended = origin + k * period;
            if (intended >= measureEnd) break;
            long wait;
            while ((wait = intended - System.nanoTime()) > 0) {
                if (wait > SPIN_NANOS) LockSupport.parkNanos(Math.min(wait - SPIN_NANOS, PARK_SLICE_NANOS));
                else Thread.onSpinWait();
            }
            boolean measured = intended >= measureStart;
            maxLag = Math.max(maxLag, measured ? System.nanoTime() - intended : 0);
            boolean write = k % writeEvery == writeEvery - 1;
            int index = sample(rng.nextDouble(), cdf);
            if (measured && !write) expectedReads++;
            int now = inFlight.get();
            maxSeen = Math.max(maxSeen, now);
            if (now >= maxInFlight) {
                // The server is far behind; stop adding work and count the arrival as failed.
                if (measured && !write) dropped++;
                continue;
            }
            inFlight.incrementAndGet();
            var request = write ? writes[index] : reads[index];
            Runnable send = () -> client.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                    .whenComplete((response, failure) -> {
                        long latency = System.nanoTime() - intended;
                        inFlight.decrementAndGet();
                        permits.release();
                        drain(waiting, permits);
                        String status = response == null ? failure.getClass().getSimpleName() : Integer.toString(response.statusCode());
                        boolean ok = response != null && response.statusCode() == 200;
                        if (write) {
                            (ok ? writesOk : writeErrors).incrementAndGet();
                            return;
                        }
                        if (!measured) return;
                        statuses.computeIfAbsent(status, s -> new AtomicLong()).incrementAndGet();
                        if (ok) {
                            readsOk.incrementAndGet();
                            histogram.recordValue(latency);
                        } else readErrors.incrementAndGet();
                    });
            waiting.add(send);
            drain(waiting, permits);
        }
        // Drain: requests still running 5 s after the window are counted as incomplete.
        long drainUntil = measureEnd + TimeUnit.SECONDS.toNanos(5);
        while (inFlight.get() > 0 && System.nanoTime() < drainUntil) Thread.sleep(10);
        counterThread.join();
        long incomplete = expectedReads - dropped - readsOk.get() - readErrors.get();
        var b0 = boundaries[0];
        var b1 = boundaries[1];
        var result = new LinkedHashMap<String, Object>();
        result.put("rate", rate);
        result.put("expectedReads", expectedReads);
        result.put("readsOk", readsOk.get());
        result.put("readErrors", readErrors.get());
        result.put("dropped", dropped);
        result.put("incomplete", incomplete);
        result.put("statuses", new TreeMap<>(statuses));
        result.put("writesOk", writesOk.get());
        result.put("writeErrors", writeErrors.get());
        result.put("achievedReadsPerSecond", readsOk.get() / (double) seconds);
        for (double p : new double[] {50, 95, 99, 99.9})
            result.put("p" + (p == 99.9 ? "999" : Integer.toString((int) p)) + "Ms",
                    histogram.getTotalCount() == 0 ? Double.NaN : histogram.getValueAtPercentile(p) / 1e6);
        result.put("maxMs", histogram.getMaxValue() / 1e6);
        result.put("maxDispatchLagMs", maxLag / 1e6);
        result.put("maxInFlight", maxSeen);
        result.put("selects", b1.selects() - b0.selects());
        // Each boundary's own INFO call is one command.
        result.put("redisCommands", b1.redisCommands() - b0.redisCommands() - 1);
        result.put("redisEvicted", b1.evicted() - b0.evicted());
        result.put("redisKeyspaceHits", b1.keyspaceHits() - b0.keyspaceHits());
        result.put("redisKeyspaceMisses", b1.keyspaceMisses() - b0.keyspaceMisses());
        var json = new StringBuilder("{");
        result.forEach((k, v) -> json.append(json.length() > 1 ? "," : "").append('"').append(k).append("\":")
                .append(v instanceof Map<?, ?> m ? mapJson(m) : v instanceof Double d && d.isNaN() ? "null" : v));
        System.out.println("RESULT " + json.append('}'));
        System.exit(0);
    }

    /** Start queued requests while connection permits are free; safe against concurrent callers. */
    static void drain(Queue<Runnable> waiting, Semaphore permits) {
        while (!waiting.isEmpty() && permits.tryAcquire()) {
            var next = waiting.poll();
            if (next == null) {
                permits.release();
                continue;
            }
            next.run();
        }
    }

    static String mapJson(Map<?, ?> map) {
        var out = new StringBuilder("{");
        map.forEach((k, v) -> out.append(out.length() > 1 ? "," : "").append('"').append(k).append("\":").append(v));
        return out.append('}').toString();
    }

    static int sample(double p, double[] cdf) {
        int i = Arrays.binarySearch(cdf, p);
        return Math.min(cdf.length - 1, i < 0 ? -i - 1 : i);
    }

    static void sleepUntil(long deadline) throws InterruptedException {
        long wait;
        while ((wait = deadline - System.nanoTime()) > 0) TimeUnit.NANOSECONDS.sleep(Math.min(wait, 5_000_000));
    }

    /** Server-side counters: find() executions and Redis totals. */
    static Counters counters(String jdbc, String redis) throws Exception {
        long selects;
        try (var c = DriverManager.getConnection(jdbc, "test", "test");
                var s = c.createStatement();
                var r = s.executeQuery("SELECT coalesce(sum(calls),0) FROM pg_stat_statements WHERE query LIKE"
                        + " 'SELECT %FROM listings WHERE id=$1'")) {
            r.next();
            selects = r.getLong(1);
        }
        String host = redis.substring(0, redis.indexOf(':'));
        int port = Integer.parseInt(redis.substring(redis.indexOf(':') + 1));
        var info = new HashMap<String, Long>();
        try (var socket = new Socket(host, port)) {
            socket.getOutputStream().write("INFO\r\n".getBytes(StandardCharsets.US_ASCII));
            var in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            int length = Integer.parseInt(in.readLine().substring(1));
            var body = new char[length];
            for (int read = 0; read < length; ) read += in.read(body, read, length - read);
            for (String line : new String(body).split("\r\n")) {
                int colon = line.indexOf(':');
                if (colon > 0 && line.substring(colon + 1).matches("\\d+")) info.put(line.substring(0, colon), Long.parseLong(line.substring(colon + 1)));
            }
        }
        return new Counters(selects, info.get("total_commands_processed"), info.get("evicted_keys"),
                info.get("keyspace_hits"), info.get("keyspace_misses"));
    }
}
