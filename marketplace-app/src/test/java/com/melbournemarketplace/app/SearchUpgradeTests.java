package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SearchUpgradeTests extends AppInfrastructure {
    @Test
    void upgradeIndexesExistingVersionsWithoutRewritingTheirContent(@Autowired JdbcTemplate jdbc) {
        var source = jdbc.getDataSource();
        Flyway.configure().dataSource(source).schemas("v6_search").target("6").load().migrate();
        var id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO v6_search.users(id,email,password_hash,display_name) VALUES (?,?,'fixture','Test')
                """, id, id + "@example.invalid");
        jdbc.update("""
                WITH item AS (
                    INSERT INTO v6_search.listings(id,seller_id,status,content_version,published_at,expires_at)
                    VALUES (?,?,'AVAILABLE',2,now(),now()+interval '1 day') RETURNING id
                )
                INSERT INTO v6_search.listing_versions(listing_id,version_no,title,description,category_id)
                SELECT item.id,n,title,'Ｓｉｌｖｅｒ',c.id FROM item
                CROSS JOIN (VALUES (1,'Previous'),(2,'Laptop')) data(n,title)
                JOIN v6_search.categories c ON c.code='electronics.computers'
                """, id, id);
        var content = """
                SELECT to_jsonb(v)-'search_vector' FROM v6_search.listing_versions v ORDER BY version_no
                """;
        var before = jdbc.queryForList(content, String.class);
        assertThat(before).hasSize(2);
        var latest = Flyway.configure().dataSource(source).schemas("v6_search").load();
        assertThat(latest.migrate().migrationsExecuted).isEqualTo(3);
        assertThat(latest.migrate().migrationsExecuted).isZero();
        assertThat(jdbc.queryForList(content, String.class)).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT search_vector::text FROM v6_search.live_listing_search", String.class))
                .contains("laptop", "silver", "electronics", "computers").doesNotContain("previous");
    }
}
