package com.melbournemarketplace.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.user.UserAccounts;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class MailTransportTests {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(ResendReceiver.class, QqMailReceiver.class)
            .withBean(UserAccounts.class, () -> mock(UserAccounts.class))
            .withBean(ObjectMapper.class, ObjectMapper::new)
            .withPropertyValues("marketplace.auth.origin=https://market.example",
                    "marketplace.email.from=sender@example.org", "marketplace.email.token=placeholder");

    @Test
    void qqRequiresExplicitSelectionAndSeparateCredentials() {
        var qq = context.withPropertyValues("marketplace.email.provider=qq",
                "marketplace.email.qq.address=sender@qq.com");
        qq.withPropertyValues("marketplace.email.qq.code=placeholder")
                .run(c -> assertThat(c).doesNotHaveBean(EmailReceiver.class));
        var enabled = qq.withPropertyValues("marketplace.email.drain.enabled=true");
        enabled.run(c -> assertThat(c).doesNotHaveBean(EmailReceiver.class));
        enabled.withPropertyValues("marketplace.email.qq.code=placeholder").run(c -> {
            assertThat(c).hasSingleBean(EmailReceiver.class);
            assertThat(c).hasSingleBean(QqMailReceiver.class);
        });
    }

    @Test
    void existingResendConfigurationStillWorksAndUnknownProvidersStayOff() {
        var enabled = context.withPropertyValues("marketplace.email.drain.enabled=true");
        enabled.run(c -> assertThat(c).hasSingleBean(ResendReceiver.class));
        enabled.withPropertyValues("marketplace.email.provider=other")
                .run(c -> assertThat(c).doesNotHaveBean(EmailReceiver.class));
    }
}
