package com.melbournemarketplace.trade;

import static org.assertj.core.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class BenchStatsTests {
    @Test
    void nearestRankKeepsTheObservedTail() {
        var summary = BenchStats.latency(List.of(10L, 20L, 30L, 40L, 500L));
        assertThat(summary.get("samples")).isEqualTo(5);
        assertThat(summary.get("p50Millis")).isEqualTo(0.00003);
        assertThat(summary.get("p90Millis")).isEqualTo(0.0005);
        assertThat(summary.get("p99Millis")).isEqualTo(0.0005);
        assertThat(summary.get("maxMillis")).isEqualTo(0.0005);
    }

    @Test
    void emptyLatencyReportsOnlyTheCount() {
        assertThat(BenchStats.latency(List.of())).containsOnlyKeys("samples");
    }

    @Test
    void spreadReportsMedianAndRangeAcrossRepetitions() {
        assertThat(BenchStats.spread(List.of(3.0, 1.0, 2.0)))
                .containsEntry("median", 2.0).containsEntry("min", 1.0).containsEntry("max", 3.0);
        assertThat(BenchStats.spread(List.of(4.0, 1.0))).containsEntry("median", 2.5);
        assertThatThrownBy(() -> BenchStats.spread(List.of())).isInstanceOf(IllegalArgumentException.class);
    }
}
