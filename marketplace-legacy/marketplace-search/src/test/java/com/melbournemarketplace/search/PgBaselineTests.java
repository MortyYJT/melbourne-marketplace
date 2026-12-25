package com.melbournemarketplace.search;

import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

import java.nio.file.*;
import java.util.*;

@SpringBootTest
@ActiveProfiles("pg-baseline")
@Testcontainers
class PgBaselineTests {
    @Container
    static final PostgreSQLContainer<?> PG =
            new PostgreSQLContainer<>("postgres:17").withDatabaseName("listing_db");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        r.add("marketplace.baseline.url", PG::getJdbcUrl);
        r.add("marketplace.baseline.username", () -> "listing_search_baseline");
        r.add("marketplace.baseline.password", () -> "baseline-test");
    }

    @Autowired PgBaseline baseline;
    @Autowired NamedParameterJdbcTemplate baselineJdbc;
    @Autowired TransactionTemplate baselineTransaction;

    @BeforeAll
    static void fixture() throws Exception {
        var jdbc =
                new JdbcTemplate(
                        new DriverManagerDataSource(
                                PG.getJdbcUrl(), PG.getUsername(), PG.getPassword()));
        PG.copyFileToContainer(
                org.testcontainers.utility.MountableFile.forHostPath(
                        Path.of("../marketplace-listing/src/main/resources/db/migration")),
                "/tmp/migrations");
        var migrated =
                PG.execInContainer(
                        "sh",
                        "-c",
                        "for file in /tmp/migrations/V*.sql; do psql -U \"$1\" -d \"$2\" -v"
                            + " ON_ERROR_STOP=1 -f \"$file\" || exit $?; done",
                        "migrate",
                        PG.getUsername(),
                        PG.getDatabaseName());
        assertThat(migrated.getExitCode()).as(migrated.getStderr()).isZero();
        PG.copyFileToContainer(
                org.testcontainers.utility.MountableFile.forHostPath(
                        Path.of("../../infrastructure/search/pg-baseline.sql")),
                "/tmp/setup.sql");
        var setup =
                PG.execInContainer(
                        "env",
                        "BASELINE_PASSWORD=baseline-test",
                        "psql",
                        "-U",
                        PG.getUsername(),
                        "-d",
                        PG.getDatabaseName(),
                        "-v",
                        "ON_ERROR_STOP=1",
                        "-f",
                        "/tmp/setup.sql");
        assertThat(setup.getExitCode()).as(setup.getStderr()).isZero();
        assertThat(
                        jdbc.queryForObject(
                                "SELECT count(*) FROM pg_indexes WHERE"
                                        + " indexname='listings_search_english'",
                                Integer.class))
                .isEqualTo(1);
        jdbc.update(
                "INSERT INTO baseline_suburb_centroids VALUES"
                    + " ('Carlton',-37.800,144.968),('Fitzroy',-37.801,144.979),('Richmond',-37.820,145.002)");
        for (int i = 1; i <= 4; i++)
            jdbc.update(
                    "INSERT INTO"
                        + " listings(id,seller_id,title,description,category,condition,status,suburb,price_cents,image_refs,created_at,updated_at,archived,content_version,tradability_version)"
                        + " VALUES (?,?,'Running chair','Garden"
                        + " tables','furniture','GOOD',?,?,?,ARRAY['demo/chair.jpg'],'2026-12-01T00:00:00Z','2026-12-01T00:00:00Z',false,1,?)",
                    UUID.fromString(String.format("01950000-0000-7000-8000-%012d", i)),
                    UUID.randomUUID(),
                    i == 4 ? "DRAFT" : "AVAILABLE",
                    new String[] {"Carlton", "Fitzroy", "Richmond", "Carlton"}[i - 1],
                    i * 1000L,
                    i == 4 ? 0 : 1);
    }

    @Test
    void sameFiltersGeoAndKeysetOnImmutableFixture() {
        var query =
                new SearchQuery(
                        "chairs",
                        "furniture",
                        1000L,
                        3000L,
                        SearchQuery.Condition.GOOD,
                        SearchQuery.Status.AVAILABLE,
                        "Carlton",
                        10.0,
                        SearchQuery.Sort.DISTANCE,
                        2,
                        null);
        var first = baseline.search(query);
        assertThat(first.items()).hasSize(2);
        assertThat(first.items().getFirst().distanceKm()).isZero();
        var second =
                baseline.search(
                        new SearchQuery(
                                query.q(),
                                query.category(),
                                query.minPriceCents(),
                                query.maxPriceCents(),
                                query.condition(),
                                query.status(),
                                query.originSuburb(),
                                query.radiusKm(),
                                query.sort(),
                                query.size(),
                                first.nextCursor()));
        assertThat(second.items()).hasSize(1);
        assertThat(second.nextCursor()).isNull();
        assertThat(second.items().getFirst().distanceKm())
                .isGreaterThan(first.items().getLast().distanceKm());
        assertThat(first.items().getLast().id()).isLessThan(second.items().getFirst().id());
    }

    @Test
    void baselineConnectionAndRoleAreReadOnly() {
        String readOnly =
                baselineTransaction.execute(
                        status ->
                                baselineJdbc.queryForObject(
                                        "SHOW transaction_read_only", Map.of(), String.class));
        assertThat(readOnly).isEqualTo("on");
        assertThatThrownBy(
                        () ->
                                baselineTransaction.execute(
                                        status ->
                                                baselineJdbc.update(
                                                        "DELETE FROM listings", Map.of())))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
    }
}
