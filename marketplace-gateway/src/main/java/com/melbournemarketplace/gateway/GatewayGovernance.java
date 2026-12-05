package com.melbournemarketplace.gateway;

import com.alibaba.csp.sentinel.SphU;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import com.alibaba.csp.sentinel.slots.block.RuleConstant;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRule;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRuleManager;
import com.melbournemarketplace.common.ErrorCode;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SocketOptions;
import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.context.annotation.*;
import org.springframework.core.Ordered;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.*;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.web.server.ServerWebExchange;

import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "marketplace.governance.enabled", havingValue = "true")
class GatewayGovernance {
    @Bean
    LettuceConnectionFactory limiterConnectionFactory(
            @Value("${marketplace.governance.redis-address:redis://localhost:6380}") String address,
            @Value("${marketplace.governance.redis-password:}") String password) {
        var uri = RedisURI.create(address);
        var server = new RedisStandaloneConfiguration(uri.getHost(), uri.getPort());
        if (!password.isEmpty()) server.setPassword(password);
        // Subscriber deadlines do not drain a hung connection's pending commands.
        var options =
                ClientOptions.builder()
                        .requestQueueSize(256)
                        .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                        .socketOptions(
                                SocketOptions.builder()
                                        .connectTimeout(Duration.ofMillis(100))
                                        .build())
                        .build();
        return new LettuceConnectionFactory(
                server,
                LettuceClientConfiguration.builder()
                        .commandTimeout(Duration.ofMillis(150))
                        .clientOptions(options)
                        .build());
    }

    @Bean
    ReactiveStringRedisTemplate limiterRedis(
            @Qualifier("limiterConnectionFactory") LettuceConnectionFactory factory) {
        return new ReactiveStringRedisTemplate(factory);
    }

    @Bean
    GatewayTokenBucket tokenBucket(@Qualifier("limiterRedis") ReactiveStringRedisTemplate redis) {
        return new GatewayTokenBucket(redis);
    }

    @Bean
    GlobalFilter admission(
            GatewayTokenBucket bucket,
            GatewayProblems problems,
            MeterRegistry meters,
            @Value("${marketplace.governance.trust-proxy:false}") boolean trustProxy) {
        FlowRuleManager.loadRules(
                List.of(rule("auth", 20), rule("reads", 200), rule("writes", 50), rule("upload", 30)));
        return new Admission(bucket, problems, meters, trustProxy);
    }

    private FlowRule rule(String tier, double count) {
        return new FlowRule("gateway." + tier)
                .setGrade(RuleConstant.FLOW_GRADE_QPS)
                .setCount(count);
    }

    static class Admission implements GlobalFilter, Ordered {
        // After a limiter failure, admit without Redis for 1 s instead of paying the deadline on
        // every request while it is hung (T5). Then exactly one request (the CAS winner) probes;
        // the rest keep skipping until the probe succeeds or re-arms the window.
        static final long SKIP_NANOS = Duration.ofSeconds(1).toNanos();
        static final Duration DEADLINE = Duration.ofMillis(200);
        final GatewayTokenBucket bucket;
        final GatewayProblems problems;
        final MeterRegistry meters;
        final boolean trustProxy;
        final AtomicLong skipUntil = new AtomicLong();
        java.util.function.LongSupplier nanos = System::nanoTime;   // tests replace it with a manual clock
        volatile boolean degraded;

        Admission(
                GatewayTokenBucket bucket,
                GatewayProblems problems,
                MeterRegistry meters,
                boolean trustProxy) {
            this.bucket = bucket;
            this.problems = problems;
            this.meters = meters;
            this.trustProxy = trustProxy;
        }

        public int getOrder() {
            return -2;
        }

        public Mono<Void> filter(
                ServerWebExchange exchange,
                org.springframework.cloud.gateway.filter.GatewayFilterChain chain) {
            String path = normalise(exchange.getRequest().getPath());
            if (!path.startsWith("/api/v1/")) return chain.filter(exchange);
            String tier =
                    path.startsWith("/api/v1/auth/")
                            ? "auth"
                            : path.equals("/api/v1/photos")
                                    ? "upload"
                                    : exchange.getRequest().getMethod() == HttpMethod.GET
                                            ? "reads"
                                            : "writes";
            return Mono.defer(
                    () -> {
                        // Uploads draw on the global cap only after their per-user bucket admitted them (see proceed):
                        // one user hammering the endpoint must not use up the cap for everyone else.
                        if (!tier.equals("upload")) {
                            try (var entry = SphU.entry("gateway." + tier)) {
                            } catch (BlockException exception) {
                                return reject(exchange, tier, 1);
                            }
                        }
                        String ip = clientIp(exchange, trustProxy);
                        return exchange.getPrincipal()
                                .map(principal -> "user:" + principal.getName())
                                .defaultIfEmpty("ip:" + ip)
                                .flatMap(identity -> admit(exchange, chain, tier, ip, identity));
                    });
        }

