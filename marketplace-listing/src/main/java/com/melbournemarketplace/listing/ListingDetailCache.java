package com.melbournemarketplace.listing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.UUID;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.redisson.client.codec.StringCodec;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
class ListingDetailCache {
    private static final Duration TTL = Duration.ofSeconds(5);
    private final RedissonClient redis;
    private final ObjectMapper json;
    ListingDetailCache(RedissonClient redis, ObjectMapper json) { this.redis = redis; this.json = json; }

    Listing get(UUID id) {
        try {
            String value = bucket(id).get();
            return value == null ? null : json.readValue(value, Listing.class);
        } catch (RedisException | JsonProcessingException exception) { return null; }
    }
    void put(Listing listing) {
        try { bucket(listing.id()).set(json.writeValueAsString(listing), TTL); }
        catch (RedisException | JsonProcessingException exception) { /* The database result remains usable. */ }
    }
    void evictAfterCommit(UUID id) {
        // Deleting before commit would let a reader refill the old database snapshot.
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() {
                try { bucket(id).delete(); }
                catch (RedisException exception) { /* Failed eviction is bounded by the short TTL. */ }
            }
        });
    }
    private RBucket<String> bucket(UUID id) {
        return redis.getBucket("listing:public-detail:v1:" + id, StringCodec.INSTANCE);
    }
}
