package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

class PhotoOriginTests {
    @Test
    void browserSignsThePublicHostWhileWritesStayInternal() {
        new ApplicationContextRunner().withUserConfiguration(PhotoStore.StorageConfig.class)
                .withPropertyValues("marketplace.storage.endpoint=http://store:8333",
                        "marketplace.storage.public-endpoint=https://market.example.test",
                        "marketplace.storage.access-key=fixture", "marketplace.storage.secret-key=fixture",
                        "marketplace.storage.bucket=market-photos")
                .run(context -> {
                    var client = context.getBean(S3Client.class);
                    var store = new PhotoStore(Optional.of(client), Optional.of(context.getBean(S3Presigner.class)),
                            "market-photos", Duration.ofMinutes(5));
                    assertThat(store.sign(UUID.randomUUID(), "images/item").url())
                            .startsWith("https://market.example.test/market-photos/images/item?")
                            .contains("X-Amz-Signature=");
                    assertThat(client.serviceClientConfiguration().endpointOverride().orElseThrow().getHost())
                            .isEqualTo("store");
                });
    }
}
