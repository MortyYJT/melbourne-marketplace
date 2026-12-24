package com.melbournemarketplace.trade;

import static org.assertj.core.api.Assertions.*;

import com.melbournemarketplace.common.BusinessException;
import com.melbournemarketplace.common.ErrorCode;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;

import java.util.UUID;

class OfferHotKeysTests {
    @Test
    void thresholdIsPerListingAndDisabledModeHasNoLimiter() {
        var meters = new SimpleMeterRegistry();
        try {
            var hotKeys = new OfferHotKeys(true, 1, meters);
            UUID id = UUID.randomUUID();
            hotKeys.check(id);
            assertThatThrownBy(() -> hotKeys.check(id))
                    .isInstanceOfSatisfying(
                            BusinessException.class,
                            exception ->
                                    assertThat(exception.errorCode())
                                            .isEqualTo(ErrorCode.RATE_LIMITED));
            hotKeys.check(UUID.randomUUID());
            var disabled = new OfferHotKeys(false, 1, meters);
            disabled.check(id);
            disabled.check(id);
            assertThat(meters.get("marketplace.hot_key.rejected").counter().count()).isEqualTo(1);
        } finally {
            meters.close();
        }
    }
}
