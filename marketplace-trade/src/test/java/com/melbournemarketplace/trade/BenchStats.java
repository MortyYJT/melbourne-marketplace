package com.melbournemarketplace.trade;

import java.util.*;

/** Nearest-rank quantiles over raw samples, plus spread across repetitions (no interpolation). */
final class BenchStats {
    private BenchStats() {}

    static double percentile(long[] sorted, double fraction) {
        if (sorted.length == 0) throw new IllegalArgumentException("No samples");
        return sorted[Math.max(0, (int) Math.ceil(sorted.length * fraction) - 1)];
    }

    /** Latency summary in milliseconds from nanosecond samples. */
    static Map<String, Object> latency(Collection<Long> nanos) {
        var sorted = nanos.stream().mapToLong(Long::longValue).sorted().toArray();
        var result = new LinkedHashMap<String, Object>();
        result.put("samples", sorted.length);
        if (sorted.length == 0) return result;
        result.put("p50Millis", percentile(sorted, .50) / 1e6);
        result.put("p90Millis", percentile(sorted, .90) / 1e6);
        result.put("p95Millis", percentile(sorted, .95) / 1e6);
        result.put("p99Millis", percentile(sorted, .99) / 1e6);
        result.put("maxMillis", sorted[sorted.length - 1] / 1e6);
        return result;
    }

    /** Median, min and max of one metric across repetitions; no single best run is selected. */
    static Map<String, Object> spread(List<Double> values) {
        if (values.isEmpty()) throw new IllegalArgumentException("No repetitions");
        var sorted = values.stream().sorted().toList();
        int n = sorted.size();
        double median = n % 2 == 1 ? sorted.get(n / 2) : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2;
        var result = new LinkedHashMap<String, Object>();
        result.put("repetitions", n);
        result.put("median", median);
        result.put("min", sorted.getFirst());
        result.put("max", sorted.getLast());
        return result;
    }
}
