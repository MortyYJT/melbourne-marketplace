package com.melbournemarketplace.app;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import java.io.IOException;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;

abstract class AppInfrastructure {
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17");
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7.4").withExposedPorts(6379);
    static final KeyPair KEYS;

    static {
        try {
            var generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            KEYS = generator.generateKeyPair();
        } catch (GeneralSecurityException exception) {
            throw new ExceptionInInitializerError(exception);
        }
        startLocal(POSTGRES, 5432);
        startLocal(REDIS, 6379);
    }

    private static void startLocal(GenericContainer<?> service, int port) {
        service.withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withPublishAllPorts(false)
                .withPortBindings(new PortBinding(Ports.Binding.bindIp("127.0.0.1"), ExposedPort.tcp(port))));
        service.start();
    }

    static void writeKey(java.nio.file.Path file, String type, byte[] data) throws IOException {
        Files.writeString(file, "-----BEGIN " + type + " KEY-----\n"
                + Base64.getMimeEncoder().encodeToString(data)
                + "\n-----END " + type + " KEY-----\n");
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry properties) throws IOException {
        var key = Files.createTempFile("app-public-", ".pem");
        key.toFile().deleteOnExit();
        var privateKey = Files.createTempFile("app-private-", ".pem");
        privateKey.toFile().deleteOnExit();
        writeKey(key, "PUBLIC", KEYS.getPublic().getEncoded());
        writeKey(privateKey, "PRIVATE", KEYS.getPrivate().getEncoded());
        properties.add("marketplace.auth.private-key", () -> privateKey.toUri().toString());
        properties.add("marketplace.auth.origin", () -> AuthHttp.ORIGIN);
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("marketplace.auth.public-key", () -> key.toUri().toString());
        properties.add("marketplace.auth.redis-address",
                () -> "redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379));
    }
}
