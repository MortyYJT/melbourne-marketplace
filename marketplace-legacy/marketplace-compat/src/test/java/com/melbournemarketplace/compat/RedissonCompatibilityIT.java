package com.melbournemarketplace.compat;

import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers(disabledWithoutDocker = true)
class RedissonCompatibilityIT {
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7.4").withExposedPorts(6379);

    @Test
    void independentClientsExcludeEachOtherAndCanAcquireAfterRelease() throws Exception {
        Config config = new Config();
        config.useSingleServer().setAddress("redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379));
        RedissonClient first = Redisson.create(config);
        RedissonClient second = Redisson.create(config);
        try {
            var firstLock = first.getLock("compat-lock");
            var secondLock = second.getLock("compat-lock");
            assertThat(firstLock.tryLock(1, 10, TimeUnit.SECONDS)).isTrue();
            try {
                assertThat(secondLock.tryLock(200, 10_000, TimeUnit.MILLISECONDS)).isFalse();
            } finally {
                firstLock.unlock();
            }
            assertThat(secondLock.tryLock(1, 10, TimeUnit.SECONDS)).isTrue();
            secondLock.unlock();
            System.out.println("COMPAT PASS: Redisson lock excludes another client and transfers after release on Redis 7.4");
        } finally {
            first.shutdown();
            second.shutdown();
        }
    }
}
