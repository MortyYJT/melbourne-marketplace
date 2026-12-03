package com.melbournemarketplace.search;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.*;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

/** Experiment observer only; RSS sum includes shared mappings, PSS apportions them. */
class T4Resources implements AutoCloseable {
    final AtomicReference<String> phase = new AtomicReference<>("setup");
    private final ScheduledExecutorService sampler = Executors.newSingleThreadScheduledExecutor();
    private final BufferedWriter output;
    private final ObjectMapper json;
    private final Map<String, String> containers;
    volatile Throwable failure;

    T4Resources(Path directory, ObjectMapper json, String pg, String es) throws IOException {
        this.json = json;
        containers = Map.of("pg", pg, "es", es);
        output = Files.newBufferedWriter(directory.resolve("resources.jsonl"));
        sampler.scheduleWithFixedDelay(
                () -> {
                    try {
                        sample();
                    } catch (Exception e) {
                        failure = e;
                    }
                },
                0,
                2,
                TimeUnit.SECONDS);
    }

    private void sample() throws Exception {
        String label = phase.get();
        for (var entry : containers.entrySet()) {
            var row =
                    json.createObjectNode()
                            .put("at", Instant.now().toString())
                            .put("phase", label)
                            .put("backend", entry.getKey());
            row.set(
                    "docker",
                    json.readTree(
                            command(
                                    "docker",
                                    "stats",
                                    "--no-stream",
                                    "--format",
                                    "{{json .}}",
                                    entry.getValue())));
            String resident =
                    command(
                            "docker",
                            "exec",
                            "--privileged",
                            "--user",
                            "0",
                            entry.getValue(),
                            "sh",
                            "-c",
                            "for f in /proc/[0-9]*/status /proc/[0-9]*/smaps_rollup"
                                + " /sys/fs/cgroup/memory.events; do cat \"$f\" 2>/dev/null ||"
                                + " true; done | awk '/^VmRSS:/ {rss+=$2} /^Pss:/ {pss+=$2}"
                                + " /^oom_kill / {oom=$2} END {print rss+0,pss+0,oom+0}'");
            String[] values = resident.trim().split("\\s+");
            if (Long.parseLong(values[0]) <= 0)
                throw new IllegalStateException("Service RSS was not readable");
            row.put("rssKiB", Long.parseLong(values[0]))
                    .put("pssKiB", Long.parseLong(values[1]))
                    .put("oomKills", Long.parseLong(values[2]));
            synchronized (output) {
                output.write(row.toString());
                output.newLine();
                output.flush();
            }
        }
        var os =
                (com.sun.management.OperatingSystemMXBean)
                        java.lang.management.ManagementFactory.getOperatingSystemMXBean();
        var driver =
                Map.of(
                        "at",
                        Instant.now().toString(),
                        "phase",
                        label,
                        "backend",
                        "driver",
                        "cpuNanos",
                        os.getProcessCpuTime(),
                        "rssKiB",
                        Long.parseLong(
                                command(
                                                "ps",
                                                "-o",
                                                "rss=",
                                                "-p",
                                                Long.toString(ProcessHandle.current().pid()))
                                        .trim()));
        synchronized (output) {
            output.write(json.writeValueAsString(driver));
            output.newLine();
            output.flush();
        }
    }

    /** Cgroup v2 CPU accounting read inside the container, stamped by the container clock. */
    Map<String, Map<String, Long>> cpuStat() throws Exception {
        var result = new TreeMap<String, Map<String, Long>>();
        for (var entry : containers.entrySet()) {
            var values = new LinkedHashMap<String, Long>();
            for (String line :
                    command(
                                    "docker",
                                    "exec",
                                    entry.getValue(),
                                    "sh",
                                    "-c",
                                    "cat /sys/fs/cgroup/cpu.stat; echo wall_nanos $(date +%s%N)")
                            .split("\n")) {
                var pair = line.trim().split("\s+");
                values.put(pair[0], Long.parseLong(pair[1]));
            }
            result.put(entry.getKey(), values);
        }
        return result;
    }

    static String command(String... command) throws Exception {
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String result =
                new String(
                        process.getInputStream().readAllBytes(),
                        java.nio.charset.StandardCharsets.UTF_8);
        if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0)
            throw new IllegalStateException(
                    "Observer command failed: " + command[0] + " " + result);
        return result.trim();
    }

    @Override
    public void close() throws Exception {
        sampler.shutdown();
        if (!sampler.awaitTermination(30, TimeUnit.SECONDS)) sampler.shutdownNow();
        output.close();
        if (failure != null) throw new IllegalStateException("Resource observer failed", failure);
    }
}
