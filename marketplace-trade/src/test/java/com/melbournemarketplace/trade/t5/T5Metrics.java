package com.melbournemarketplace.trade.t5;

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

final class T5Metrics implements AutoCloseable {
    static final String HEADER = "run,epoch_ms,app,pid,cpu_seconds,gc_count,gc_seconds,heap_bytes,platform_threads,hikari_active,hikari_pending,hikari_max,hikari_timeouts,tomcat_busy,metaspace_bytes";
    final T5Environment env;
    final String run;
    final PrintWriter csv;
    final ExecutorService executor = Executors.newSingleThreadExecutor();
    volatile boolean closed;
    T5Metrics(T5Environment env, String run, PrintWriter csv) {
        this.env = env; this.run = run; this.csv = csv;
        executor.submit(() -> {
            while (!closed) {
                try {sample(); Thread.sleep(1000);}
                catch (InterruptedException exception) {Thread.currentThread().interrupt(); return;}
                catch (IOException exception) {throw new UncheckedIOException(exception);}
            }
        });
    }
    void sample() throws IOException, InterruptedException {
        for (var app : env.apps) {
            if (!app.process().isAlive()) continue;
            long timestamp = System.currentTimeMillis();
            String text = "";
            try {
                var response = env.client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + app.port() + "/actuator/prometheus"))
                        .timeout(Duration.ofSeconds(1)).GET().build(), HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) text = response.body();
            } catch (IOException ignored) { /* Missing telemetry is NaN, not a healthy zero. */ }
            // ProcessHandle CPU time is unavailable for child processes on macOS; Micrometer reports it.
            double cpu = sum(text, "process_cpu_time_ns_total", null) / 1e9;
            synchronized (csv) {
                csv.printf(Locale.ROOT, "%s,%d,%s,%d,%.6f,%.6f,%.6f,%.0f,%.0f,%.0f,%.0f,%.0f,%.0f,%.0f,%.0f%n", run, timestamp, app.name(), app.process().pid(), cpu,
                        sum(text, "jvm_gc_pause_seconds_count", null), sum(text, "jvm_gc_pause_seconds_sum", null),
                        sum(text, "jvm_memory_used_bytes", "area=\"heap\""), sum(text, "jvm_threads_live_threads", null),
                        sum(text, "hikaricp_connections_active", null), sum(text, "hikaricp_connections_pending", null),
                        sum(text, "hikaricp_connections_max", null), sum(text, "hikaricp_connections_timeout_total", null),
                        sum(text, "tomcat_threads_busy_threads", null), sum(text, "jvm_memory_used_bytes", "id=\"Metaspace\""));
                csv.flush();
            }
        }
    }
    static double sum(String text, String metric, String requiredLabel) {
        double value = 0; boolean found = false;
        for (String line : text.split("\n")) {
            if (!(line.startsWith(metric + "{") || line.startsWith(metric + " "))) continue;
            if (requiredLabel != null && !line.contains(requiredLabel)) continue;
            value += Double.parseDouble(line.substring(line.lastIndexOf(' ') + 1)); found = true;
        }
        return found ? value : Double.NaN;
    }
    static void jcmd(T5Environment.App app, String... commands) throws Exception {
        var args = new ArrayList<String>(List.of(Path.of(System.getProperty("java.home"), "bin/jcmd").toString(), Long.toString(app.process().pid())));
        args.addAll(List.of(commands));
        var process = new ProcessBuilder(args).redirectErrorStream(true)
                .redirectOutput(T5Environment.SCRATCH.resolve("jcmd.log").toFile()).start();
        if (process.waitFor() != 0 || Files.readString(T5Environment.SCRATCH.resolve("jcmd.log")).contains("Unknown argument"))
            throw new IllegalStateException("jcmd failed; inspect scratch log");
    }
    public void close() throws Exception {
        closed = true; executor.shutdownNow(); executor.awaitTermination(3, TimeUnit.SECONDS);
    }
}
