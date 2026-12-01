package com.melbournemarketplace.listing;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
class ListingDatabaseBootstrapTests {
    static final String LISTING_PASSWORD = "listing'test-password";
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withUsername("postgres").withDatabaseName("bootstrap").withPassword("admin-test-password")
            .withEnv("USER_DB_PASSWORD", "user-test-password").withEnv("LISTING_DB_PASSWORD", LISTING_PASSWORD)
            .withCopyFileToContainer(MountableFile.forHostPath(Path.of("../deploy/postgres-init.sh")),
                    "/docker-entrypoint-initdb.d/10-services.sh");

    @Test
    void deploymentRoleOwnsOnlyItsDatabaseAndCanRunTheListingMigration() throws Exception {
        String url = "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432) + "/listing_db";
        Flyway.configure().dataSource(url, "listing_svc", LISTING_PASSWORD).load().migrate();
        try (var connection = DriverManager.getConnection(url, "listing_svc", LISTING_PASSWORD);
             var statement = connection.createStatement();
             var role = statement.executeQuery("SELECT rolsuper FROM pg_roles WHERE rolname=current_user")) {
            assertThat(role.next()).isTrue();
            assertThat(role.getBoolean(1)).isFalse();
        }
        assertThatThrownBy(() -> DriverManager.getConnection(url, "user_svc", "user-test-password").close())
                .isInstanceOf(SQLException.class).hasMessageContaining("permission denied");
    }
}
