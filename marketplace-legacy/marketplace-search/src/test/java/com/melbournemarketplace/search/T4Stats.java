package com.melbournemarketplace.search;

import java.util.*;

final class T4Stats {
    static Map<String, Object> summarize(List<Long> nanos, long elapsedNanos) {
        if (nanos.isEmpty()) throw new IllegalArgumentException("No samples");
        var sorted = nanos.stream().mapToLong(Long::longValue).sorted().toArray();
        return Map.of(
                "samples",
                sorted.length,
                "p50Millis",
                percentile(sorted, .5) / 1e6,
                "p90Millis",
                percentile(sorted, .9) / 1e6,
                "p95Millis",
                percentile(sorted, .95) / 1e6,
                "p99Millis",
                percentile(sorted, .99) / 1e6,
                "maxMillis",
                sorted[sorted.length - 1] / 1e6,
                "elapsedSeconds",
                elapsedNanos / 1e9,
                "throughputPerSecond",
                sorted.length / (elapsedNanos / 1e9));
    }

    private static long percentile(long[] sorted, double fraction) {
        return sorted[(int) Math.ceil(sorted.length * fraction) - 1];
    }
}
