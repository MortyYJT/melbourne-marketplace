package com.melbournemarketplace.gateway;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scripting.support.ResourceScriptSource;

import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;

class GatewayTokenBucket {
    record Limit(double rate, int capacity) {}

    private final ReactiveStringRedisTemplate redis;
    private final DefaultRedisScript<Long> script;

    GatewayTokenBucket(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
        this.script = new DefaultRedisScript<>();
        script.setScriptSource(
                new ResourceScriptSource(new ClassPathResource("governance/token-bucket.lua")));
        script.setResultType(Long.class);
    }

    Mono<Long> take(List<String> keys, List<Limit> limits) {
        var args = new ArrayList<String>();
        for (var limit : limits) {
            args.add(Double.toString(limit.rate()));
            args.add(Integer.toString(limit.capacity()));
        }
        return redis.execute(script, keys, args).single();
    }
}
