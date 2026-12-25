package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.melbournemarketplace.trade.ContactCommitments.Stage;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class TradeContactWindowTests {
    @Test
    void firstConfirmationAndMutualCompletionUseSeparateExclusiveDeadlines() {
        var window = Duration.ofDays(7);
        var first = Instant.parse("2026-01-01T00:00:00.123456Z");
        var completed = first.plusSeconds(300);
        var deadline = first.plus(window);
        var pending = new Stage("PENDING_COMPLETION", 3, first, deadline, null, null);
        assertThat(pending.visible(deadline.minusNanos(1000))).isTrue();
        assertThat(pending.visible(deadline)).isFalse();
        assertThat(pending.elapsed(deadline)).isTrue();
        var sold = new Stage("COMPLETED", 4, first, deadline, completed, completed.plus(window));
        assertThat(sold.visible(deadline)).isTrue();
        assertThat(sold.visible(completed.plus(window).minusNanos(1000))).isTrue();
        assertThat(sold.visible(completed.plus(window))).isFalse();
    }

    @ParameterizedTest
    @CsvSource({"6,-1", "6,0", "6,1", "7,-1", "7,0", "7,1", "8,-1", "8,0", "8,1"})
    void aSevenDaySaleRetainsTheOriginalCutoff(int configuredDays, long offsetMicros) {
        var soldAt = Instant.parse("2026-04-01T12:34:56.123456Z");
        var original = soldAt.plus(Duration.ofDays(7));
        var sale = new Stage("COMPLETED", 4, soldAt.minusSeconds(600), original.minusSeconds(300), soldAt, original);
        var policy = new ContactDeadline(Duration.ofDays(configuredDays));
        var next = policy.atCompletion(soldAt);
        assertThat(next).isEqualTo(soldAt.plus(Duration.ofHours(24L * configuredDays)));
        var laterSale = new Stage("COMPLETED", 4, soldAt.minusSeconds(600), original.minusSeconds(300), soldAt, next);
        assertThat(laterSale.visible(next.plusNanos(offsetMicros * 1000))).isEqualTo(offsetMicros < 0);
        var at = original.plusNanos(offsetMicros * 1000);
        assertThat(sale.visible(at))
                .as("new sale policy %s days, offset %s microseconds", configuredDays, offsetMicros)
                .isEqualTo(offsetMicros < 0);
    }

    @Test
    void contactPolicyMatchesDatabasePrecision() {
        var clock = new ContactDeadline(Duration.ofNanos(1000));
        assertThat(clock.atCompletion(Instant.EPOCH)).isEqualTo(Instant.EPOCH.plusNanos(1000));
        assertThatThrownBy(() -> new ContactDeadline(Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ContactDeadline(Duration.ofNanos(1001))).isInstanceOf(IllegalArgumentException.class);
    }
}
