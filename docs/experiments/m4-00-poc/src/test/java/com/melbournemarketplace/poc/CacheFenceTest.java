package com.melbournemarketplace.poc;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.redisson.Redisson;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.redisson.config.Config;
import org.testcontainers.containers.GenericContainer;

class CacheFenceTest {
    @Test
    void staleBackfillsCannotPassAnInvalidationOrAnEvictedFence() throws Exception {
        try (var redis = new GenericContainer<>("redis:7.4").withExposedPorts(6379)) {
            redis.start();
            var config = new Config();
            config.useSingleServer().setAddress("redis://" + redis.getHost() + ":" + redis.getMappedPort(6379));
            RedissonClient client = Redisson.create(config);
            try {
                String key = "listing:{poc}:detail";
                Begin first = begin(client, key);
                assertEquals(1L, fill(client, key, first, 1));
                script(client, "invalidate.lua", key, "2", UUID.randomUUID().toString(), "poc");
                assertEquals(0L, fill(client, key, first, 1), "pre-invalidation reader must lose");
                Begin second = begin(client, key);
                assertEquals(0L, fill(client, key, second, 1), "version floor must reject stale data");
                assertEquals(1L, fill(client, key, second, 2));
                assertEquals(0L, fill(client, key, second, 1), "older fill cannot replace v2");
                client.getKeys().delete(key); // Models LRU eviction or Redis restart.
                assertEquals(0L, fill(client, key, second, 2), "missing fence must reject fill");
                Begin third = begin(client, key);
                assertNotEquals(second.token(), third.token());
                assertEquals(0L, fill(client, key, second, 2), "re-created key must not cause ABA");
                // Age the Redis-side fixture; a far-future client expiry cannot extend its load budget.
                client.getMap(key, StringCodec.INSTANCE).put("begunAt", Long.toString(third.begunAt() - 3000));
                assertEquals(0L, fill(client, key, third, 2, Long.MAX_VALUE), "expired Redis load must not fill");
                Begin fourth = begin(client, key);
                assertEquals(0L, fill(client, key, third, 2), "a new begin cannot renew the previous load");
                assertEquals(1L, fill(client, key, fourth, 2, Long.MAX_VALUE));
                long expiry = Long.parseLong((String) client.getMap(key, StringCodec.INSTANCE).get("expiresAt"));
                long now = client.getScript(StringCodec.INSTANCE).eval(RScript.Mode.READ_ONLY,
                        "local t=redis.call('TIME'); return t[1]*1000+math.floor(t[2]/1000)",
                        RScript.ReturnType.INTEGER, List.of());
                assertTrue(expiry > now && expiry <= now + 5000, "Redis must clamp the requested expiry");
                String server = redis.execInContainer("redis-server", "--version").getStdout().trim();
                System.out.println("POC PASS Redis " + server + ": invalidation, version floor, eviction, ABA, Redis load deadline, expiry clamp");
            } finally { client.shutdown(); }
        }
    }

    @Test
    void equalVersionInvalidationStillNotifiesSubscriber() throws Exception {
        try (var redis = new GenericContainer<>("redis:7.4").withExposedPorts(6379)) {
            redis.start();
            var config = new Config();
            config.useSingleServer().setAddress("redis://" + redis.getHost() + ":" + redis.getMappedPort(6379));
            RedissonClient client = Redisson.create(config);
            try {
                var messages = new LinkedBlockingQueue<String>();
                client.getTopic("listing-detail-invalidated-v1", StringCodec.INSTANCE)
                        .addListener(String.class, (channel, message) -> messages.add(message));
                String key = "listing:{poc}:equal";
                Begin load = begin(client, key);
                assertEquals(1L, fill(client, key, load, 2));
                script(client, "invalidate.lua", key, "2", UUID.randomUUID().toString(), "poc-equal");
                String message = messages.poll(2, TimeUnit.SECONDS);
                assertNotNull(message, "an equal-version invalidation must publish");
                assertEquals(new ObjectMapper().readTree("{\"listingId\":\"poc-equal\",\"readVersion\":2}"),
                        new ObjectMapper().readTree(message));
                assertEquals(load.token(), client.getMap(key, StringCodec.INSTANCE).get("token"));
                assertEquals("snapshot-v2", client.getMap(key, StringCodec.INSTANCE).get("payload"));
                System.out.println("POC PASS Redis: equal-version invalidation publishes while preserving the current token and payload");
            } finally { client.shutdown(); }
        }
    }

    private record Begin(String token, long begunAt) {}
    private Begin begin(RedissonClient client, String key) throws Exception {
        List<?> result = client.getScript(StringCodec.INSTANCE).eval(RScript.Mode.READ_WRITE, read("begin.lua"),
                RScript.ReturnType.MULTI, List.of(key), UUID.randomUUID().toString());
        return new Begin((String) result.get(0), Long.parseLong((String) result.get(1)));
    }
    private long fill(RedissonClient client, String key, Begin load, long version) throws Exception {
        return fill(client, key, load, version, load.begunAt() + 5000);
    }
    private long fill(RedissonClient client, String key, Begin load, long version, long requestedExpiry) throws Exception {
        return script(client, "fill.lua", key, load.token(), Long.toString(version),
                Long.toString(requestedExpiry), "snapshot-v" + version);
    }
    private long script(RedissonClient client, String name, String key, String... arguments) throws Exception {
        return client.getScript(StringCodec.INSTANCE).eval(RScript.Mode.READ_WRITE, read(name),
                RScript.ReturnType.INTEGER, List.of(key), (Object[]) arguments);
    }
    private String read(String name) throws Exception {
        try (var stream = getClass().getResourceAsStream("/" + name)) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
