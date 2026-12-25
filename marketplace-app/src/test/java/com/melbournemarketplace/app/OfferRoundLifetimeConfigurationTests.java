package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class OfferRoundLifetimeConfigurationTests {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(ctx -> ctx.getBeanFactory().setConversionService(ApplicationConversionService.getSharedInstance()))
            .withUserConfiguration(OfferRoundLifetime.class);

    @ParameterizedTest
    @ValueSource(strings = {"0s", "-1s", "1ns", "PT1.000000001S"})
    void invalidLifetimePreventsStartup(String duration) {
        runner.withPropertyValues("marketplace.offers.round-lifetime=" + duration)
                .run(ctx -> assertThat(ctx.getStartupFailure()).hasRootCauseInstanceOf(IllegalArgumentException.class)
                        .hasRootCauseMessage("Use a positive offer round lifetime in whole microseconds."));
    }

    @Test
    void acceptsOneMicrosecond() {
        runner.withPropertyValues("marketplace.offers.round-lifetime=1us")
                .run(ctx -> assertThat(ctx.getBean(OfferRoundLifetime.class).deadline(Instant.EPOCH))
                        .isEqualTo(Instant.EPOCH.plusNanos(1_000)));
    }
}
