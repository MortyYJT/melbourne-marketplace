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
            .withEnv("TRADE_DB_PASSWORD", "trade-test-password")
            .withCopyFileToContainer(MountableFile.forHostPath(Path.of("../../deploy/postgres-init.sh")),
                    "/docker-entrypoint-initdb.d/10-services.sh")
            .withCopyFileToContainer(MountableFile.forHostPath(Path.of("../../deploy/provision-listing-db.sh")),
                    "/provision-listing-db.sh");

    @Test
    void deploymentProvisioningIsRepeatableAndRoleCanRunMigrationOnItsOwnDatabaseOnly() throws Exception {
        // The stable first-init script creates only user data, as on an existing deployment.
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement();
             var database = statement.executeQuery("SELECT count(*) FROM pg_database WHERE datname='listing_db'")) {
            database.next();
            assertThat(database.getInt(1)).isZero();
        }
        var missingPassword = POSTGRES.execInContainer("env", "-u", "LISTING_DB_PASSWORD", "sh", "/provision-listing-db.sh");
        assertThat(missingPassword.getExitCode()).isNotZero();
        assertThat(missingPassword.getStderr()).contains("LISTING_DB_PASSWORD");
        var first = POSTGRES.execInContainer("sh", "/provision-listing-db.sh");
        assertThat(first.getExitCode()).isZero();
        assertThat(first.getStdout() + first.getStderr()).doesNotContain(LISTING_PASSWORD);
        String url = "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432) + "/listing_db";
        Flyway.configure().dataSource(url, "listing_svc", LISTING_PASSWORD).target("4").load().migrate();
        String id = java.util.UUID.randomUUID().toString();
        try (var connection = DriverManager.getConnection(url, "listing_svc", LISTING_PASSWORD);
             var statement = connection.createStatement()) {
            statement.execute("INSERT INTO listings VALUES ('" + id + "','" + java.util.UUID.randomUUID()
                    + "','Existing desk','Used desk','furniture','GOOD',100,ARRAY['image'],'Carlton','DRAFT',1,0,false,now(),now())");
        }
        Flyway.configure().dataSource(url, "listing_svc", LISTING_PASSWORD).load().migrate();
        try (var connection = DriverManager.getConnection(url, "listing_svc", LISTING_PASSWORD);
             var statement = connection.createStatement()) {
            try (var row = statement.executeQuery("SELECT title,read_version FROM listings WHERE id='" + id + "'")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString(1)).isEqualTo("Existing desk");
                assertThat(row.getLong(2)).isEqualTo(1);
            }
            statement.execute("UPDATE listings SET title='Updated desk' WHERE id='" + id + "'");
            try (var row = statement.executeQuery("SELECT read_version FROM listings WHERE id='" + id + "'")) {
                assertThat(row.next()).isTrue(); assertThat(row.getLong(1)).isEqualTo(2);
            }
        }
        // Retry must preserve both the schema and the original role password.
        var retry = POSTGRES.execInContainer("env", "LISTING_DB_PASSWORD=different-test-password", "sh", "/provision-listing-db.sh");
        assertThat(retry.getExitCode()).isZero();
        try (var connection = DriverManager.getConnection(url, "listing_svc", LISTING_PASSWORD);
             var statement = connection.createStatement();
             var role = statement.executeQuery("SELECT rolsuper FROM pg_roles WHERE rolname=current_user")) {
            assertThat(role.next()).isTrue();
            assertThat(role.getBoolean(1)).isFalse();
        }
        assertThat(Flyway.configure().dataSource(url, "listing_svc", LISTING_PASSWORD).load().info().current().getVersion().toString())
                .isEqualTo("6");
        assertThatThrownBy(() -> DriverManager.getConnection(url, "user_svc", "user-test-password").close())
                .isInstanceOf(SQLException.class).hasMessageContaining("permission denied");
        String userUrl = url.replace("/listing_db", "/user_db");
        assertThatThrownBy(() -> DriverManager.getConnection(userUrl, "listing_svc", LISTING_PASSWORD).close())
                .isInstanceOf(SQLException.class).hasMessageContaining("permission denied");
    }
}
