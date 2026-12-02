package com.melbournemarketplace.poc;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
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
                String first = begin(client, key);
                long started = System.currentTimeMillis();
                assertEquals(1L, fill(client, key, first, 1, started));
                script(client, "invalidate.lua", key, "2", UUID.randomUUID().toString());
                assertEquals(0L, fill(client, key, first, 1, started), "pre-invalidation reader must lose");
                String second = begin(client, key);
                assertEquals(0L, fill(client, key, second, 1, started), "version floor must reject stale data");
                assertEquals(1L, fill(client, key, second, 2, started));
                assertEquals(0L, fill(client, key, second, 1, started), "older fill cannot replace v2");
                client.getKeys().delete(key); // Models LRU eviction or Redis restart.
                assertEquals(0L, fill(client, key, second, 2, started), "missing fence must reject fill");
                String third = begin(client, key);
                assertNotEquals(second, third);
                assertEquals(0L, fill(client, key, second, 2, started), "re-created key must not cause ABA");
                assertEquals(0L, fill(client, key, third, 2, started - 3000), "expired load must not fill");
                assertEquals(1L, fill(client, key, third, 2, System.currentTimeMillis()));
                String server = redis.execInContainer("redis-server", "--version").getStdout().trim();
                System.out.println("POC PASS Redis " + server + ": invalidation, version floor, eviction, ABA, load deadline");
            } finally { client.shutdown(); }
        }
    }

    private String begin(RedissonClient client, String key) throws Exception {
        return client.getScript(StringCodec.INSTANCE).eval(RScript.Mode.READ_WRITE, read("begin.lua"),
                RScript.ReturnType.VALUE, List.of(key), UUID.randomUUID().toString());
    }
    private long fill(RedissonClient client, String key, String token, long version, long started) throws Exception {
        return script(client, "fill.lua", key, token, Long.toString(version), Long.toString(started + 2000),
                Long.toString(started + 5000), "snapshot-v" + version);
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
