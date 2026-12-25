package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CatalogMigrationTests extends AppInfrastructure {
    @Autowired JdbcTemplate jdbc;

    @Test
    void aLateFailureLeavesNoDictionaryOrDistancesAndCanBeRetried() {
        var source = jdbc.getDataSource();
        var old = Flyway.configure().dataSource(source).schemas("catalog").target("5").load();
        assertThat(old.migrate().migrationsExecuted).isEqualTo(5);
        var latest = Flyway.configure().dataSource(source).schemas("catalog").load();
        jdbc.execute("""
                CREATE FUNCTION catalog.fail_import() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF (SELECT count(*) FROM catalog.suburb_distances) = 327184 THEN
                        RAISE EXCEPTION 'Matrix complete, fail import';
                    END IF;
                    RETURN NULL;
                END; $$
                """);
        jdbc.execute("""
                CREATE TRIGGER fail_import AFTER INSERT ON catalog.suburb_distances
                FOR EACH STATEMENT EXECUTE FUNCTION catalog.fail_import()
                """);
        assertThatThrownBy(latest::migrate).isInstanceOf(FlywayException.class)
                .hasStackTraceContaining("Matrix complete, fail import");
        assertThat(jdbc.queryForObject("""
                SELECT (SELECT count(*) FROM catalog.categories) + (SELECT count(*) FROM catalog.suburbs)
                       + (SELECT count(*) FROM catalog.suburb_distances)
                """, Long.class)).isZero();
        assertThat(jdbc.queryForList("""
                SELECT version FROM catalog.flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank
                """, String.class)).containsExactly("1", "2", "3", "4", "5");
        jdbc.execute("DROP TRIGGER fail_import ON catalog.suburb_distances");
        jdbc.execute("DROP FUNCTION catalog.fail_import()");

        var existing = jdbc.queryForObject("""
                INSERT INTO catalog.suburbs VALUES (gen_random_uuid(),'existing','Existing','0300','previous',0,0)
                RETURNING id::text
                """, String.class);
        assertThatThrownBy(latest::migrate).isInstanceOf(FlywayException.class)
                .hasStackTraceContaining("Catalog tables must be empty");
        assertThat(jdbc.queryForList("SELECT id::text FROM catalog.suburbs", String.class)).containsExactly(existing);
        jdbc.update("DELETE FROM catalog.suburbs WHERE id::text=?", existing);

        assertThat(latest.migrate().migrationsExecuted).isEqualTo(4);
        assertThat(latest.migrate().migrationsExecuted).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT count(*)=572 AND count(DISTINCT postcode)=284
                  AND bool_and(dataset_version='abs-2021-2gmel-v1') FROM catalog.suburbs
                """, Boolean.class)).isTrue();
        assertThat(jdbc.queryForObject("""
                SELECT count(*)=327184 AND count(*) FILTER (WHERE d.origin_id=d.target_id AND d.distance_m=0)=572
                  AND min(d.distance_m) FILTER (WHERE d.origin_id<>d.target_id)=556 AND max(d.distance_m)=147239
                  AND bool_and(d.dataset_version=a.dataset_version AND d.dataset_version=b.dataset_version)
                  AND bool_and(d.distance_m=r.distance_m)
                FROM catalog.suburb_distances d JOIN catalog.suburbs a ON a.id=d.origin_id
                  JOIN catalog.suburbs b ON b.id=d.target_id
                  JOIN catalog.suburb_distances r ON d.origin_id=r.target_id AND d.target_id=r.origin_id
                """, Boolean.class)).isTrue();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM catalog.categories WHERE enabled AND parent_id IS NULL
                """, Integer.class)).isEqualTo(8);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM (
                    SELECT parent_id FROM catalog.categories WHERE enabled AND parent_id IS NOT NULL
                    GROUP BY parent_id HAVING count(*)>=3 AND count(*) FILTER (WHERE name_en='Other')=1
                ) groups
                """, Integer.class)).isEqualTo(8);
    }
}
