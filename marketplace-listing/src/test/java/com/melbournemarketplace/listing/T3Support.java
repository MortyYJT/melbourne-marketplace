package com.melbournemarketplace.listing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.*;
import org.apache.ibatis.session.*;
import org.redisson.api.*;
import org.redisson.client.RedisException;
import org.redisson.client.codec.StringCodec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.*;
import org.springframework.transaction.support.*;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Experiment variants only: A-D are deliberate ablations, E is the production cache. */
class T3Support {
    static class Trace {
        long db, gets, hits;
    }

    static class Stats {
        final ThreadLocal<Trace> trace = ThreadLocal.withInitial(Trace::new);
        final AtomicLong selects = new AtomicLong();
        final ConcurrentHashMap<Long, AtomicLong> selectSeconds = new ConcurrentHashMap<>();
        volatile int rebuildDelayMs;
        volatile UUID heldId;
        volatile CountDownLatch loaded = new CountDownLatch(0), release = new CountDownLatch(0);
        final AtomicBoolean holdOnce = new AtomicBoolean();

        void hold(UUID id) throws InterruptedException {
            if (id.equals(heldId) && holdOnce.compareAndSet(true, false)) {
                loaded.countDown();
                release.await();
            }
        }

        void reset() {
            selects.set(0);
            selectSeconds.clear();
            heldId = null;
            holdOnce.set(false);
        }
    }

    @Intercepts(
            @Signature(
                    type = Executor.class,
                    method = "query",
                    args = {
                        MappedStatement.class,
                        Object.class,
                        RowBounds.class,
                        ResultHandler.class
                    }))
    static class Reads implements Interceptor {
        final Stats stats;

        Reads(Stats stats) {
            this.stats = stats;
        }

        public Object intercept(Invocation call) throws Throwable {
            if (((MappedStatement) call.getArgs()[0])
                    .getId()
                    .equals(ListingMapper.class.getName() + ".find")) {
                stats.trace.get().db++;
                stats.selects.incrementAndGet();
                stats.selectSeconds
                        .computeIfAbsent(System.currentTimeMillis() / 1000, k -> new AtomicLong())
                        .incrementAndGet();
            }
            return call.proceed();
        }
    }

    static class Store extends ListingCacheStore {
        final Stats stats;

        Store(RedissonClient redis, ObjectMapper json, Stats stats) throws java.io.IOException {
            super(redis, json);
            this.stats = stats;
        }

        @Override
        Hit get(UUID id) {
            stats.trace.get().gets++;
            var hit = super.get(id);
            if (hit != null) stats.trace.get().hits++;
            return hit;
        }

        @Override
        long fill(Listing listing, LoadToken token)
                throws com.fasterxml.jackson.core.JsonProcessingException {
            try {
                stats.hold(listing.id());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            return super.fill(listing, token);
        }
    }

    static class Variant extends ListingDetailCache {
        final String group;
        final RedissonClient redis;
        final ObjectMapper json;
        final ListingMapper mapper;
        final Stats stats;
        final Cache<UUID, Listing> l1 =
                Caffeine.newBuilder()
                        .maximumSize(1000)
                        .expireAfterWrite(Duration.ofSeconds(1))
                        .build();
        final ConcurrentHashMap<UUID, CompletableFuture<Listing>> flights =
                new ConcurrentHashMap<>();
        final RTopic bus;
        final int listener;
        volatile boolean dropSignals;

        Variant(
                String group,
                RedissonClient redis,
                ObjectMapper json,
                ListingMapper mapper,
                Store store,
                Stats stats) {
            super(redis, json, mapper, store);
            this.group = group;
            this.redis = redis;
            this.json = json;
            this.mapper = mapper;
            this.stats = stats;
            bus = redis.getTopic("t3-unversioned-invalidation", StringCodec.INSTANCE);
            listener =
                    bus.addListener(
                            String.class,
                            (channel, id) -> {
                                if (!dropSignals) l1.invalidate(UUID.fromString(id));
                            });
        }

        String key(UUID id) {
            return "t3:unversioned:" + id;
        }

        Listing l2(UUID id) {
            stats.trace.get().gets++;
            var value = redis.<String>getBucket(key(id), StringCodec.INSTANCE).get();
            if (value == null) return null;
            try {
                var result = json.readValue(value, Listing.class);
                stats.trace.get().hits++;
                return result;
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public Listing get(UUID id, UUID caller) {
            if (group.equals("A")) return load(id, false);
            if (!group.equals("B")) {
                var hit = l1.getIfPresent(id);
                if (hit != null) return hit;
            }
            if (!group.equals("D")) return read(id);
            var pending = new CompletableFuture<Listing>();
            var existing = flights.putIfAbsent(id, pending);
            if (existing != null) return existing.join();
            try {
                var result = read(id);
                pending.complete(result);
                return result;
            } catch (RuntimeException e) {
                pending.completeExceptionally(e);
                throw e;
            } finally {
                flights.remove(id, pending);
            }
        }

        Listing read(UUID id) {
            Listing hit;
            try {
                hit = l2(id);
            } catch (RedisException e) {
                return mapper.find(id);
            }
            if (hit == null && group.equals("D")) {
                var lock = redis.getLock("t3:rebuild:" + id);
                try {
                    if (!lock.tryLock(100, 3000, TimeUnit.MILLISECONDS)) {
                        hit = l2(id);
                        return hit != null ? hit : mapper.find(id);
                    }
                    try {
                        hit = l2(id);
                        if (hit == null) hit = load(id, true);
                    } finally {
                        if (lock.isHeldByCurrentThread()) lock.unlock();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return mapper.find(id);
                } catch (RedisException e) {
                    return mapper.find(id);
                }
            } else if (hit == null) hit = load(id, true);
            if (hit != null && !group.equals("B")) l1.put(id, hit);
            return hit;
        }

        Listing load(UUID id, boolean fill) {
            var listing = mapper.find(id);
            try {
                stats.hold(id);
                if (stats.rebuildDelayMs > 0) Thread.sleep(stats.rebuildDelayMs);
                if (fill && listing != null)
                    redis.getBucket(key(id), StringCodec.INSTANCE)
                            .set(json.writeValueAsString(listing), Duration.ofSeconds(5));
            } catch (RedisException e) {
                /* DB fallback. */
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            return listing;
        }

        @Override
        void evictAfterCommit(UUID id, long version) {
            if (group.equals("A")) return;
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        public void afterCommit() {
                            l1.invalidate(id);
                            try {
                                redis.getKeys().delete(key(id));
                                bus.publish(id.toString());
                            } catch (RedisException e) {
                            }
                        }
                    });
        }

        @Override
        public void close() {
            bus.removeListener(listener);
            l1.invalidateAll();
            super.close();
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Config {
        @Bean
        Stats t3Stats() {
            return new Stats();
        }

        @Bean
        Reads t3Reads(Stats stats) {
            return new Reads(stats);
        }

        @Bean
        @Primary
        Store t3Store(RedissonClient redis, ObjectMapper json, Stats stats)
                throws java.io.IOException {
            return new Store(redis, json, stats);
        }

        @Bean
        @Primary
        @ConditionalOnProperty(name = "t3.variant", havingValue = "true")
        ListingDetailCache t3Variant(
                @Value("${t3.group}") String group,
                RedissonClient redis,
                ObjectMapper json,
                ListingMapper mapper,
                Store store,
                Stats stats) {
            return new Variant(group, redis, json, mapper, store, stats);
        }
    }
}
