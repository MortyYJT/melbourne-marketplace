package com.melbournemarketplace.listing;

import static org.assertj.core.api.Assertions.*;

import com.github.benmanes.caffeine.cache.Caffeine;

import org.redisson.client.codec.StringCodec;

import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Supplementary placement/rebuild comparisons, outside the A-E traffic matrix. */
class T3Comparisons {
    static void negativePlacement(T3CacheExperimentIT.Node[] nodes, Path out) throws Exception {
        var csv =
                new StringBuilder(
                        "placement,pattern,reads,db_selects,redis_commands,retained_redis_keys,elapsed_ms\n");
        for (String mode : List.of("L1", "L2"))
            for (String pattern : List.of("repeat", "random")) {
                for (var n : nodes) n.redis.getKeys().flushdb();
                var a =
                        Caffeine.newBuilder()
                                .maximumSize(1000)
                                .expireAfterWrite(Duration.ofMillis(250))
                                .<UUID, Boolean>build();
                var b =
                        Caffeine.newBuilder()
                                .maximumSize(1000)
                                .expireAfterWrite(Duration.ofMillis(250))
                                .<UUID, Boolean>build();
                long selects = 0, commands = 0, started = System.nanoTime();
                UUID same = UUID.randomUUID();
                for (int i = 0; i < 200; i++) {
                    var id = pattern.equals("repeat") ? same : UUID.randomUUID();
                    var node = nodes[i % 2];
                    var local = i % 2 == 0 ? a : b;
                    boolean hit;
                    if (mode.equals("L1")) hit = local.getIfPresent(id) != null;
                    else {
                        hit =
                                node.redis
                                                .getBucket(
                                                        "t3:negative:" + id, StringCodec.INSTANCE)
                                                .get()
                                        != null;
                        commands++;
                    }
                    if (!hit) {
                        assertThat(node.context.getBean(ListingMapper.class).find(id)).isNull();
                        selects++;
                        if (mode.equals("L1")) local.put(id, true);
                        else {
                            node.redis
                                    .getBucket("t3:negative:" + id, StringCodec.INSTANCE)
                                    .set("absent", Duration.ofMillis(250));
                            commands++;
                        }
                    }
                }
                csv.append(
                        mode
                                + ","
                                + pattern
                                + ",200,"
                                + selects
                                + ","
                                + commands
                                + ","
                                + nodes[0].redis.getKeys().count()
                                + ","
                                + (System.nanoTime() - started) / 1e6
                                + "\n");
            }
        Files.writeString(out.resolve("negative-placement.csv"), csv);
    }

    static void hotRebuild(T3CacheExperimentIT.Node[] nodes, Path out) throws Exception {
        var csv =
                new StringBuilder(
                        "strategy,reads,db_selects,stale_reads,p50_ms,p99_ms,recovery_ms,synthetic_rebuild_delay_ms\n");
        var node = nodes[0];
        UUID id =
                node.jdbc.queryForObject(
                        "SELECT id FROM listings WHERE status='AVAILABLE' LIMIT 1", UUID.class);
        node.write(id);
        String latest =
                node.jdbc.queryForObject("SELECT title FROM listings WHERE id=?", String.class, id);
        for (String mode : List.of("mutex", "logical")) {
            for (var n : nodes) {
                n.local().invalidateAll();
                n.stats.reset();
                n.stats.rebuildDelayMs = 50;
            }
            node.redis.getKeys().flushdb();
            var times = new ConcurrentLinkedQueue<Long>();
            var values = new ConcurrentLinkedQueue<String>();
            var once = new AtomicBoolean[] {new AtomicBoolean(), new AtomicBoolean()};
            String key = "t3:logical:hot";
            node.redis.getBucket(key, StringCodec.INSTANCE).set("old", Duration.ofSeconds(5));
            long started = System.nanoTime();
            try (var background = Executors.newFixedThreadPool(2);
                    var readers = Executors.newFixedThreadPool(20)) {
                var ready = new CountDownLatch(20);
                var start = new CountDownLatch(1);
                var jobs = new ArrayList<Future<?>>();
                for (int i = 0; i < 20; i++) {
                    final int index = i % 2;
                    jobs.add(
                            readers.submit(
                                    () -> {
                                        ready.countDown();
                                        start.await();
                                        long begin = System.nanoTime();
                                        String value;
                                        if (mode.equals("mutex"))
                                            value = nodes[index].cache.get(id, null).title();
                                        else {
                                            value =
                                                    (String)
                                                            nodes[index]
                                                                    .redis
                                                                    .getBucket(
                                                                            key,
                                                                            StringCodec.INSTANCE)
                                                                    .get();
                                            if (once[index].compareAndSet(false, true))
                                                background.submit(
                                                        () -> {
                                                            var lock =
                                                                    nodes[index].redis.getLock(
                                                                            "t3:logical:rebuild");
                                                            lock.lock(3, TimeUnit.SECONDS);
                                                            try {
                                                                if ("old"
                                                                        .equals(
                                                                                nodes[index]
                                                                                        .redis
                                                                                        .getBucket(
                                                                                                key,
                                                                                                StringCodec
                                                                                                        .INSTANCE)
                                                                                        .get())) {
                                                                    String fresh =
                                                                            nodes[index]
                                                                                    .context
                                                                                    .getBean(
                                                                                            ListingMapper
                                                                                                    .class)
                                                                                    .find(id)
                                                                                    .title();
                                                                    Thread.sleep(50);
                                                                    nodes[index]
                                                                            .redis
                                                                            .getBucket(
                                                                                    key,
                                                                                    StringCodec
                                                                                            .INSTANCE)
                                                                            .set(
                                                                                    fresh,
                                                                                    Duration
                                                                                            .ofSeconds(
                                                                                                    5));
                                                                }
                                                            } catch (InterruptedException e) {
                                                                Thread.currentThread().interrupt();
                                                            } finally {
                                                                if (lock.isHeldByCurrentThread())
                                                                    lock.unlock();
                                                            }
                                                        });
                                        }
                                        values.add(value);
                                        times.add(System.nanoTime() - begin);
                                        return null;
                                    }));
                }
                assertThat(ready.await(3, TimeUnit.SECONDS)).isTrue();
                started = System.nanoTime();
                start.countDown();
                for (var job : jobs) job.get(3, TimeUnit.SECONDS);
                if (mode.equals("logical"))
                    org.awaitility.Awaitility.await()
                            .atMost(Duration.ofSeconds(3))
                            .until(
                                    () ->
                                            latest.equals(
                                                    node.redis
                                                            .getBucket(key, StringCodec.INSTANCE)
                                                            .get()));
            }
            long recovery = System.nanoTime() - started;
            long selects = Arrays.stream(nodes).mapToLong(n -> n.stats.selects.get()).sum();
            long[] latency = times.stream().mapToLong(Long::longValue).sorted().toArray();
            csv.append(
                    String.format(
                            Locale.ROOT,
                            "%s,20,%d,%d,%.3f,%.3f,%.3f,50%n",
                            mode,
                            selects,
                            values.stream().filter(v -> !latest.equals(v)).count(),
                            latency[9] / 1e6,
                            latency[19] / 1e6,
                            recovery / 1e6));
            for (var n : nodes) n.stats.rebuildDelayMs = 0;
        }
        Files.writeString(out.resolve("hot-rebuild.csv"), csv);
    }
}