        private Mono<Void> admit(
                ServerWebExchange exchange,
                org.springframework.cloud.gateway.filter.GatewayFilterChain chain,
                String tier,
                String ip,
                String identity) {
            var keys = new ArrayList<>(List.of("gov:v1:ip:" + ip, "gov:v1:identity:" + identity));
            var identityLimit =
                    identity.startsWith("user:")
                            ? new GatewayTokenBucket.Limit(30, 60)
                            : new GatewayTokenBucket.Limit(15, 30);
            var limits =
                    new ArrayList<>(List.of(new GatewayTokenBucket.Limit(60, 120), identityLimit));
            if (tier.equals("auth")) {
                String path = normalise(exchange.getRequest().getPath());
                String segment = path.substring(path.lastIndexOf('/') + 1);
                String operation =
                        switch (segment) {
                            case "register", "login", "refresh" -> segment;
                            default -> "other";
                        };
                var limit =
                        switch (operation) {
                            case "register" -> new GatewayTokenBucket.Limit(.1, 3);
                            case "login" -> new GatewayTokenBucket.Limit(.2, 5);
                            default -> new GatewayTokenBucket.Limit(1, 5);
                        };
                keys.add("gov:v1:auth:" + operation + ":" + identity);
                limits.add(limit);
            }
            if (tier.equals("upload")) {
                // A listing takes up to 6 photos, one request each: allow about two listings'
                // worth in a burst, then 30 uploads a minute.
                keys.add("gov:v1:upload:" + identity);
                limits.add(new GatewayTokenBucket.Limit(.5, 12));
            }
            if (degraded) {
                long until = skipUntil.get(), now = nanos.getAsLong();
                if (now - until < 0 || !skipUntil.compareAndSet(until, now + DEADLINE.toNanos())) {
                    meters.counter("marketplace.limiter.unavailable", "tier", tier).increment();
                    return proceed(exchange, chain, tier);
                }
            }
            return bucket.take(keys, limits)
                    .timeout(DEADLINE)
                    .doOnSuccess(wait -> degraded = false)
                    .onErrorResume(
                            error -> {
                                skipUntil.set(nanos.getAsLong() + SKIP_NANOS);
                                degraded = true;
                                meters.counter("marketplace.limiter.unavailable", "tier", tier)
                                        .increment();
                                return Mono.just(0L);
                            })
                    .flatMap(
                            wait ->
                                    wait > 0
                                            ? reject(exchange, tier, wait)
                                            : proceed(exchange, chain, tier));
        }

        private Mono<Void> proceed(
                ServerWebExchange exchange,
                org.springframework.cloud.gateway.filter.GatewayFilterChain chain,
                String tier) {
            if (tier.equals("upload")) {
                try (var entry = SphU.entry("gateway.upload")) {
                } catch (BlockException exception) {
                    return reject(exchange, tier, 1);
                }
            }
            return chain.filter(exchange);
        }

        Mono<Void> reject(ServerWebExchange exchange, String tier, long wait) {
            meters.counter("marketplace.limiter.rejected", "tier", tier).increment();
            exchange.getResponse().getHeaders().set("Retry-After", Long.toString(wait));
            return problems.write(
                    exchange,
                    ErrorCode.RATE_LIMITED,
                    "Request rate exceeded; retry after the indicated delay.");
        }
    }

    /**
     * The path as route matching sees it: each segment percent-decoded and without ;path parameters, empty segments
     * (a trailing or doubled slash) dropped. "/api/v1/photos/", "/api/v1/photos;x=1" and "/api/v1/photo%73" reach
     * the same route, so they must fall into the same limiter tier; likewise "/api/v1/auth/%6cogin".
     */
    static String normalise(org.springframework.http.server.PathContainer path) {
        var clean = new StringBuilder();
        for (var element : path.elements()) {
            if (element instanceof org.springframework.http.server.PathContainer.PathSegment segment && !segment.valueToMatch().isEmpty()) {
                clean.append('/').append(segment.valueToMatch());
            }
        }
        return clean.toString();
    }

    static String clientIp(ServerWebExchange exchange, boolean trustProxy) {
        String forwarded = exchange.getRequest().getHeaders().getFirst("X-Forwarded-For");
        return trustProxy && forwarded != null
                ? forwarded.trim()
                : exchange.getRequest().getRemoteAddress().getAddress().getHostAddress();
    }
}
