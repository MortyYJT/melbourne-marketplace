package com.melbournemarketplace.listing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.Ids;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.redisson.api.RMap;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.DockerClientFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class ListingCacheTests extends ListingInfrastructureTest {
    @Autowired ListingService service;
    @MockitoSpyBean ListingMapper listings;
    @MockitoSpyBean ListingDetailCache cache;
    @Autowired PublicationClaims claims;
    @Autowired TradabilityInbox inbox;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired RedissonClient redis;
    @MockitoSpyBean ListingCacheStore store;
    @Autowired MockMvc mvc;
    @Autowired PlatformTransactionManager transactions;

    RMap<String, String> bucket(UUID id) { return redis.getMap(ListingCacheStore.key(id), StringCodec.INSTANCE); }
    void clearLocal() {
        Object target = org.springframework.test.util.AopTestUtils.getUltimateTargetObject(cache);
        ((com.github.benmanes.caffeine.cache.Cache<?, ?>) org.springframework.test.util.ReflectionTestUtils.getField(target, "local")).invalidateAll();
    }
    String payload(UUID id) { return bucket(id).get("payload"); }
    UUID fixture(UUID owner, String state) {
        UUID id = Ids.newId();
        listings.insert(id, owner, new ListingInput("Desk", "Used desk", "furniture", ListingInput.Condition.GOOD,
                100L, List.of("demo/desk.jpg"), "Carlton"));
        jdbc.update("UPDATE listings SET status=?,tradability_version=? WHERE id=?", state, state.equals("DRAFT") ? 0 : 1, id);
        return id;
    }

    @Test
    void readVersionOrdersEveryWritePathWithoutChangingThePublicView() throws Exception {
        UUID owner = Ids.newId(), id = Ids.newId();
        listings.insert(id, owner, new ListingInput("Desk", "Used desk", "furniture", ListingInput.Condition.GOOD,
                100L, List.of("demo/desk.jpg"), "Carlton"));
        assertThat(revision(id)).isEqualTo(1);
        mvc.perform(patch("/api/v1/listings/" + id).with(jwt().jwt(token -> token.subject(owner.toString())))
                .contentType(MediaType.APPLICATION_JSON).content("{\"expectedContentVersion\":1,\"title\":\"Updated\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.readVersion").doesNotExist());
        assertThat(revision(id)).isEqualTo(2);
        assertThat(bucket(id).get("version")).isEqualTo("2");
        var claim = claims.claim(id, owner, UUID.randomUUID(), true, 2);
        claims.finish(claim, new TradeClient.Reply(new TradeApi.Snapshot(id, owner, "ELIGIBLE", null, 1, Instant.now()), null));
        assertThat(revision(id)).isEqualTo(3);
        assertThat(bucket(id).get("version")).isEqualTo("3");
        inbox.accept(new TradabilityEvent(Ids.newId(), "ListingTradabilityChanged", 1, "TradableListing", id,
                owner, "INELIGIBLE", null, 2, Instant.now(), "cache-test"));
        assertThat(revision(id)).isEqualTo(4);
        assertThat(bucket(id).get("version")).isEqualTo("4");
        service.archive(id, owner, 2);
        assertThat(revision(id)).isEqualTo(5);
        assertThat(bucket(id).get("version")).isEqualTo("5");
    }
    long revision(UUID id) {
        return jdbc.queryForObject("SELECT read_version FROM listings WHERE id=?", Long.class, id);
    }

    @Test
    void availablePublicDetailHitsRedisButOwnerReadsDatabaseAndNoStoreRemains() throws Exception {
        UUID owner = Ids.newId(), id = fixture(owner, "AVAILABLE");
        clearInvocations(listings);
        mvc.perform(get("/api/v1/listings/" + id)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"));
        assertThat(payload(id)).isNotNull();
        assertThat(bucket(id).remainTimeToLive()).isBetween(1L, 60000L);
        assertThat(store.get(id).deadline() - System.nanoTime()).isBetween(1L, Duration.ofSeconds(5).toNanos());
        service.get(id, Ids.newId());
        verify(listings, times(1)).find(id);
        jdbc.update("UPDATE listings SET title='New metadata' WHERE id=?", id);
        mvc.perform(get("/api/v1/listings/" + id).with(jwt().jwt(token -> token.subject(owner.toString()))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.title").value("New metadata"))
                .andExpect(header().string("Cache-Control", "no-store"));
        verify(listings, times(2)).find(id);
        assertThat(json.readTree(payload(id)).path("title").asText()).isEqualTo("Desk");
    }

    @Test
    void ownerHiddenReservedSoldAndMissingViewsNeverPopulateThePublicCache() throws Exception {
        UUID owner = Ids.newId();
        for (String state : List.of("DRAFT", "OFFLINE", "AVAILABLE", "RESERVED", "SOLD")) {
            UUID id = fixture(owner, state);
            service.get(id, owner);
            assertThat(payload(id)).isNull();
            if (!state.equals("AVAILABLE")) {
                mvc.perform(get("/api/v1/listings/" + id)).andExpect(status().is(state.equals("DRAFT") || state.equals("OFFLINE") ? 404 : 200));
                assertThat(payload(id)).isNull();
            }
            jdbc.update("UPDATE listings SET archived=true WHERE id=?", id);
            service.get(id, owner);
            mvc.perform(get("/api/v1/listings/" + id)).andExpect(status().isNotFound());
            assertThat(payload(id)).isNull();
        }
        UUID missing = Ids.newId();
        mvc.perform(get("/api/v1/listings/" + missing)).andExpect(status().isNotFound());
        assertThat(payload(missing)).isNull();
    }

    @Test
    void missingAndMalformedEntriesReloadFromPostgres() {
        UUID id = fixture(Ids.newId(), "AVAILABLE");
        var token = store.begin(id);
        bucket(id).put("payload", "not-json");
        bucket(id).put("expiresAt", Long.toString(token.begunAt() + 5000));
        assertThat(service.get(id, null).status()).isEqualTo(ListingStatus.AVAILABLE);
        bucket(id).delete();
        clearLocal();
        clearInvocations(listings);
        service.get(id, null);
        service.get(id, null);
        verify(listings, times(1)).find(id);
    }

    @Test
    void metadataPatchAndArchiveEvictAfterCommit() throws Exception {
        UUID owner = Ids.newId(), id = fixture(owner, "AVAILABLE");
        service.get(id, null);
        // Simulate an old public entry surviving a previous failed invalidation.
        jdbc.update("UPDATE listings SET status='OFFLINE',tradability_version=2 WHERE id=?", id);
        mvc.perform(patch("/api/v1/listings/" + id).with(jwt().jwt(token -> token.subject(owner.toString())))
                .contentType(MediaType.APPLICATION_JSON).content("{\"expectedContentVersion\":1,\"title\":\"Updated\"}"))
                .andExpect(status().isOk());
        assertThat(payload(id)).isNull();
        jdbc.update("UPDATE listings SET status='AVAILABLE',tradability_version=3 WHERE id=?", id);
        service.get(id, null);
        jdbc.update("UPDATE listings SET status='OFFLINE',tradability_version=4 WHERE id=?", id);
        service.archive(id, owner, 2);
        assertThat(payload(id)).isNull();
    }

    @Test
    void projectionEvictsOnlyAfterCommitAndRollbackKeepsTheCache() throws Exception {
        UUID owner = Ids.newId(), id = fixture(owner, "AVAILABLE");
        service.get(id, null);
        var claim = claims.claim(id, owner, UUID.randomUUID(), false, 1);
        var reply = new TradeClient.Reply(new TradeApi.Snapshot(id, owner, "INELIGIBLE", null, 2, Instant.now()), null);
        var transaction = new TransactionTemplate(transactions);
        transaction.executeWithoutResult(status -> {
            try { claims.finish(claim, reply); }
            catch (Exception exception) { throw new AssertionError(exception); }
            assertThat(payload(id)).isNotNull();
            status.setRollbackOnly();
        });
        assertThat(payload(id)).isNotNull();
        claims.finish(claim, reply);
        assertThat(payload(id)).isNull();
        assertThat(listings.find(id).status()).isEqualTo(ListingStatus.OFFLINE);
    }

    @Test
    void redisReadWriteAndEvictionFailuresDoNotFailDatabaseRequests() throws Exception {
        UUID owner = Ids.newId(), id = fixture(owner, "AVAILABLE");
        service.get(id, null);
        clearLocal();
        clearInvocations(cache, store);
        var docker = DockerClientFactory.instance().client();
        docker.pauseContainerCmd(REDIS.getContainerId()).exec();
        try {
            clearInvocations(listings);
            mvc.perform(get("/api/v1/listings/" + id)).andExpect(status().isOk());
            verify(listings, times(1)).find(id);
            verify(cache, times(1)).get(id, null);
            verify(store, never()).fill(any(Listing.class), any());
            jdbc.update("UPDATE listings SET status='OFFLINE',tradability_version=2 WHERE id=?", id);
            mvc.perform(patch("/api/v1/listings/" + id).with(jwt().jwt(token -> token.subject(owner.toString())))
                    .contentType(MediaType.APPLICATION_JSON).content("{\"expectedContentVersion\":1,\"title\":\"Still writable\"}"))
                    .andExpect(status().isOk());
        } finally { docker.unpauseContainerCmd(REDIS.getContainerId()).exec(); }
        assertThat(listings.find(id).title()).isEqualTo("Still writable");
    }
}
