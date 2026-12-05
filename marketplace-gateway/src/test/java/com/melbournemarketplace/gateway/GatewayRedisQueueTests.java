package com.melbournemarketplace.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import io.lettuce.core.ClientOptions;

import org.junit.jupiter.api.Test;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.testcontainers.containers.GenericContainer;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

class GatewayRedisQueueTests {
    @Test
    void pausedLimiterRejectsExcessCommandsAndAllAdmissionsFailOpen() {
        try (var redis = new GenericContainer<>("redis:7.4").withExposedPorts(6379)) {
            redis.start();
            var factory =
                    new GatewayGovernance()
                            .limiterConnectionFactory(
                                    "redis://" + redis.getHost() + ":" + redis.getMappedPort(6379),
                                    "");
            factory.afterPropertiesSet();
            factory.start();
            try {
                var bucket = new GatewayTokenBucket(new ReactiveStringRedisTemplate(factory));
                var limits = List.of(new GatewayTokenBucket.Limit(1, 1));
                assertThat(bucket.take(List.of("warmup"), limits).block()).isZero();
                redis.getDockerClient().pauseContainerCmd(redis.getContainerId()).exec();
                try {
                    var unavailable = new AtomicInteger();
                    var queueRejections = new AtomicInteger();
                    var results =
                            Flux.range(0, 2048)
                                    .flatMap(
                                            i ->
                                                    bucket.take(List.of("paused:" + i), limits)
                                                            .timeout(Duration.ofMillis(200))
                                                            .onErrorResume(
                                                                    error -> {
                                                                        unavailable
                                                                                .incrementAndGet();
                                                                        if (NestedExceptionUtils
                                                                                .getMostSpecificCause(
                                                                                        error)
                                                                                .getMessage()
                                                                                .contains(
                                                                                        "size exceeded"))
                                                                            queueRejections
                                                                                    .incrementAndGet();
                                                                        return Mono.just(0L);
                                                                    }),
                                            512)
                                    .collectList()
                                    .block(Duration.ofSeconds(30));
                    System.out.println(
                            "PAUSED REDIS: admissions=2048 failOpen="
                                    + unavailable.get()
                                    + " queueRejections="
                                    + queueRejections.get());
                    assertThat(results).hasSize(2048).containsOnly(0L);
                    assertThat(unavailable).hasValue(2048);
                    // Deadlines alone cancel subscribers; the driver must reject excess retained
                    // commands.
                    assertThat(queueRejections.get()).isPositive();
                } finally {
                    redis.getDockerClient().unpauseContainerCmd(redis.getContainerId()).exec();
                }
            } finally {
                factory.destroy();
            }
        }
    }

    @Test
    void bothProductionFactoriesBoundQueuesAndRejectDisconnectedCommands() {
        var limiter =
                new GatewayGovernance().limiterConnectionFactory("redis://localhost:6379", "");
        var denylist =
                new GatewaySecurityConfiguration()
                        .redisConnectionFactory("redis://localhost:6379", "");
        for (LettuceConnectionFactory factory : List.of(limiter, denylist)) {
            var options = factory.getClientConfiguration().getClientOptions().orElseThrow();
            assertThat(options.getRequestQueueSize()).isEqualTo(256);
            assertThat(options.getDisconnectedBehavior())
                    .isEqualTo(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS);
        }
    }
}
