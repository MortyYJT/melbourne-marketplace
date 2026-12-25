package com.melbournemarketplace.trade;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
class T2AuditTests {
    @Container static final PostgreSQLContainer<?> POSTGRES=new PostgreSQLContainer<>("postgres:17");
    @Test void detectorCountsSameVersionUpdatesAsDuplicateEffects() {
        var db=new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(),POSTGRES.getUsername(),POSTGRES.getPassword()));
        db.execute("CREATE TABLE listings(id uuid PRIMARY KEY,tradability_version bigint)");
        db.execute("CREATE TABLE inbox(event_id uuid PRIMARY KEY)");
        T2Measurements.installAuditTables(db);
        UUID id=UUID.randomUUID();String scope="'"+id+"'::uuid";
        db.update("INSERT INTO listings VALUES (?,0)",id);
        db.update("UPDATE listings SET tradability_version=1 WHERE id=?",id);
        assertThat(T2Measurements.duplicateEffects(db,scope)).isZero();
        db.update("UPDATE listings SET tradability_version=1 WHERE id=?",id);
        assertThat(db.queryForObject("SELECT count(*) FROM t2_projection_audit",Long.class)).isEqualTo(2);
        assertThat(T2Measurements.duplicateEffects(db,scope)).isEqualTo(1);
    }
}
