package com.melbournemarketplace.search;

import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.util.List;

class T4StatsTests {
    @Test
    void nearestRankKeepsTheObservedTailRatherThanInterpolatingItAway() {
        var summary = T4Stats.summarize(List.of(10L, 20L, 30L, 40L, 500L), 1_000_000_000L);
        assertThat(summary.get("p50Millis")).isEqualTo(0.00003);
        assertThat(summary.get("p90Millis")).isEqualTo(0.0005);
        assertThat(summary.get("p95Millis")).isEqualTo(0.0005);
        assertThat(summary.get("p99Millis")).isEqualTo(0.0005);
        assertThat(summary.get("throughputPerSecond")).isEqualTo(5.0);
    }

    @Test
    void emptySampleSetIsReportedExplicitly() {
        assertThatThrownBy(() -> T4Stats.summarize(List.of(), 1))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
