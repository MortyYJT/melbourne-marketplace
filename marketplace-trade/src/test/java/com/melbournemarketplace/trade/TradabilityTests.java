package com.melbournemarketplace.trade;

import com.fasterxml.jackson.core.JsonProcessingException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.melbournemarketplace.common.Ids;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "marketplace.internal-token=trade-test-only")
@AutoConfigureMockMvc
class TradabilityTests extends TradeInfrastructureTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired TradabilityService service;
    @Autowired PlatformTransactionManager transactions;

    ResultActions command(UUID id, UUID owner, UUID key, boolean eligible, long version) throws Exception {
        return mvc.perform(put("/internal/v1/tradable-listings/" + id)
                .header("X-Internal-Token", "trade-test-only").header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content("{\"sellerId\":\"" + owner + "\",\"eligible\":"
                        + eligible + ",\"expectedVersion\":" + version + "}"));
    }
    @Test
    void authorityChangesWriteFullOutboxSnapshotsButReplaysAndNoOpsDoNot() throws Exception {
        UUID id = Ids.newId(), owner = Ids.newId(), key = UUID.randomUUID();
        command(id, owner, key, true, 0).andExpect(status().isOk());
        var event = jdbc.queryForMap("SELECT * FROM outbox WHERE aggregate_id=?", id);
        assertThat(event.get("aggregate_type")).isEqualTo("TradableListing");
        assertThat(event.get("event_type")).isEqualTo("ListingTradabilityChanged");
        assertThat(event.get("aggregate_version")).isEqualTo(1L);
        assertThat(event.get("status")).isEqualTo("PENDING");
        assertThat(((UUID) event.get("event_id")).version()).isEqualTo(7);
        var payload = new com.fasterxml.jackson.databind.ObjectMapper().readTree(event.get("payload").toString());
        assertThat(payload.get("eventId").asText()).isEqualTo(event.get("event_id").toString());
        assertThat(payload.get("listingId").asText()).isEqualTo(id.toString());
        assertThat(payload.get("sellerId").asText()).isEqualTo(owner.toString());
        assertThat(payload.get("status").asText()).isEqualTo("ELIGIBLE");
        assertThat(payload.get("eventType").asText()).isEqualTo("ListingTradabilityChanged");
        assertThat(payload.get("aggregateType").asText()).isEqualTo("TradableListing");
        assertThat(payload.get("schemaVersion").asInt()).isEqualTo(1);
        assertThat(payload.get("version").asLong()).isEqualTo(1);
        assertThat(payload.get("activeTradeId").isNull()).isTrue();
        assertThat(payload.get("correlationId").asText()).isEqualTo(event.get("correlation_id"));
        assertThat(java.time.Instant.parse(payload.get("occurredAt").asText()))
                .isEqualTo(service.get(id).updatedAt());
        command(id, owner, key, true, 0).andExpect(status().isOk());
        command(id, owner, UUID.randomUUID(), true, 1).andExpect(status().isOk());
        command(id, owner, UUID.randomUUID(), false, 0).andExpect(status().isConflict());
        assertThat(jdbc.queryForMap("SELECT * FROM outbox WHERE aggregate_id=?", id)).isEqualTo(event);
        command(id, owner, UUID.randomUUID(), false, 1).andExpect(status().isOk());
        assertThat(jdbc.queryForList("SELECT aggregate_version FROM outbox WHERE aggregate_id=? ORDER BY aggregate_version", Long.class, id))
                .containsExactly(1L, 2L);
        assertThat(jdbc.queryForObject("SELECT payload->>'status' FROM outbox WHERE aggregate_id=? AND aggregate_version=2", String.class, id))
                .isEqualTo("INELIGIBLE");
    }

    @Test
    void sellerIsCheckedBeforeVersionAndVersionBeforeTransition() throws Exception {
        UUID id = Ids.newId(), owner = Ids.newId();
        jdbc.update("INSERT INTO tradable_listings VALUES (?,?,'RESERVED',?,8,clock_timestamp())", id, owner, Ids.newId());
        command(id, Ids.newId(), UUID.randomUUID(), false, 7).andExpect(status().isForbidden());
        command(id, owner, UUID.randomUUID(), false, 7).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("VERSION_CONFLICT"));
        command(id, owner, UUID.randomUUID(), false, 8).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("LISTING_LOCKED"));
    }

    @Test
    void failedOutboxInsertRollsBackAuthorityAndCommandReceipt() throws Exception {
        UUID id = Ids.newId(), owner = Ids.newId(), key = UUID.randomUUID();
        command(id, owner, UUID.randomUUID(), true, 0).andExpect(status().isOk());
        // Fail just this listing's next event inside PostgreSQL, after its authority update.
        jdbc.execute("ALTER TABLE outbox ADD CONSTRAINT reject_test_event CHECK (aggregate_id <> '" + id
                + "'::uuid) NOT VALID");
        try {
            assertThatThrownBy(() -> service.command(id, key, new EligibilityCommand(owner, false, 1L)))
                    .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            assertThat(service.get(id).version()).isEqualTo(1);
            assertThat(service.get(id).status()).isEqualTo(TradabilityState.Status.ELIGIBLE);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM tradability_commands WHERE command_id=?", Integer.class, key)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id=?", Integer.class, id)).isEqualTo(1);
        } finally {
            jdbc.execute("ALTER TABLE outbox DROP CONSTRAINT reject_test_event");
        }
    }

    @Test
    void internalAuthenticationAndInputValidationAreReal() throws Exception {
        String path = "/internal/v1/tradable-listings/" + Ids.newId();
        for (String token : new String[]{"", "wrong"}) {
            mvc.perform(get(path).header("X-Internal-Token", token)).andExpect(status().isUnauthorized());
        }
        mvc.perform(get(path).header("X-Internal-Token", "trade-test-only")).andExpect(status().isNotFound());
        mvc.perform(put(path).header("X-Internal-Token", "trade-test-only").header("Idempotency-Key", UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON).content("{\"eligible\":true,\"expectedVersion\":0}"))
                .andExpect(status().isBadRequest());
    }
    @Test
    void publishUnpublishVersionsAndIdempotencyAreTransactional() throws Exception {
        UUID id = Ids.newId(), owner = Ids.newId(), key = UUID.randomUUID();
        String first = command(id, owner, key, true, 0).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ELIGIBLE")).andExpect(jsonPath("$.version").value(1))
                .andReturn().getResponse().getContentAsString();
        command(id, owner, UUID.randomUUID(), false, 1).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("INELIGIBLE")).andExpect(jsonPath("$.version").value(2));
        command(id, owner, key, true, 0).andExpect(status().isOk()).andExpect(content().json(first));
        command(id, owner, key, false, 1).andExpect(status().isUnprocessableEntity());
        command(Ids.newId(), owner, key, true, 0).andExpect(status().isUnprocessableEntity());
        UUID stale = UUID.randomUUID();
        command(id, owner, stale, true, 1).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("VERSION_CONFLICT")).andExpect(jsonPath("$.currentState.version").value(2));
        command(id, owner, UUID.randomUUID(), true, 2).andExpect(status().isOk()).andExpect(jsonPath("$.version").value(3));
        command(id, owner, stale, true, 1).andExpect(status().isConflict()).andExpect(jsonPath("$.currentState.version").value(2));
        command(id, Ids.newId(), UUID.randomUUID(), true, 3).andExpect(status().isForbidden());
        jdbc.update("UPDATE tradability_commands SET created_at=clock_timestamp()-interval '25 hours' WHERE command_id=?", key);
        command(id, owner, key, true, 0).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("VERSION_CONFLICT"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tradability_commands WHERE response_status IS NULL", Integer.class)).isZero();
    }
    @ParameterizedTest
    @CsvSource({"ELIGIBLE,true,200,ELIGIBLE", "RESERVED,true,200,RESERVED", "SOLD,true,409,LISTING_SOLD",
            "ELIGIBLE,false,200,INELIGIBLE", "INELIGIBLE,false,409,LISTING_LOCKED",
            "RESERVED,false,409,LISTING_LOCKED", "SOLD,false,409,LISTING_SOLD", "INELIGIBLE,true,200,ELIGIBLE"})
    void authorityTransitionTable(String state, boolean eligible, int expected, String result) throws Exception {
        UUID id = Ids.newId(), owner = Ids.newId();
        jdbc.update("""
                INSERT INTO tradable_listings (listing_id,seller_id,status,active_trade_id,version,updated_at)
                VALUES (?,?,?,?,7,clock_timestamp())
                """, id, owner, state, state.equals("RESERVED") ? Ids.newId() : null);
        var response = command(id, owner, UUID.randomUUID(), eligible, 7).andExpect(status().is(expected));
        response.andExpect(jsonPath(expected == 200 ? "$.status" : "$.code").value(result));
        boolean changed = expected == 200 && !state.equals(result);
        long version = changed ? 8 : 7;
        response.andExpect(jsonPath(expected == 200 ? "$.version" : "$.currentState.version").value(version));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id=?", Integer.class, id))
                .isEqualTo(changed ? 1 : 0);
        mvc.perform(get("/internal/v1/tradable-listings/" + id).header("X-Internal-Token", "trade-test-only"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(version))
                .andExpect(header().string("Cache-Control", "no-store"));
    }
    @Test
    void missingAuthorityHasNoFabricatedOfflineRow() throws Exception {
        command(Ids.newId(), Ids.newId(), UUID.randomUUID(), false, 0).andExpect(status().isNotFound());
        command(Ids.newId(), Ids.newId(), UUID.randomUUID(), true, 2).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("VERSION_CONFLICT"));
    }

    @Test
    void businessRollbackRemovesTheCommandClaimAndAuthorityTogether() {
        UUID id = Ids.newId(), key = UUID.randomUUID();
        new TransactionTemplate(transactions).executeWithoutResult(transaction -> {
            try { service.command(id, key, new EligibilityCommand(Ids.newId(), true, 0L)); }
            catch (JsonProcessingException exception) { throw new IllegalStateException(exception); }
            transaction.setRollbackOnly();
        });
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tradability_commands WHERE command_id=?", Integer.class, key)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tradable_listings WHERE listing_id=?", Integer.class, id)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id=?", Integer.class, id)).isZero();
    }

    @Test
    void concurrentDuplicatesReplayAndFreshInitialCommandsHaveOneVersionWinner() throws Exception {
        for (boolean sameKey : new boolean[]{true, false}) {
            UUID id = Ids.newId(), owner = Ids.newId(), commonKey = UUID.randomUUID();
            var barrier = new CyclicBarrier(2);
            try (var executor = Executors.newFixedThreadPool(2)) {
                var calls = new ArrayList<Future<Integer>>();
                for (int i = 0; i < 2; i++) {
                    UUID key = sameKey ? commonKey : UUID.randomUUID();
                    calls.add(executor.submit(() -> {
                        barrier.await();
                        return command(id, owner, key, true, 0).andReturn().getResponse().getStatus();
                    }));
                }
                assertThat(List.of(calls.get(0).get(), calls.get(1).get()))
                        .containsExactlyInAnyOrder(200, sameKey ? 200 : 409);
            }
            assertThat(jdbc.queryForObject("SELECT version FROM tradable_listings WHERE listing_id=?", Long.class, id)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id=?", Integer.class, id)).isEqualTo(1);
        }
    }
}
