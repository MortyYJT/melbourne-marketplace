package com.melbournemarketplace.listing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

@Component
class ListingCacheStore {
    record LoadToken(String token, long begunAt) {}
    record Hit(Listing listing, long deadline) {}
    private final RedissonClient redis;
    private final ObjectMapper json;
    private final String get, begin, fill, invalidate;

    ListingCacheStore(RedissonClient redis, ObjectMapper json) throws IOException {
        this.redis = redis; this.json = json;
        get = script("get"); begin = script("begin"); fill = script("fill"); invalidate = script("invalidate");
    }
    Hit get(UUID id) {
        long started = System.nanoTime();
        List<String> result = redis.getScript(StringCodec.INSTANCE).eval(RScript.Mode.READ_ONLY, get,
                RScript.ReturnType.MULTI, List.of(key(id)));
        if (result.isEmpty()) return null;
        try {
            return new Hit(json.readValue(result.get(0), Listing.class),
                    started + TimeUnit.MILLISECONDS.toNanos(Long.parseLong(result.get(1))));
        } catch (JsonProcessingException exception) { return null; }
    }
    LoadToken begin(UUID id) {
        List<String> result = redis.getScript(StringCodec.INSTANCE).eval(RScript.Mode.READ_WRITE, begin,
                RScript.ReturnType.MULTI, List.of(key(id)), UUID.randomUUID().toString());
        return new LoadToken(result.get(0), Long.parseLong(result.get(1)));
    }
    long fill(Listing listing, LoadToken token) throws JsonProcessingException {
        long started = System.nanoTime();
        long requestedExpiry = token.begunAt() + ThreadLocalRandom.current().nextLong(4000, 5001);
        long remaining = redis.getScript(StringCodec.INSTANCE).eval(RScript.Mode.READ_WRITE, fill,
                RScript.ReturnType.INTEGER, List.of(key(listing.id())), token.token(), Long.toString(listing.readVersion()),
                Long.toString(requestedExpiry), json.writeValueAsString(listing));
        return remaining == 0 ? 0 : started + TimeUnit.MILLISECONDS.toNanos(remaining);
    }
    void invalidate(UUID id, long version) {
        redis.getScript(StringCodec.INSTANCE).eval(RScript.Mode.READ_WRITE, invalidate,
                RScript.ReturnType.INTEGER, List.of(key(id)), Long.toString(version), UUID.randomUUID().toString(), id.toString());
    }
    static String key(UUID id) { return "listing:public-detail:v2:{" + id + "}"; }
    private String script(String name) throws IOException {
        return new ClassPathResource("cache/" + name + ".lua").getContentAsString(StandardCharsets.UTF_8);
    }
}
