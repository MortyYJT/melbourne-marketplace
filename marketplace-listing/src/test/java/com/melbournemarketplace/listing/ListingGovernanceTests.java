package com.melbournemarketplace.listing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRuleManager;
import com.alibaba.csp.sentinel.slots.block.flow.param.ParamFlowRule;
import com.alibaba.csp.sentinel.slots.block.flow.param.ParamFlowRuleManager;
import com.melbournemarketplace.common.Ids;
import com.sun.net.httpserver.HttpServer;

import io.micrometer.core.instrument.MeterRegistry;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

@SpringBootTest(properties = "marketplace.governance.enabled=true")
@AutoConfigureMockMvc
class ListingGovernanceTests extends ListingInfrastructureTest {
    record Reply(
            int status, String body, long delay, CountDownLatch entered, CountDownLatch release) {}

    static final BlockingQueue<Reply> REPLIES = new LinkedBlockingQueue<>();
    static final List<String> PAYLOADS = new CopyOnWriteArrayList<>();
    static final AtomicInteger CALLS = new AtomicInteger();
    static final ExecutorService HTTP_THREADS = Executors.newCachedThreadPool();
    static final HttpServer TRADE;

    static {
        try {
            TRADE = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            TRADE.setExecutor(HTTP_THREADS);
            TRADE.createContext(
                    "/internal/v1/tradable-listings/",
                    exchange -> {
                        CALLS.incrementAndGet();
                        PAYLOADS.add(
                                new String(
                                        exchange.getRequestBody().readAllBytes(),
                                        StandardCharsets.UTF_8));
                        var reply = REPLIES.remove();
                        try {
                            if (reply.entered() != null) {
                                reply.entered().countDown();
                                reply.release().await(5, TimeUnit.SECONDS);
                            }
                            Thread.sleep(reply.delay());
                            byte[] body = reply.body().getBytes(StandardCharsets.UTF_8);
                            exchange.getResponseHeaders().set("Content-Type", "application/json");
                            exchange.sendResponseHeaders(reply.status(), body.length);
                            exchange.getResponseBody().write(body);
                        } catch (InterruptedException exception) {
                            Thread.currentThread().interrupt();
                        } catch (IOException ignored) {
                            /* The timeout test deliberately closes the response socket. */
                        } finally {
                            exchange.close();
                        }
                    });
            TRADE.start();
        } catch (IOException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    @DynamicPropertySource
    static void trade(DynamicPropertyRegistry properties) {
        properties.add(
                "marketplace.services.trade-url",
                () -> "http://127.0.0.1:" + TRADE.getAddress().getPort());
    }

    @AfterAll
    static void stop() {
        TRADE.stop(0);
        HTTP_THREADS.shutdownNow();
    }

    @Autowired MockMvc mvc;
    @Autowired ListingMapper listings;
    @Autowired JdbcTemplate jdbc;
    @Autowired MeterRegistry meters;

    @BeforeEach
    void reset() {
        REPLIES.clear();
        PAYLOADS.clear();
        CALLS.set(0);
        configure(8);
        new ListingHotKeys(true, 40, meters);
    }

    void configure(int concurrency) {
        DegradeRuleManager.loadRules(List.of());
        new TradeAuthorityGuard(true, concurrency, 2, meters);
    }

    /**
     * The breaker counts calls in fixed wall-clock windows (see TradeAuthorityGuard), so a test that
     * expects it to open must make all its failing calls inside one window. Starting at the beginning
     * of the next window when too little of this one is left makes that independent of machine speed.
     */
    static void withinOneBreakerWindow(long spanMs) throws InterruptedException {
        long remaining =
                TradeAuthorityGuard.BREAKER_WINDOW_MS
                        - System.currentTimeMillis() % TradeAuthorityGuard.BREAKER_WINDOW_MS;
        if (remaining < spanMs) Thread.sleep(remaining + 50);
    }

    UUID draft(UUID owner) {
        UUID id = Ids.newId();
        listings.insert(
                id,
                owner,
                new ListingInput(
                        "Desk",
                        "Used desk",
                        "furniture",
                        ListingInput.Condition.GOOD,
                        100L,
                        List.of("demo/desk.jpg"),
                        "Carlton"));
        return id;
    }

    Reply success(UUID id, UUID owner, long delay) {
        return new Reply(
                200,
                "{\"listingId\":\""
                        + id
                        + "\",\"sellerId\":\""
                        + owner
                        + "\",\"status\":\"ELIGIBLE\",\"activeTradeId\":null,\"version\":1,\"updatedAt\":\"2026-12-03T00:00:00Z\"}",
                delay,
                null,
                null);
    }

    /** A Trade reply that is held until released, so only the 1.5 s read timeout can end the call. */
    Reply hung(UUID id, UUID owner, CountDownLatch release) {
        var ok = success(id, owner, 0);
        return new Reply(200, ok.body(), 0, new CountDownLatch(1), release);
    }

    ResultActions publish(UUID id, UUID owner, UUID key) throws Exception {
        return mvc.perform(
                post("/api/v1/listings/" + id + "/publish")
                        .with(jwt().jwt(token -> token.subject(owner.toString())))
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedContentVersion\":1}"));
    }

    void assertUncertain(UUID key) {
        assertThat(
                        jdbc.queryForObject(
                                "SELECT status FROM idempotency_keys WHERE request_key=?",
                                String.class,
                                key))
                .isEqualTo("UNCERTAIN");
    }

    @Test
    void downTradeOpensBreakerAndRejectsWritesWhileReadsStillWork() throws Exception {
        withinOneBreakerWindow(1500);
        UUID owner = Ids.newId();
        for (int i = 0; i < 2; i++) {
            REPLIES.add(new Reply(503, "{}", 0, null, null));
            publish(draft(owner), owner, UUID.randomUUID())
                    .andExpect(status().isServiceUnavailable());
        }
        UUID key = UUID.randomUUID();
        publish(draft(owner), owner, key)
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("UPSTREAM_UNAVAILABLE"));
        assertThat(CALLS).hasValue(2);
        assertUncertain(key);
        UUID visible = draft(owner);
        jdbc.update(
                "UPDATE listings SET status='AVAILABLE',tradability_version=1 WHERE id=?", visible);
        mvc.perform(get("/api/v1/listings/" + visible)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/listings")).andExpect(status().isOk());
    }

    @Test
    void slowButSuccessfulTradeDoesNotOpenBreaker() throws Exception {
        // T5: a slow Trade (1.2 s then) inside the 1.5 s read timeout tripped the slow-call rule and
        // failed most publishes; successes must not count against the authority.
        UUID owner = Ids.newId();
        for (int i = 0; i < 3; i++) {
            UUID id = draft(owner);
            REPLIES.add(success(id, owner, 700));   // slow, but far enough inside the timeout to survive a busy machine
            publish(id, owner, UUID.randomUUID()).andExpect(status().isOk());
        }
        assertThat(CALLS).hasValue(3);
    }

    @Test
    void readTimeoutsOpenTheBreaker() throws Exception {
        withinOneBreakerWindow(4500);
        UUID owner = Ids.newId();
        var release = new CountDownLatch(1);
        try {
            for (int i = 0; i < 2; i++) {
                UUID id = draft(owner);
                REPLIES.add(hung(id, owner, release));
                publish(id, owner, UUID.randomUUID()).andExpect(status().isServiceUnavailable());
            }
            publish(draft(owner), owner, UUID.randomUUID())
                    .andExpect(status().isServiceUnavailable());
            assertThat(CALLS).hasValue(2);
        } finally {
            release.countDown();
        }
    }

    @Test
    void exactlyHalfFailedCallsOpenTheBreaker() throws Exception {
        withinOneBreakerWindow(1500);
        UUID owner = Ids.newId(), first = draft(owner), second = draft(owner), third = draft(owner);
        REPLIES.add(success(first, owner, 0));
        publish(first, owner, UUID.randomUUID()).andExpect(status().isOk());
        REPLIES.add(new Reply(503, "{}", 0, null, null));
        publish(second, owner, UUID.randomUUID()).andExpect(status().isServiceUnavailable());
        REPLIES.add(success(third, owner, 0));
        publish(third, owner, UUID.randomUUID()).andExpect(status().isServiceUnavailable());
        assertThat(CALLS).hasValue(2);
    }

    @Test
    void fastBusinessConflictsDoNotOpenTheBreaker() throws Exception {
        UUID owner = Ids.newId();
        for (int i = 0; i < 2; i++) {
            REPLIES.add(new Reply(409, "{\"code\":\"VERSION_CONFLICT\"}", 0, null, null));
            publish(draft(owner), owner, UUID.randomUUID()).andExpect(status().isConflict());
        }
        UUID id = draft(owner);
        REPLIES.add(success(id, owner, 0));
        publish(id, owner, UUID.randomUUID()).andExpect(status().isOk());
        assertThat(CALLS).hasValue(3);
    }

    @Test
    void readTimeoutKeepsFrozenCommandForSameKeyRetry() throws Exception {
        UUID owner = Ids.newId(), id = draft(owner), key = UUID.randomUUID();
        var release = new CountDownLatch(1);
        REPLIES.add(hung(id, owner, release));
        long started = System.nanoTime();
        try {
            publish(id, owner, key).andExpect(status().isServiceUnavailable());
            // The reply is still held, so the read timeout (not Trade) ended the call; it must not
            // fire early. There is no upper bound: a slow machine may take longer.
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
                    .isGreaterThanOrEqualTo(1400L);
            assertThat(release.getCount()).isEqualTo(1);
        } finally {
            release.countDown();
        }
        assertUncertain(key);
        REPLIES.add(success(id, owner, 0));
        publish(id, owner, key).andExpect(status().isOk());
        assertThat(PAYLOADS).hasSize(2);
        assertThat(PAYLOADS.getFirst()).isEqualTo(PAYLOADS.getLast());
    }

    @Test
    void bulkheadRejectsWithoutQueueOrNetworkCall() throws Exception {
        configure(1);
        UUID owner = Ids.newId(), id = draft(owner);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var reply = success(id, owner, 0);
        REPLIES.add(new Reply(200, reply.body(), 0, entered, release));
        try (var executor = Executors.newSingleThreadExecutor()) {
            var first =
                    executor.submit(
                            () ->
                                    publish(id, owner, UUID.randomUUID())
                                            .andReturn()
                                            .getResponse()
                                            .getStatus());
            try {
                assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
                UUID key = UUID.randomUUID();
                publish(draft(owner), owner, key).andExpect(status().isServiceUnavailable());
                assertUncertain(key);
                assertThat(CALLS).hasValue(1);
            } finally {
                release.countDown();
            }
            assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(200);
        }
    }

    @Test
    void detailHotKeyIsLocalPerListingAndHasRetryAfter() throws Exception {
        new ListingHotKeys(true, 1, meters);
        // One token per key per minute: the default one-second refill would let a stalled test
        // thread slip a second request through between the calls.
        ParamFlowRuleManager.loadRules(
                List.of(
                        new ParamFlowRule(ListingHotKeys.RESOURCE)
                                .setParamIdx(0)
                                .setCount(1)
                                .setDurationInSec(60)));
        UUID owner = Ids.newId(), first = draft(owner), second = draft(owner);
        jdbc.update(
                "UPDATE listings SET status='AVAILABLE',tradability_version=1 WHERE id IN (?,?)",
                first,
                second);
        mvc.perform(get("/api/v1/listings/" + first)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/listings/" + first))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "1"))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"));
        mvc.perform(get("/api/v1/listings/" + second)).andExpect(status().isOk());
    }
}
