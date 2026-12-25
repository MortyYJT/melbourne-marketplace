package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

// Constraint fixtures include open risk periods without the cancellation history required by the scanner.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.flyway.schemas=support_constraints", "spring.datasource.hikari.schema=support_constraints"})
class SupportSchemaTests extends AppInfrastructure {
    @Autowired JdbcTemplate jdbc;

    private UUID user() {
        var id = UUID.randomUUID();
        jdbc.update("INSERT INTO users(id,email,password_hash,display_name) VALUES (?,?,'test','Test')",
                id, id + "@example.invalid");
        return id;
    }

    @Test
    void rotatingTokensAndRiskPeriodsRequireClosingThePreviousRecord() {
        var user = user();
        var family = UUID.randomUUID();
        jdbc.update("INSERT INTO refresh_families(id,user_id) VALUES (?,?)", family, user);
        String token = "INSERT INTO refresh_tokens(token_hash,family_id,expires_at) VALUES (?,?,now()+interval '1 day')";
        jdbc.update(token, family.toString(), family);
        assertThatThrownBy(() -> jdbc.update(token, user.toString(), family)).isInstanceOf(DuplicateKeyException.class);
        jdbc.update("UPDATE refresh_tokens SET consumed_at=clock_timestamp() WHERE family_id=?", family);
        jdbc.update(token, user.toString(), family);

        String start = "INSERT INTO risk_flag_periods(id,user_id,trigger_count,threshold) VALUES (gen_random_uuid(),?,6,6)";
        jdbc.update(start, user);
        assertThatThrownBy(() -> jdbc.update(start, user)).isInstanceOf(DuplicateKeyException.class);
        jdbc.update("UPDATE risk_flag_periods SET ended_at=clock_timestamp() WHERE user_id=?", user);
        jdbc.update(start, user);
    }

    @Test
    void catalogHasTwoLevelsEvenWhenMovingAnExistingParent() {
        String insert = "INSERT INTO categories(id,parent_id,code,name_en,name_zh) VALUES (?,?,?,'Test','Test')";
        var root = UUID.randomUUID();
        var child = UUID.randomUUID();
        var other = UUID.randomUUID();
        jdbc.update(insert, root, null, root.toString());
        jdbc.update(insert, child, root, child.toString());
        assertThatThrownBy(() -> jdbc.update(insert, other, child, other.toString()))
                .isInstanceOf(DataIntegrityViolationException.class);
        jdbc.update(insert, other, null, other.toString());
        assertThatThrownBy(() -> jdbc.update("UPDATE categories SET parent_id=? WHERE id=?", other, root))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void consumerAndRecipientScopesAreIndependentOfOutboxRetention() {
        var event = UUID.randomUUID();
        String consume = "INSERT INTO inbox(consumer,event_id) VALUES (?,?)";
        jdbc.update(consume, "notifications", event);
        jdbc.update(consume, "cache", event);
        assertThatThrownBy(() -> jdbc.update(consume, "cache", event)).isInstanceOf(DuplicateKeyException.class);

        var recipient = user();
        var notification = UUID.randomUUID();
        String notify = """
                INSERT INTO notifications(id,user_id,event_id,subject_id,business_key,type,payload)
                VALUES (?,?,?,?,'trade-1','ReservationConfirmed','{}')
                """;
        jdbc.update(notify, notification, recipient, event, event);
        jdbc.update(notify, UUID.randomUUID(), user(), event, event);
        assertThatThrownBy(() -> jdbc.update(notify, UUID.randomUUID(), recipient, UUID.randomUUID(), event))
                .isInstanceOf(DuplicateKeyException.class);
        String email = "INSERT INTO email_deliveries(id,notification_id,status) VALUES (gen_random_uuid(),?,'UNKNOWN')";
        jdbc.update(email, notification);
        assertThatThrownBy(() -> jdbc.update(email, notification)).isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void incompleteReceiptsAndLeasesAreRejected() {
        var user = user();
        String receipt = """
                INSERT INTO idempotency_keys(user_id,operation,request_key,request_hash,status,expires_at)
                VALUES (?,'ACCEPT','key','digest',?,now()+interval '1 day')
                """;
        assertThatThrownBy(() -> jdbc.update(receipt, user, "IN_PROGRESS")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(receipt, user, "COMPLETED")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO outbox(event_id,aggregate_id,aggregate_type,aggregate_version,event_type,
                    payload,correlation_id,status,lease_owner)
                VALUES (gen_random_uuid(),?,'TRADE',1,'ReservationCreated','{}','test','SENDING',gen_random_uuid())
                """, user)).isInstanceOf(DataIntegrityViolationException.class);
    }
}
