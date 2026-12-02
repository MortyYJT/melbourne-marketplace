package com.melbournemarketplace.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

import reactor.core.publisher.Mono;
import reactor.netty.http.server.HttpServer;

import java.time.Duration;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "marketplace.search.enabled=true")
class SearchTimeoutTests {
    static final reactor.netty.DisposableServer BACKEND =
            HttpServer.create()
                    .port(0)
                    .handle(
                            (request, response) ->
                                    Mono.delay(Duration.ofSeconds(3))
                                            .then(response.sendString(Mono.just("{}")).then()))
                    .bindNow();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        r.add("marketplace.search.uri", () -> "http://localhost:" + BACKEND.port());
    }

    @AfterAll
    static void stop() {
        BACKEND.disposeNow();
    }

    @Autowired WebTestClient client;

    @Test
    void slowSearchIsBounded503() {
        long start = System.nanoTime();
        client.get()
                .uri("/api/v1/search/listings?q=chairs")
                .exchange()
                .expectStatus()
                .isEqualTo(503)
                .expectBody()
                .jsonPath("$.code")
                .isEqualTo("UPSTREAM_UNAVAILABLE");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(2900));
    }
}
