package com.melbournemarketplace.user;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;

// Singleton containers are shared by this JVM's contexts; Ryuk removes them on exit.
abstract class UserInfrastructureTest {
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("user_db").withUsername("user_svc").withPassword("test-only-password");
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7.4").withExposedPorts(6379);
    static final KeyPair KEYS;
    static final Path PRIVATE_KEY;
    static final Path PUBLIC_KEY;

    static {
        try {
            var generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            KEYS = generator.generateKeyPair();
            PRIVATE_KEY = Files.createTempFile("user-test-private-", ".pem");
            PUBLIC_KEY = Files.createTempFile("user-test-public-", ".pem");
            writePem(PRIVATE_KEY, "PRIVATE KEY", KEYS.getPrivate().getEncoded());
            writePem(PUBLIC_KEY, "PUBLIC KEY", KEYS.getPublic().getEncoded());
            PRIVATE_KEY.toFile().deleteOnExit();
            PUBLIC_KEY.toFile().deleteOnExit();
        } catch (Exception exception) {
            throw new ExceptionInInitializerError(exception);
        }
        POSTGRES.start();
        REDIS.start();
    }

    private static void writePem(Path path, String label, byte[] bytes) throws Exception {
        Files.writeString(path, "-----BEGIN " + label + "-----\n"
                + Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(bytes)
                + "\n-----END " + label + "-----\n");
    }

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("marketplace.redis.address", () -> "redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379));
        properties.add("marketplace.auth.private-key", () -> PRIVATE_KEY.toUri().toString());
        properties.add("marketplace.auth.public-key", () -> PUBLIC_KEY.toUri().toString());
        properties.add("marketplace.auth.key-id", () -> "integration-key");
    }
}
