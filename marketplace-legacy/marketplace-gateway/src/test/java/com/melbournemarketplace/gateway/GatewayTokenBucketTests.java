package com.melbournemarketplace.gateway;

import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.testcontainers.containers.GenericContainer;

import java.util.List;

class GatewayTokenBucketTests {
    @Test
    void burstRefillIsolationAndAtomicRejection() throws Exception {
        try (var redis = new GenericContainer<>("redis:7.4").withExposedPorts(6379)) {
            redis.start();
            var factory = new LettuceConnectionFactory(redis.getHost(), redis.getMappedPort(6379));
            factory.afterPropertiesSet();
            factory.start();
            try {
                var bucket = new GatewayTokenBucket(new ReactiveStringRedisTemplate(factory));
                var limits = List.of(new GatewayTokenBucket.Limit(1, 2));
                assertThat(bucket.take(List.of("test:one"), limits).block()).isZero();
                assertThat(bucket.take(List.of("test:one"), limits).block()).isZero();
                assertThat(bucket.take(List.of("test:one"), limits).block()).isEqualTo(1L);
                assertThat(bucket.take(List.of("test:two"), limits).block()).isZero();
                Thread.sleep(1100);
                assertThat(bucket.take(List.of("test:one"), limits).block()).isZero();
                var mixed =
                        List.of(
                                new GatewayTokenBucket.Limit(.1, 1),
                                new GatewayTokenBucket.Limit(1, 1));
                assertThat(bucket.take(List.of("test:slow", "test:ready"), mixed).block()).isZero();
                assertThat(bucket.take(List.of("test:slow", "test:fresh"), mixed).block())
                        .isBetween(7L, 10L);   // about 10 s; a slow machine may have refilled a little meanwhile
                assertThat(
                                bucket.take(
                                                List.of("test:fresh"),
                                                List.of(new GatewayTokenBucket.Limit(1, 1)))
                                        .block())
                        .isZero();
            } finally {
                factory.destroy();
            }
        }
    }
}
