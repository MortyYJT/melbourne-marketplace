package com.melbournemarketplace.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import com.alibaba.csp.sentinel.slots.block.flow.FlowRule;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRuleManager;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.testcontainers.containers.GenericContainer;

import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

class GatewayGovernanceTests {
    final GatewayProblems problems = new GatewayProblems(new ObjectMapper());

    MockServerWebExchange request(String ip) {
        return MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/v1/auth/register")
                        .remoteAddress(new InetSocketAddress(ip, 12345)));
    }

    @Test
    void authBurstReturnsProblemAndRetryAfterAndIdentitiesAreIsolated() {
        try (var redis = new GenericContainer<>("redis:7.4").withExposedPorts(6379)) {
            redis.start();
            var configuration = new GatewayGovernance();
            var factory =
                    configuration.limiterConnectionFactory(
                            "redis://" + redis.getHost() + ":" + redis.getMappedPort(6379), "");
            factory.afterPropertiesSet();
            factory.start();
            var meters = new SimpleMeterRegistry();
            try {
                var bucket = new GatewayTokenBucket(new ReactiveStringRedisTemplate(factory));
                var admission = admission(configuration, bucket, problems, meters, false);
                var forwarded = new AtomicInteger();
                for (int i = 0; i < 3; i++)
                    admission
                            .filter(
                                    request("192.0.2.1"),
                                    exchange -> {
                                        forwarded.incrementAndGet();
                                        return Mono.empty();
                                    })
                            .block();
                var rejected = request("192.0.2.1");
                admission
                        .filter(
                                rejected,
                                exchange -> Mono.error(new AssertionError("must not proxy")))
                        .block();
                assertThat(rejected.getResponse().getStatusCode().value()).isEqualTo(429);
                assertThat(
                                Long.parseLong(
                                        rejected.getResponse()
                                                .getHeaders()
                                                .getFirst("Retry-After")))
                        .isBetween(7L, 10L);   // about 10 s; a slow machine may have refilled a little meanwhile
                assertThat(rejected.getResponse().getHeaders().getContentType().toString())
                        .isEqualTo("application/problem+json");
                assertThat(rejected.getResponse().getBodyAsString().block())
                        .contains("RATE_LIMITED");
                admission
                        .filter(
                                request("192.0.2.2"),
                                exchange -> {
                                    forwarded.incrementAndGet();
                                    return Mono.empty();
                                })
                        .block();
                for (int i = 0; i < 2; i++) {
                    var authenticated =
                            request("192.0.2.1")
                                    .mutate()
                                    .principal(Mono.just(() -> UUID.randomUUID().toString()))
                                    .build();
                    admission
                            .filter(
                                    authenticated,
                                    exchange -> {
                                        forwarded.incrementAndGet();
                                        return Mono.empty();
                                    })
                            .block();
                }
                assertThat(forwarded).hasValue(6);
                assertThat(meters.get("marketplace.limiter.rejected").counter().count())
                        .isEqualTo(1);
            } finally {
                meters.close();
                factory.destroy();
            }
        }
    }

    @Test
    void photoUploadsHaveTheirOwnPerUserBucketThatOtherWritesDoNotShare() {
        try (var redis = new GenericContainer<>("redis:7.4").withExposedPorts(6379)) {
            redis.start();
            var configuration = new GatewayGovernance();
            var factory = configuration.limiterConnectionFactory(
                    "redis://" + redis.getHost() + ":" + redis.getMappedPort(6379), "");
            factory.afterPropertiesSet();
            factory.start();
            var meters = new SimpleMeterRegistry();
            try {
                var bucket = new GatewayTokenBucket(new ReactiveStringRedisTemplate(factory));
                var admission = configuration.admission(bucket, problems, meters, false);
                var user = UUID.randomUUID().toString();
                java.util.function.Function<String, org.springframework.web.server.ServerWebExchange> post = path ->
                        MockServerWebExchange.from(MockServerHttpRequest.post(path)
                                        .remoteAddress(new InetSocketAddress("192.0.2.9", 12345)))
                                .mutate().principal(Mono.just(() -> user)).build();
                var forwarded = new AtomicInteger();
                for (int i = 0; i < 12; i++) {
                    admission.filter(post.apply("/api/v1/photos"), exchange -> {
                        forwarded.incrementAndGet();
                        return Mono.empty();
                    }).block();
                }
                assertThat(forwarded).hasValue(12);
                var rejected = post.apply("/api/v1/photos");
                admission.filter(rejected, exchange -> Mono.error(new AssertionError("must not proxy"))).block();
                assertThat(rejected.getResponse().getStatusCode().value()).isEqualTo(429);
                assertThat(Long.parseLong(rejected.getResponse().getHeaders().getFirst("Retry-After"))).isBetween(1L, 2L);
                assertThat(meters.get("marketplace.limiter.rejected").tag("tier", "upload").counter().count()).isEqualTo(1);
                // Listing edits by the same user still pass: the upload bucket is only for uploads.
                admission.filter(post.apply("/api/v1/listings"), exchange -> {
                    forwarded.incrementAndGet();
                    return Mono.empty();
                }).block();
                assertThat(forwarded).hasValue(13);
            } finally {
                meters.close();
                factory.destroy();
            }
        }
    }

    @Test
    void uploadPathVariantsShareTheUploadBucketAndAFloodingUserDoesNotUseUpTheGlobalCap() {
        try (var redis = new GenericContainer<>("redis:7.4").withExposedPorts(6379)) {
            redis.start();
            var configuration = new GatewayGovernance();
            var factory = configuration.limiterConnectionFactory(
                    "redis://" + redis.getHost() + ":" + redis.getMappedPort(6379), "");
            factory.afterPropertiesSet();
            factory.start();
            var meters = new SimpleMeterRegistry();
            try {
                var bucket = new GatewayTokenBucket(new ReactiveStringRedisTemplate(factory));
                var admission = configuration.admission(bucket, problems, meters, false);
                java.util.function.BiFunction<String, String, org.springframework.web.server.ServerWebExchange> post = (path, user) ->
                        MockServerWebExchange.from(MockServerHttpRequest.method(org.springframework.http.HttpMethod.POST, java.net.URI.create(path))
                                        .remoteAddress(new InetSocketAddress("192.0.2.10", 12345)))
                                .mutate().principal(Mono.just(() -> user)).build();
                var flooder = UUID.randomUUID().toString();
                var forwarded = new AtomicInteger();
                // The bucket holds 12; every spelling of the path draws from it, so the 13th is rejected whichever it is.
                String[] spellings = {"/api/v1/photos", "/api/v1/photos/", "/api/v1/photos;x=1", "/api/v1/photos/;y", "/api/v1/photo%73", "/api/v1//photos"};
                for (int i = 0; i < 12; i++) {
                    admission.filter(post.apply(spellings[i % spellings.length], flooder), exchange -> {
                        forwarded.incrementAndGet();
                        return Mono.empty();
                    }).block();
                }
                assertThat(forwarded).hasValue(12);
                for (String spelling : spellings) {
                    var rejected = post.apply(spelling, flooder);
                    admission.filter(rejected, exchange -> Mono.error(new AssertionError("must not proxy " + spelling))).block();
                    assertThat(rejected.getResponse().getStatusCode().value()).as(spelling).isEqualTo(429);
                }
                // Dozens of rejected requests later, another user's upload still gets through: the flood never reached the
                // global upload cap (30 per second, shared with the test above), which only counts requests their own bucket let in.
                for (int i = 0; i < 40; i++) {
                    admission.filter(post.apply("/api/v1/photos", flooder), exchange -> Mono.empty()).block();
                }
                var other = post.apply("/api/v1/photos", UUID.randomUUID().toString());
                admission.filter(other, exchange -> {
                    forwarded.incrementAndGet();
                    return Mono.empty();
                }).block();
                assertThat(forwarded).hasValue(13);
            } finally {
                meters.close();
                factory.destroy();
            }
        }
    }

    @Test
    void percentEncodedAuthPathsAreLimitedAsLoginNotAsAnotherRoute() {
        try (var redis = new GenericContainer<>("redis:7.4").withExposedPorts(6379)) {
            redis.start();
            var configuration = new GatewayGovernance();
            var factory = configuration.limiterConnectionFactory(
                    "redis://" + redis.getHost() + ":" + redis.getMappedPort(6379), "");
            factory.afterPropertiesSet();
            factory.start();
            var meters = new SimpleMeterRegistry();
            try {
                var admission = configuration.admission(new GatewayTokenBucket(new ReactiveStringRedisTemplate(factory)), problems, meters, false);
                java.util.function.Function<String, org.springframework.web.server.ServerWebExchange> login = path ->
                        MockServerWebExchange.from(MockServerHttpRequest.method(org.springframework.http.HttpMethod.POST, java.net.URI.create(path))
                                .remoteAddress(new InetSocketAddress("192.0.2.20", 12345)));
                // Login allows 5 then refills 0.2/s: the sixth is refused with a wait of about 5 s. Under the wrong tier
                // ("other" auth operations refill 1/s) the wait would be 1 s.
                for (int i = 0; i < 5; i++) admission.filter(login.apply("/api/v1/auth/%6cogin"), exchange -> Mono.empty()).block();
                var rejected = login.apply("/api/v1/auth/login");
                admission.filter(rejected, exchange -> Mono.error(new AssertionError("must not proxy"))).block();
                assertThat(rejected.getResponse().getStatusCode().value()).isEqualTo(429);
                assertThat(Long.parseLong(rejected.getResponse().getHeaders().getFirst("Retry-After"))).isBetween(4L, 5L);
            } finally {
                meters.close();
                factory.destroy();
            }
        }
    }

    @Test
    void redisUnavailableFailsOpenForAuthAndCountsUnavailableSeparately() {
        var configuration = new GatewayGovernance();
        // Port 1 refuses connections; use the production connection/command/deadline settings.
        var factory = configuration.limiterConnectionFactory("redis://127.0.0.1:1", "");
        factory.afterPropertiesSet();
        factory.start();
        var meters = new SimpleMeterRegistry();
        try {
            var admission =
                    admission(configuration, 
                            new GatewayTokenBucket(new ReactiveStringRedisTemplate(factory)),
                            problems,
                            meters,
                            false);
            var forwarded = new AtomicInteger();
            admission
                    .filter(
                            request("192.0.2.3"),
                            exchange -> {
                                forwarded.incrementAndGet();
                                return Mono.empty();
                            })
                    .block(Duration.ofSeconds(1));
            assertThat(forwarded).hasValue(1);
            assertThat(meters.get("marketplace.limiter.unavailable").counter().count())
                    .isEqualTo(1);
            assertThat(meters.find("marketplace.limiter.rejected").counter()).isNull();
        } finally {
            meters.close();
            factory.destroy();
        }
    }

    List<FlowRule> savedRules;

    @BeforeEach
    void saveSentinelRules() {
        savedRules = List.copyOf(FlowRuleManager.getRules());
    }

    @AfterEach
    void restoreSentinelRules() {
        FlowRuleManager.loadRules(savedRules);
    }

    /**
     * These tests are about the Redis limiter, not Sentinel's per-second tier limits. Without this a
     * burst of requests inside one wall-clock second (the tests no longer sleep between steps) would
     * be rejected by Sentinel before the limiter is reached.
     */
    static org.springframework.cloud.gateway.filter.GlobalFilter admission(
            GatewayGovernance configuration,
            GatewayTokenBucket bucket,
            GatewayProblems problems,
            io.micrometer.core.instrument.MeterRegistry meters,
            boolean trustProxy) {
        var admission = configuration.admission(bucket, problems, meters, trustProxy);
        FlowRuleManager.loadRules(List.of());
        return admission;
    }

    /** The skip window runs on a manual clock, so no test depends on how fast the machine is. */
    static final class ManualClock implements java.util.function.LongSupplier {
        private final java.util.concurrent.atomic.AtomicLong nanos = new java.util.concurrent.atomic.AtomicLong(1_000_000_000L);

        public long getAsLong() { return nanos.get(); }

        void advance(Duration by) { nanos.addAndGet(by.toNanos()); }
    }

    static ManualClock manual(org.springframework.cloud.gateway.filter.GlobalFilter admission) {
        var clock = new ManualClock();
        ((GatewayGovernance.Admission) admission).nanos = clock;
        return clock;
    }

    @Test
    void hungLimiterIsSkippedBrieflyAfterAFailure() throws Exception {
        // T5: a hung limiter Redis added the 200 ms deadline to every gateway call.
        var calls = new AtomicInteger();
        var hung =
                new GatewayTokenBucket(null) {
                    @Override
                    Mono<Long> take(java.util.List<String> keys, java.util.List<Limit> limits) {
                        calls.incrementAndGet();
                        return Mono.never();
                    }
                };
        var meters = new SimpleMeterRegistry();
        var admission = admission(new GatewayGovernance(), hung, problems, meters, false);
        var clock = manual(admission);
        var forwarded = new AtomicInteger();
        org.springframework.cloud.gateway.filter.GatewayFilterChain chain =
                exchange -> {
                    forwarded.incrementAndGet();
                    return Mono.empty();
                };
        admission.filter(request("192.0.2.4"), chain).block(Duration.ofSeconds(10));
        // Inside the skip window the limiter is not called at all, so the request cannot wait on it.
        admission.filter(request("192.0.2.4"), chain).block(Duration.ofSeconds(10));
        assertThat(calls).hasValue(1);
        clock.advance(Duration.ofMillis(1100));
        admission.filter(request("192.0.2.4"), chain).block(Duration.ofSeconds(10));
        assertThat(calls).hasValue(2);
        assertThat(forwarded).hasValue(3);
        assertThat(meters.get("marketplace.limiter.unavailable").counter().count()).isEqualTo(3);
    }

    @Test
    void onlyOneRequestReprobesAHungLimiterWhenTheSkipWindowEnds() throws Exception {
        // Review: at window expiry every concurrent request re-probed and paid the 200 ms deadline.
        var calls = new AtomicInteger();
        var hung = new java.util.concurrent.atomic.AtomicBoolean(true);
        var bucket =
                new GatewayTokenBucket(null) {
                    @Override
                    Mono<Long> take(java.util.List<String> keys, java.util.List<Limit> limits) {
                        calls.incrementAndGet();
                        return hung.get() ? Mono.never() : Mono.just(0L);
                    }
                };
        var meters = new SimpleMeterRegistry();
        var admission = admission(new GatewayGovernance(), bucket, problems, meters, false);
        var clock = manual(admission);
        org.springframework.cloud.gateway.filter.GatewayFilterChain chain = exchange -> Mono.empty();
        admission.filter(request("192.0.2.5"), chain).block(Duration.ofSeconds(10));
        clock.advance(Duration.ofMillis(1100));
        reactor.core.publisher.Flux.range(0, 10)
                .flatMap(i -> admission.filter(request("192.0.2.5"), chain))
                .blockLast(Duration.ofSeconds(10));
        assertThat(calls).hasValue(2);
        hung.set(false);
        clock.advance(Duration.ofMillis(1100));
        admission.filter(request("192.0.2.5"), chain).block(Duration.ofSeconds(10));
        assertThat(calls).hasValue(3);
        reactor.core.publisher.Flux.range(0, 10)
                .flatMap(i -> admission.filter(request("192.0.2.5"), chain))
                .blockLast(Duration.ofSeconds(10));
        assertThat(calls).hasValue(13);
    }

    @Test
    void cancelledProbeDoesNotBlockLaterProbes() throws Exception {
        // A probe whose caller disconnects never completes; its CAS slot must still expire.
        var calls = new AtomicInteger();
        var bucket =
                new GatewayTokenBucket(null) {
                    @Override
                    Mono<Long> take(java.util.List<String> keys, java.util.List<Limit> limits) {
                        calls.incrementAndGet();
                        return Mono.never();
                    }
                };
        var admission =
                admission(new GatewayGovernance(), bucket, problems, new SimpleMeterRegistry(), false);
        var clock = manual(admission);
        org.springframework.cloud.gateway.filter.GatewayFilterChain chain = exchange -> Mono.empty();
        admission.filter(request("192.0.2.6"), chain).block(Duration.ofSeconds(10));
        clock.advance(Duration.ofMillis(1100));
        var probe = admission.filter(request("192.0.2.6"), chain).subscribe();
        for (long give = System.nanoTime() + Duration.ofSeconds(10).toNanos();
                calls.get() < 2 && System.nanoTime() < give; )
            Thread.sleep(10);   // the probe has reached the limiter
        probe.dispose();
        assertThat(calls).hasValue(2);
        admission.filter(request("192.0.2.6"), chain).block(Duration.ofSeconds(10));
        assertThat(calls).hasValue(2);
        clock.advance(Duration.ofMillis(250));
        admission.filter(request("192.0.2.6"), chain).subscribe().dispose();
        assertThat(calls).hasValue(3);
    }

    @Test
    void forwardedIpIsUsedOnlyOnTrustedProxyDeployment() {
        var exchange =
                MockServerWebExchange.from(
                        MockServerHttpRequest.get("/api/v1/listings")
                                .remoteAddress(new InetSocketAddress("192.0.2.20", 1234))
                                .header("X-Forwarded-For", "198.51.100.8"));
        assertThat(GatewayGovernance.clientIp(exchange, false)).isEqualTo("192.0.2.20");
        assertThat(GatewayGovernance.clientIp(exchange, true)).isEqualTo("198.51.100.8");
    }

    @Test
    void upstreamTransportFailureMapsTo503RatherThan500() {
        var exchange = request("192.0.2.30");
        new GatewayBudgets()
                .apiBudget(problems)
                .filter(
                        exchange,
                        ignored -> Mono.error(new java.net.ConnectException("connection refused")))
                .block();
        assertThat(exchange.getResponse().getStatusCode().value()).isEqualTo(503);
        assertThat(exchange.getResponse().getBodyAsString().block())
                .contains("UPSTREAM_UNAVAILABLE");
    }
}
