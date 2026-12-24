package com.melbournemarketplace.listing;

import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class ListingRedisConfiguration {
    @Bean(destroyMethod = "shutdown")
    RedissonClient redisson(@Value("${marketplace.redis.address}") String address,
                            @Value("${marketplace.redis.password:}") String password) {
        // A cache outage must not prevent the database-backed service from starting.
        var config = new Config().setLazyInitialization(true);
        var server = config.useSingleServer().setAddress(address).setConnectTimeout(300).setTimeout(300)
                .setSubscriptionTimeout(300).setConnectionMinimumIdleSize(2).setRetryAttempts(0);
        if (!password.isEmpty()) server.setPassword(password);
        return Redisson.create(config);
    }
}
