package com.melbournemarketplace.listing;

import com.melbournemarketplace.common.BusinessException;
import com.melbournemarketplace.common.ErrorCode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import org.junit.jupiter.params.provider.ValueSource;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.Ids;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class ListingPublicationTests extends ListingInfrastructureTest {
    record Reply(int status, String body, long delayMillis) {}
    record Sent(String key, String token, String correlation, String body) {}
    static final LinkedBlockingQueue<Reply> REPLIES = new LinkedBlockingQueue<>();
    static final List<Sent> SENT = new CopyOnWriteArrayList<>();
    static final ExecutorService EXECUTOR = Executors.newCachedThreadPool();
    static final HttpServer TRADE;
    static {
        try {
            TRADE = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            TRADE.setExecutor(EXECUTOR);
            TRADE.createContext("/internal/v1/tradable-listings/", exchange -> {
                var headers = exchange.getRequestHeaders();
                SENT.add(new Sent(headers.getFirst("Idempotency-Key"), headers.getFirst("X-Internal-Token"),
                        headers.getFirst("X-Correlation-Id"), new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
                var reply = REPLIES.poll();
                if (reply == null) reply = new Reply(500, "{}", 0);
                if (reply.status() == 0) { exchange.close(); return; }
                try {
                    Thread.sleep(reply.delayMillis());
                    byte[] body = reply.body().getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(reply.status(), body.length);
                    exchange.getResponseBody().write(body);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                } catch (IOException ignored) {
                    // A timed-out caller closes the socket before the delayed reply is written.
                } finally { exchange.close(); }
            });
            TRADE.start();
        } catch (IOException exception) { throw new ExceptionInInitializerError(exception); }
    }

    @DynamicPropertySource
    static void trade(DynamicPropertyRegistry properties) {
        properties.add("marketplace.services.trade-url", () -> "http://127.0.0.1:" + TRADE.getAddress().getPort());
        properties.add("marketplace.internal-token", () -> "publication-test-only");
    }
    @AfterAll static void stopTrade() { TRADE.stop(0); EXECUTOR.shutdownNow(); }
    @BeforeEach void resetReplies() { REPLIES.clear(); SENT.clear(); }
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ListingMapper listings;
    @Autowired ObjectMapper json;
    @Autowired PublicationClaims claims;

    UUID draft(UUID owner) {
        UUID id = Ids.newId();
        listings.insert(id, owner, new ListingInput("Desk", "Used desk", "furniture", ListingInput.Condition.GOOD,
                100L, List.of("demo/desk.jpg"), "Carlton"));
        return id;
    }
    String snapshot(UUID id, UUID seller, String status, long version) {
        return "{\"listingId\":\"" + id + "\",\"sellerId\":\"" + seller + "\",\"status\":\"" + status
                + "\",\"activeTradeId\":null,\"version\":" + version + ",\"updatedAt\":\"2026-12-02T00:00:00Z\"}";
    }
    ResultActions command(UUID id, UUID owner, UUID key, String operation, long version) throws Exception {
        return mvc.perform(post("/api/v1/listings/" + id + "/" + operation)
                .with(jwt().jwt(token -> token.subject(owner.toString()))).header("Idempotency-Key", key)
                .header("X-Correlation-Id", "publication-test-correlation")
                .contentType(MediaType.APPLICATION_JSON).content("{\"expectedContentVersion\":" + version + "}"));
    }
    String state(UUID owner, UUID key) {
        return jdbc.queryForObject("SELECT status FROM idempotency_keys WHERE user_id=? AND request_key=?", String.class, owner, key);
    }

    @Test
    void publishUnpublishReplayAndPrivateHeadersFollowTheContract() throws Exception {
        UUID owner = Ids.newId();
        UUID id = UUID.fromString("01950000-0000-7000-8000-000000000001");
        listings.insert(id, owner, new ListingInput("Desk", "Used desk", "furniture", ListingInput.Condition.GOOD,
                100L, List.of("demo/a.jpg"), "Carlton"));
        var metadataUpdatedAt = listings.find(id).updatedAt();
        UUID key = UUID.fromString("01950000-0000-7000-8000-000000000002");
        REPLIES.add(new Reply(200, snapshot(id, owner, "ELIGIBLE", 1), 0));
        command(id, owner, key, "publish", 1).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ELIGIBLE")).andExpect(jsonPath("$.version").value(1))
                .andExpect(header().string("Cache-Control", "no-store"));
        assertThat(SENT.getFirst().key()).isEqualTo("c151fdbd-6d2c-565e-bf61-6dbc0f1754da");
        assertThat(SENT.getFirst().token()).isEqualTo("publication-test-only");
        assertThat(SENT.getFirst().correlation()).isEqualTo("publication-test-correlation");
        assertThat(json.readTree(SENT.getFirst().body()).path("expectedVersion").asLong()).isZero();
        assertThat(listings.find(id).status()).isEqualTo(ListingStatus.AVAILABLE);
        REPLIES.add(new Reply(200, snapshot(id, owner, "INELIGIBLE", 2), 0));
        command(id, owner, UUID.randomUUID(), "unpublish", 1).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("INELIGIBLE"));
        assertThat(listings.find(id).status()).isEqualTo(ListingStatus.OFFLINE);
        assertThat(listings.find(id).contentVersion()).isEqualTo(1);
        assertThat(listings.find(id).updatedAt()).isEqualTo(metadataUpdatedAt);
        command(id, owner, key, "publish", 1).andExpect(status().isOk()).andExpect(jsonPath("$.version").value(1));
        assertThat(SENT).hasSize(2);
        command(id, owner, key, "publish", 2).andExpect(status().isUnprocessableEntity());
    }

    @ParameterizedTest
    @CsvSource({"409,VERSION_CONFLICT,409,VERSION_CONFLICT", "409,LISTING_LOCKED,409,LISTING_LOCKED",
            "409,LISTING_SOLD,409,LISTING_SOLD", "404,NOT_FOUND,409,STATE_CONFLICT",
            "401,UNAUTHENTICATED,500,INTERNAL_ERROR", "403,FORBIDDEN,500,INTERNAL_ERROR",
            "422,IDEMPOTENCY_KEY_REUSED,500,INTERNAL_ERROR", "400,VALIDATION_FAILED,500,INTERNAL_ERROR",
            "409,REQUEST_IN_PROGRESS,500,INTERNAL_ERROR", "429,RATE_LIMITED,500,INTERNAL_ERROR",
            "500,INTERNAL_ERROR,503,UPSTREAM_UNAVAILABLE", "503,UPSTREAM_UNAVAILABLE,503,UPSTREAM_UNAVAILABLE"})
    void tradeResponsesMapToFinalOrUncertainPublicResults(int upstream, String code, int expected, String publicCode) throws Exception {
        UUID owner = Ids.newId(), id = draft(owner), key = UUID.randomUUID();
        REPLIES.add(new Reply(upstream, "{\"code\":\"" + code + "\",\"currentState\":"
                + snapshot(id, owner, "SOLD", 3) + "}", 0));
        command(id, owner, key, "publish", 1).andExpect(status().is(expected)).andExpect(jsonPath("$.code").value(publicCode))
                .andExpect(jsonPath("$.currentState").doesNotExist());
        assertThat(state(owner, key)).isEqualTo(upstream >= 500 ? "UNCERTAIN" : "COMPLETED");
        if (upstream == 409 && !code.equals("REQUEST_IN_PROGRESS")) {
            assertThat(listings.find(id).status()).isEqualTo(ListingStatus.SOLD);
            assertThat(listings.find(id).tradabilityVersion()).isEqualTo(3);
        }
        if (upstream < 500) {
            command(id, owner, key, "publish", 1).andExpect(status().is(expected)).andExpect(jsonPath("$.code").value(publicCode));
            assertThat(SENT).hasSize(1);
        } else {
            REPLIES.add(new Reply(200, snapshot(id, owner, "ELIGIBLE", 1), 0));
            command(id, owner, key, "publish", 1).andExpect(status().isOk());
            assertThat(SENT.get(1).body()).isEqualTo(SENT.getFirst().body());
        }
    }

    @Test
    void timeoutFreezesCommandAndBlocksCompetingWritesUntilSameKeyRetry() throws Exception {
        UUID owner = Ids.newId(), id = draft(owner), key = UUID.randomUUID();
        REPLIES.add(new Reply(200, snapshot(id, owner, "ELIGIBLE", 1), 2500));
        command(id, owner, key, "publish", 1).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("uncertain")));
        assertThat(state(owner, key)).isEqualTo("UNCERTAIN");
        jdbc.update("UPDATE idempotency_keys SET created_at=clock_timestamp()-interval '25 hours' WHERE request_key=?", key);
        for (String operation : List.of("publish", "unpublish")) {
            command(id, owner, UUID.randomUUID(), operation, 1).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("REQUEST_IN_PROGRESS"));
        }
        mvc.perform(patch("/api/v1/listings/" + id).with(jwt().jwt(token -> token.subject(owner.toString())))
                .contentType(MediaType.APPLICATION_JSON).content("{\"expectedContentVersion\":1,\"title\":\"Blocked\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("REQUEST_IN_PROGRESS"));
        mvc.perform(delete("/api/v1/listings/" + id).param("expectedContentVersion", "1")
                .with(jwt().jwt(token -> token.subject(owner.toString())))).andExpect(status().isConflict());
        // A newer event/projection cannot resolve the row or change the frozen expectedVersion.
        jdbc.update("UPDATE listings SET status='SOLD',tradability_version=5 WHERE id=?", id);
        REPLIES.add(new Reply(200, snapshot(id, owner, "ELIGIBLE", 1), 0));
        command(id, owner, key, "publish", 1).andExpect(status().isOk()).andExpect(jsonPath("$.version").value(1));
        assertThat(SENT).hasSize(2);
        assertThat(SENT.get(1).key()).isEqualTo(SENT.get(0).key());
        assertThat(SENT.get(1).body()).isEqualTo(SENT.get(0).body());
        assertThat(state(owner, key)).isEqualTo("COMPLETED");
        assertThat(listings.find(id).status()).isEqualTo(ListingStatus.SOLD);
        assertThat(listings.find(id).tradabilityVersion()).isEqualTo(5);
    }

    @Test
    void draftUnpublishOwnershipAndVersionChecksDoNotCallTrade() throws Exception {
        UUID owner = Ids.newId(), id = draft(owner);
        command(id, owner, UUID.randomUUID(), "unpublish", 1).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("STATE_CONFLICT"));
        command(id, owner, UUID.randomUUID(), "publish", 2).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("VERSION_CONFLICT"));
        command(id, Ids.newId(), UUID.randomUUID(), "publish", 1).andExpect(status().isNotFound());
        jdbc.update("UPDATE listings SET status='AVAILABLE',tradability_version=1 WHERE id=?", id);
        command(id, Ids.newId(), UUID.randomUUID(), "publish", 1).andExpect(status().isForbidden());
        jdbc.update("UPDATE listings SET archived=true WHERE id=?", id);
        command(id, owner, UUID.randomUUID(), "publish", 1).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("STATE_CONFLICT"));
        assertThat(SENT).isEmpty();
    }

    @Test
    void expiredLeaseIsReclaimedAndOldExecutionCannotWriteOrReleaseTheNewClaim() throws Exception {
        UUID owner = Ids.newId(), id = draft(owner), key = UUID.randomUUID();
        var first = claims.claim(id, owner, key, true, 1);
        command(id, owner, key, "publish", 1).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REQUEST_IN_PROGRESS"));
        jdbc.update("UPDATE idempotency_keys SET created_at=clock_timestamp()-interval '25 hours',lease_until=clock_timestamp()-interval '1 second' WHERE request_key=?", key);
        command(id, owner, UUID.randomUUID(), "publish", 1).andExpect(status().isConflict());
        var second = claims.claim(id, owner, key, true, 1);
        assertThat(second.commandId()).isEqualTo(first.commandId());
        assertThat(second.commandPayload()).isEqualTo(first.commandPayload());
        var reply = new TradeClient.Reply(json.readValue(snapshot(id, owner, "ELIGIBLE", 1), TradeApi.Snapshot.class), null);
        assertThat(claims.finish(first, reply).status()).isEqualTo(503);
        assertThat(state(owner, key)).isEqualTo("IN_PROGRESS");
        assertThat(listings.find(id).status()).isEqualTo(ListingStatus.DRAFT);
        assertThat(claims.finish(second, reply).status()).isEqualTo(200);
        assertThat(claims.finish(first, new TradeClient.Reply(null, ErrorCode.UPSTREAM_UNAVAILABLE)).status()).isEqualTo(503);
        assertThat(state(owner, key)).isEqualTo("COMPLETED");
        command(id, owner, key, "publish", 1).andExpect(status().isOk());
        assertThat(SENT).isEmpty();
    }

    @Test
    void concurrentAuthorityIntentsHaveOneClaimAndReusedCrossListingKeysGet422() throws Exception {
        UUID owner = Ids.newId(), id = draft(owner);
        for (boolean sameListing : new boolean[]{true, false}) {
            UUID firstId = sameListing ? id : draft(owner), secondId = sameListing ? id : draft(owner);
            UUID commonKey = UUID.randomUUID();
            var barrier = new CyclicBarrier(2);
            try (var executor = Executors.newFixedThreadPool(2)) {
                var calls = new ArrayList<Future<Integer>>();
                for (int i = 0; i < 2; i++) {
                    UUID target = i == 0 ? firstId : secondId;
                    UUID key = sameListing ? UUID.randomUUID() : commonKey;
                    calls.add(executor.submit(() -> {
                        barrier.await();
                        try { claims.claim(target, owner, key, true, 1); return 200; }
                        catch (BusinessException exception) { return exception.errorCode().status().value(); }
                    }));
                }
                assertThat(List.of(calls.get(0).get(), calls.get(1).get())).containsExactlyInAnyOrder(200, sameListing ? 409 : 422);
            }
        }
    }

    @Test
    void socketFailureIsUncertainAndFinalErrorReplayRefreshesCorrelation() throws Exception {
        UUID owner = Ids.newId(), id = draft(owner), key = UUID.randomUUID();
        REPLIES.add(new Reply(0, "", 0));
        command(id, owner, key, "publish", 1).andExpect(status().isServiceUnavailable());
        assertThat(state(owner, key)).isEqualTo("UNCERTAIN");
        REPLIES.add(new Reply(401, "", 0));
        command(id, owner, key, "publish", 1).andExpect(status().isInternalServerError());
        int count = SENT.size();
        mvc.perform(post("/api/v1/listings/" + id + "/publish").with(jwt().jwt(token -> token.subject(owner.toString())))
                .header("Idempotency-Key", key).header("X-Correlation-Id", "fresh-correlation")
                .contentType(MediaType.APPLICATION_JSON).content("{\"expectedContentVersion\":1}"))
                .andExpect(status().isInternalServerError()).andExpect(header().string("X-Correlation-Id", "fresh-correlation"))
                .andExpect(jsonPath("$.correlationId").value("fresh-correlation"));
        assertThat(SENT).hasSize(count);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "<html>upstream error</html>"})
    void unexpectedConflictBodiesStillCompleteAsInternalErrors(String body) throws Exception {
        UUID owner = Ids.newId(), id = draft(owner), key = UUID.randomUUID();
        REPLIES.add(new Reply(409, body, 0));
        command(id, owner, key, "publish", 1).andExpect(status().isInternalServerError());
        assertThat(state(owner, key)).isEqualTo("COMPLETED");
        command(id, owner, key, "publish", 1).andExpect(status().isInternalServerError());
        assertThat(SENT).hasSize(1);
    }
}
