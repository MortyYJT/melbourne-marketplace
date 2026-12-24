package com.melbournemarketplace.app;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import software.amazon.awssdk.services.s3.S3Client;

@Testcontainers
abstract class PrivatePhotoSupport extends PhotoHttpSupport {
    static final String BUCKET = "mp-fixture-" + UUID.randomUUID();
    private static final String ACCESS = randomHex(10);
    static final String SECRET = randomHex(24);
    @Autowired S3Client storage;
    @MockitoSpyBean PhotoStore store;

    @Container
    static final GenericContainer<?> STORE = new GenericContainer<>("chrislusf/seaweedfs:4.59")
            .withEnv("AWS_ACCESS_KEY_ID", ACCESS).withEnv("AWS_SECRET_ACCESS_KEY", SECRET)
            .withEnv("S3_BUCKET", BUCKET).withEnv("WEED_ADMIN_PASSWORD", randomHex(20))
            .withExposedPorts(8333)
            .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withPublishAllPorts(false)
                    .withPortBindings(new PortBinding(Ports.Binding.bindIp("127.0.0.1"), ExposedPort.tcp(8333))));

    private static String randomHex(int length) {
        var bytes = new byte[length];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    static String endpoint() {
        return "http://127.0.0.1:" + STORE.getMappedPort(8333);
    }

    @DynamicPropertySource
    static void storage(DynamicPropertyRegistry registry) {
        registry.add("marketplace.storage.endpoint", PrivatePhotoSupport::endpoint);
        registry.add("marketplace.storage.bucket", () -> BUCKET);
        registry.add("marketplace.storage.access-key", () -> ACCESS);
        registry.add("marketplace.storage.secret-key", () -> SECRET);
    }
}
