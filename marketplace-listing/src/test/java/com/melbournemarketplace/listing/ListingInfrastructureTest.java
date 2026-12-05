package com.melbournemarketplace.listing;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.GenericContainer;

// Shared by the listing test contexts; Ryuk removes this isolated database on JVM exit.
abstract class ListingInfrastructureTest {
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            // Every distinct Spring test context keeps its own connection pool; the default 100 runs out.
            .withCommand("postgres", "-c", "max_connections=300").withDatabaseName("listing_db").withUsername("listing_svc").withPassword("test-only-password");
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7.4").withExposedPorts(6379);
    static { POSTGRES.start(); REDIS.start(); }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("marketplace.redis.address", () -> "redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379));
    }
}
