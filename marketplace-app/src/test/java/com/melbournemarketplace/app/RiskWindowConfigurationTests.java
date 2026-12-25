package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.melbournemarketplace.common.RiskEvents;
import com.melbournemarketplace.listing.DraftListings;
import com.melbournemarketplace.user.CancellationRisk;
import com.melbournemarketplace.user.UserAccounts;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class RiskWindowConfigurationTests {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(ctx -> ctx.getBeanFactory().setConversionService(ApplicationConversionService.getSharedInstance()))
            .withBean(UserAccounts.class, () -> mock(UserAccounts.class))
            .withBean(CancellationRisk.class, () -> mock(CancellationRisk.class))
            .withBean(RiskEvents.class, () -> mock(RiskEvents.class))
            .withBean(DraftListings.class, () -> mock(DraftListings.class))
            .withUserConfiguration(RiskPeriods.class);

    @ParameterizedTest
    @ValueSource(strings = {"0s", "-1s", "1ns", "PT4.000000001S", "PT9007199254.740993S"})
    void invalidWindowStopsStartup(String duration) {
        runner.withPropertyValues("marketplace.risk.cancellation-window=" + duration)
                .run(ctx -> assertThat(ctx.getStartupFailure()).hasRootCauseInstanceOf(IllegalArgumentException.class)
                        .hasRootCauseMessage("Use a positive cancellation window of at most 2^53 whole microseconds."));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1us", "720h", "PT9007199254.740992S"})
    void exactWindowsStart(String duration) {
        runner.withPropertyValues("marketplace.risk.cancellation-window=" + duration)
                .run(ctx -> assertThat(ctx).hasSingleBean(RiskPeriods.class));
    }
}
