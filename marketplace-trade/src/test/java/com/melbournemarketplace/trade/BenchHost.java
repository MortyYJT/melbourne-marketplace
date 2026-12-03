package com.melbournemarketplace.trade;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.testcontainers.containers.GenericContainer;

/**
 * Experiment-host helpers shared by the T1/T2 round-2 harnesses: cpuset pinning instead of a CFS
 * quota, sized /dev/shm, cgroup CPU accounting and disclosure of co-resident load.
 */
final class BenchHost {
    private BenchHost() {}

    static final String LABEL = "marketplace.experiment";

    /** Pins to Docker VM CPUs (no quota) and caps memory; shm only matters for PostgreSQL. */
    static <T extends GenericContainer<?>> T pinned(T container, String experiment, String cpus, long memoryMiB, long shmMiB) {
        container.withLabel(LABEL, experiment).withCreateContainerCmdModifier(c -> c.getHostConfig()
                .withCpusetCpus(cpus).withMemory(memoryMiB * 1024 * 1024));
        if (shmMiB > 0) container.withSharedMemorySize(shmMiB * 1024 * 1024);
        return container;
    }

    /** cgroup v2 cpu.stat read inside the container; wall time is the host clock around the read. */
    static Map<String, Long> cpuStat(GenericContainer<?> container) throws Exception {
        var values = new LinkedHashMap<String, Long>();
        values.put("hostWallNanos", System.nanoTime());
        var result = container.execInContainer("cat", "/sys/fs/cgroup/cpu.stat");
        if (result.getExitCode() != 0) throw new IllegalStateException("cpu.stat unreadable: " + result.getStderr());
        for (String line : result.getStdout().split("\n")) {
            var pair = line.trim().split("\\s+");
            if (pair.length == 2) values.put(pair[0], Long.parseLong(pair[1]));
        }
        return values;
    }

    static Map<String, Map<String, Long>> cpuStats(Map<String, ? extends GenericContainer<?>> containers) throws Exception {
        var result = new TreeMap<String, Map<String, Long>>();
        for (var entry : containers.entrySet()) result.put(entry.getKey(), cpuStat(entry.getValue()));
        return result;
    }

    /** Total CPU time of a host child process (the Trade/Listing JVMs are not containers). */
    static long processCpuNanos(Process process) {
        var reported = process.info().totalCpuDuration();
        if (reported.isPresent()) return reported.get().toNanos();
        // macOS does not expose other processes' CPU time to ProcessHandle; ps reports [[dd-]hh:]mm:ss.ss.
        try {
            String time = command("ps", "-o", "time=", "-p", Long.toString(process.pid()));
            long days = 0;
            if (time.contains("-")) {
                days = Long.parseLong(time.substring(0, time.indexOf('-')));
                time = time.substring(time.indexOf('-') + 1);
            }
            double seconds = 0;
            for (String part : time.split(":")) seconds = seconds * 60 + Double.parseDouble(part);
            return (long) ((days * 86_400 + seconds) * 1e9);
        } catch (Exception exited) {
            return -1L;
        }
    }

    static String command(String... command) throws Exception {
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0)
            throw new IllegalStateException("Command failed: " + String.join(" ", command) + "\n" + output);
        return output.trim();
    }

    /**
     * Containers without this experiment's label and Java processes that are not this JVM or its
     * children. Recorded at phase boundaries so contention is disclosed rather than assumed away.
     */
    static Map<String, Object> foreignLoad(String experiment) throws Exception {
        var own = new HashSet<Long>();
        own.add(ProcessHandle.current().pid());
        ProcessHandle.current().descendants().forEach(p -> own.add(p.pid()));
        // The Maven process that launched this fork is ours too; other Maven runs are foreign load.
        for (var parent = ProcessHandle.current().parent(); parent.isPresent(); parent = parent.get().parent())
            own.add(parent.get().pid());
        var containers = Arrays.stream(command("docker", "ps", "--format", "{{.Names}} {{.Image}} {{.Label \"" + LABEL + "\"}}")
                        .split("\n"))
                .filter(line -> !line.isBlank() && !line.endsWith(" " + experiment) && !line.contains("testcontainers/ryuk"))
                .toList();
        var jvms = Arrays.stream(command("ps", "-Ao", "pid=,pcpu=,command=").split("\n"))
                .map(String::trim)
                .filter(line -> line.matches("\\d+\\s+\\S+\\s+\\S*java.*"))
                .filter(line -> !own.contains(Long.parseLong(line.split("\\s+")[0])))
                .map(line -> line.length() > 160 ? line.substring(0, 160) : line)
                .toList();
        var result = new LinkedHashMap<String, Object>();
        result.put("at", Instant.now().toString());
        result.put("foreignContainers", containers);
        result.put("foreignJavaProcesses", jvms);
        return result;
    }

    static Map<String, Object> environment(String experiment) throws Exception {
        var result = new LinkedHashMap<String, Object>();
        result.put("java", System.getProperty("java.runtime.version"));
        result.put("os", System.getProperty("os.name") + " " + System.getProperty("os.version") + " " + System.getProperty("os.arch"));
        result.put("host", command("sysctl", "-n", "machdep.cpu.brand_string", "hw.memsize", "hw.logicalcpu"));
        result.put("docker", command("docker", "info", "--format", "{{.ServerVersion}} {{.MemTotal}} {{.NCPU}}"));
        result.put("driverAvailableProcessors", Runtime.getRuntime().availableProcessors());
        result.put("driverMaxHeapBytes", Runtime.getRuntime().maxMemory());
        result.put("loadAverage", command("sysctl", "-n", "vm.loadavg"));
        result.put("foreignLoadAtStart", foreignLoad(experiment));
        return result;
    }
}
