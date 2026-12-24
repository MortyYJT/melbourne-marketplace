package com.melbournemarketplace.listing;

import com.melbournemarketplace.common.Ids;
import java.net.ServerSocket;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class ListingCacheUnavailableTests {
    static final int UNUSED_PORT;
    static {
        try (var socket = new ServerSocket(0)) { UNUSED_PORT = socket.getLocalPort(); }
        catch (java.io.IOException exception) { throw new ExceptionInInitializerError(exception); }
    }
    @DynamicPropertySource
    static void dependencies(DynamicPropertyRegistry properties) {
        var postgres = ListingInfrastructureTest.POSTGRES;
        properties.add("spring.datasource.url", postgres::getJdbcUrl);
        properties.add("spring.datasource.username", postgres::getUsername);
        properties.add("spring.datasource.password", postgres::getPassword);
        properties.add("marketplace.redis.address", () -> "redis://127.0.0.1:" + UNUSED_PORT);
    }
    @Autowired ListingMapper listings;
    @Autowired ListingService service;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Test
    void applicationStartsAndDetailRemainsReadableWhenRedisIsAbsent() {
        var id = Ids.newId();
        listings.insert(id, Ids.newId(), new ListingInput("Desk", "Used", "furniture", ListingInput.Condition.GOOD,
                100L, List.of("demo/a.jpg"), "Carlton"));
        jdbc.update("UPDATE listings SET status='AVAILABLE',tradability_version=1 WHERE id=?", id);
        assertThat(service.get(id, null).title()).isEqualTo("Desk");
    }
}
