package com.melbournemarketplace.listing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import jakarta.annotation.PreDestroy;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.TimeUnit;
import org.redisson.api.RLock;
import org.redisson.api.RTopic;
import org.redisson.api.RedissonClient;
import org.redisson.api.listener.StatusListener;
import org.redisson.client.RedisException;
import org.redisson.client.codec.StringCodec;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
class ListingDetailCache implements AutoCloseable {
    static final String CHANNEL = "listing-detail-invalidated-v1";
    private record Result(Listing listing, long deadline) {}
    private record Slot(CompletableFuture<Result> value, long deadline) {}
    private record Invalidation(UUID listingId, long readVersion) {}
    private final Cache<UUID, Slot> local = Caffeine.newBuilder().maximumSize(1000)
            .expireAfter(new Expiry<UUID, Slot>() {
                public long expireAfterCreate(UUID id, Slot slot, long now) { return Math.max(0, slot.deadline() - now); }
                public long expireAfterUpdate(UUID id, Slot slot, long now, long remaining) { return expireAfterCreate(id, slot, now); }
                public long expireAfterRead(UUID id, Slot slot, long now, long remaining) { return remaining; }
            }).build();
    private final RedissonClient redis;
    private final ObjectMapper json;
    private final ListingMapper listings;
    private final ListingCacheStore store;
    private final AtomicBoolean subscribing = new AtomicBoolean();
    private volatile long nextSubscriptionAttempt;
    private volatile boolean subscribed, listenersInstalled, closed;
    private volatile RTopic topic;
    private volatile Integer statusListener, messageListener;

    ListingDetailCache(RedissonClient redis, ObjectMapper json, ListingMapper listings, ListingCacheStore store) {
        this.redis = redis; this.json = json; this.listings = listings; this.store = store;
    }

    // Suspend any caller transaction: the DB statement snapshot must start after Redis begin.
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Listing get(UUID id, UUID caller) {
        var pending = new Slot(new CompletableFuture<>(), System.nanoTime() + TimeUnit.SECONDS.toNanos(2));
        var existing = local.asMap().putIfAbsent(id, pending);
        if (existing != null) {
            Result shared;
            try { shared = existing.value().join(); }
            catch (CompletionException exception) {
                if (exception.getCause() instanceof RuntimeException cause) throw cause;
                throw exception;
            }
            // Owners never reuse another request's cached/shared snapshot; authenticated callers skip negative entries.
            if (shared.listing() == null ? caller != null : shared.listing().sellerId().equals(caller)) return listings.find(id);
            return shared.listing();
        }
        try {
            var result = load(id, caller);
            long deadline = Math.min(result.deadline(), System.nanoTime() + TimeUnit.SECONDS.toNanos(1));
            if (listenersInstalled && subscribed && !closed && deadline > System.nanoTime()) {
                // Invalidation/eviction removes the placeholder, so an old completion cannot resurrect it.
                local.asMap().replace(id, pending, new Slot(CompletableFuture.completedFuture(result), deadline));
            } else local.asMap().remove(id, pending);
            pending.value().complete(result);
            return result.listing();
        } catch (RuntimeException | Error exception) {
            // Release followers even if the database load fails.
            local.asMap().remove(id, pending);
            pending.value().completeExceptionally(exception);
            throw exception;
        }
    }

    private Result load(UUID id, UUID caller) {
        ListingCacheStore.Hit cached;
        try { cached = store.get(id); subscribe(); }
        catch (RedisException exception) { return uncached(id); }
        if (cached != null && available(cached.listing())) return hit(id, caller, cached);
        RLock lock = redis.getLock("listing:rebuild:{" + id + "}");
        try {
            if (!lock.tryLock(100, 3000, TimeUnit.MILLISECONDS)) {
                try {
                    cached = store.get(id);
                    if (cached != null && available(cached.listing())) return hit(id, caller, cached);
                } catch (RedisException exception) { /* A loser still never begins or fills. */ }
                return uncached(id);
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return uncached(id);
        } catch (RedisException exception) { return uncached(id); }
        try {
            ListingCacheStore.LoadToken token;
            try {
                cached = store.get(id);
                if (cached != null && available(cached.listing())) return hit(id, caller, cached);
                token = store.begin(id);
            } catch (RedisException exception) { return uncached(id); }
            var listing = listings.find(id);
            if (listing == null) return new Result(null, caller == null ? System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(250) : 0);
            if (available(listing) && !listing.sellerId().equals(caller)) {
                try { return new Result(listing, store.fill(listing, token)); }
                catch (RedisException | JsonProcessingException exception) { /* The DB response remains usable. */ }
            }
            return new Result(listing, 0);
        } finally {
            try { if (lock.isHeldByCurrentThread()) lock.unlock(); }
            // This best-effort lock also has a fixed lease. Its key can be evicted (allkeys-lru) or
            // expire between the check and unlock(); a lost lock must never fail the read.
            catch (RedisException | IllegalMonitorStateException exception) { /* Correctness comes from the fence. */ }
        }
    }
    private Result hit(UUID id, UUID caller, ListingCacheStore.Hit cached) {
        return cached.listing().sellerId().equals(caller) ? uncached(id) : new Result(cached.listing(), cached.deadline());
    }
    private Result uncached(UUID id) { return new Result(listings.find(id), 0); }
    private boolean available(Listing listing) { return !listing.archived() && listing.status() == ListingStatus.AVAILABLE; }

    private void subscribe() {
        if (!subscribing.compareAndSet(false, true)) return;
        long now = System.nanoTime();
        if (closed || listenersInstalled || now < nextSubscriptionAttempt) {
            subscribing.set(false);
            return;
        }
        nextSubscriptionAttempt = now + TimeUnit.SECONDS.toNanos(5);
        // The preceding store read initialized the lazy client; registration never waits on the read thread.
        topic = redis.getTopic(CHANNEL, StringCodec.INSTANCE);
        statusListener = null;
        messageListener = null;
        topic.addListenerAsync(new StatusListener() {
            @Override public void onSubscribe(String channel) { local.invalidateAll(); subscribed = true; }
            @Override public void onUnsubscribe(String channel) { subscribed = false; local.invalidateAll(); }
        }).thenCompose(id -> {
            statusListener = id;
            return topic.addListenerAsync(String.class, (channel, message) -> {
                try { local.invalidate(json.readValue(message, Invalidation.class).listingId()); }
                catch (JsonProcessingException exception) { /* Malformed signals still have the TTL fallback. */ }
            });
        }).whenComplete((id, error) -> {
            if (error == null) messageListener = id;
            if (error != null || closed) {
                removeListeners();
                subscribed = false;
            } else {
                // An existing shared topic may not emit another onSubscribe for this listener.
                local.invalidateAll();
                subscribed = true;
                listenersInstalled = true;
            }
            subscribing.set(false);
        });
    }
    void evictAfterCommit(UUID id, long version) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() {
                local.invalidate(id);
                try { store.invalidate(id, version); }
                catch (RedisException exception) { /* Original payload deadlines bound a lost invalidation. */ }
            }
        });
    }
    @Override @PreDestroy
    public void close() {
        closed = true;
        subscribed = false;
        local.invalidateAll();
        removeListeners();
    }
    private void removeListeners() {
        if (topic != null) {
            if (statusListener != null) topic.removeListenerAsync(statusListener);
            if (messageListener != null) topic.removeListenerAsync(messageListener);
        }
    }
}
