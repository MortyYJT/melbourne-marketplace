package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.melbournemarketplace.user.UserContacts;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SchemaTests extends AppInfrastructure {
    @Autowired JdbcTemplate jdbc;

    @Test
    void allTwentySixTablesMatchTheDictionaryIncludingNullability() throws IOException {
        var expected = new ClassPathResource("schema-columns.txt").getContentAsString(StandardCharsets.UTF_8);
        var actual = jdbc.queryForList("""
                SELECT table_name || '.' || column_name || ' ' ||
                       CASE data_type WHEN 'timestamp with time zone' THEN 'timestamptz'
                                      WHEN 'ARRAY' THEN substr(udt_name, 2) || '[]'
                                      WHEN 'USER-DEFINED' THEN udt_name ELSE data_type END ||
                       CASE is_nullable WHEN 'YES' THEN ' nullable' ELSE '' END
                  FROM information_schema.columns
                 WHERE table_schema = current_schema() AND table_name NOT IN ('flyway_schema_history','live_listing_search')
                """, String.class);
        assertThat(actual).containsExactlyInAnyOrderElementsOf(expected.lines().toList());
        assertThat(jdbc.queryForObject("""
                SELECT is_updatable FROM information_schema.views
                WHERE table_schema=current_schema() AND table_name='live_listing_search'
                """, String.class)).isEqualTo("NO");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM pg_tables
                 WHERE schemaname = current_schema() AND tablename <> 'flyway_schema_history'
                """, Integer.class)).isEqualTo(26);
    }

    @Test
    void v1UpgradePreservesExistingAccountsAndReapplyingMigrationsChangesNothing() {
        var source = jdbc.getDataSource();
        var original = Flyway.configure().dataSource(source).schemas("upgrade").target("1").load();
        assertThat(original.migrate().migrationsExecuted).isEqualTo(1);
        var id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO upgrade.users(id,email,password_hash,display_name) VALUES (?,?,'fixture','Original')
                """, id, id + "@example.invalid");
        var current = Flyway.configure().dataSource(source).schemas("upgrade").load();
        assertThat(current.migrate().migrationsExecuted).isEqualTo(8);
        assertThat(current.migrate().migrationsExecuted).isZero();
        assertThat(jdbc.queryForObject("SELECT display_name FROM upgrade.users WHERE id=?", String.class, id))
                .isEqualTo("Original");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM pg_tables WHERE schemaname='upgrade' AND tablename <> 'flyway_schema_history'
                """, Integer.class)).isEqualTo(26);
    }

    @Test
    void existingBlankContactsSurviveUpgradeButCannotBackGrants(
            @Autowired UserContacts contacts, @Autowired TransactionTemplate transactions) {
        var source = jdbc.getDataSource();
        Flyway.configure().dataSource(source).schemas("contact_upgrade").target("4").load().migrate();
        var owner = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO contact_upgrade.users(id,email,password_hash,display_name) VALUES (?,?,'fixture','Test')
                """, owner, owner + "@example.invalid");
        jdbc.update("""
                INSERT INTO contact_upgrade.user_contacts(user_id,channel,contact_value)
                VALUES (?,'WECHAT',chr(160)),(?,'PHONE',chr(8199)),(?,'WHATSAPP',chr(8239))
                """, owner, owner, owner);
        var before = jdbc.queryForList("""
                SELECT channel,ascii(contact_value),created_at,updated_at FROM contact_upgrade.user_contacts
                ORDER BY channel
                """);
        var latest = Flyway.configure().dataSource(source).schemas("contact_upgrade").load();
        assertThat(latest.migrate().migrationsExecuted).isEqualTo(5);
        assertThat(latest.migrate().migrationsExecuted).isZero();
        assertThat(jdbc.queryForList("""
                SELECT channel,ascii(contact_value),created_at,updated_at FROM contact_upgrade.user_contacts
                ORDER BY channel
                """)).isEqualTo(before);
        transactions.executeWithoutResult(status -> {
            jdbc.execute("SET LOCAL search_path TO contact_upgrade");
            assertThat(contacts.channels(owner)).isEmpty();
            contacts.put(owner, "WECHAT", UUID.randomUUID().toString());
            assertThat(contacts.channels(owner)).containsExactly("WECHAT");
            contacts.remove(owner, "PHONE");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM user_contacts", Integer.class)).isEqualTo(2);
        });
    }

    @Test
    void onlyTheThreeCircularPointersWaitUntilCommit() {
        assertThat(jdbc.queryForList("""
                SELECT conrelid::regclass::text || ' -> ' || confrelid::regclass::text
                  FROM pg_constraint WHERE connamespace = current_schema()::regnamespace
                   AND condeferrable AND condeferred
                """, String.class)).containsExactlyInAnyOrder("listings -> listing_versions",
                "listings -> trades", "offers -> offer_rounds");
    }
}
