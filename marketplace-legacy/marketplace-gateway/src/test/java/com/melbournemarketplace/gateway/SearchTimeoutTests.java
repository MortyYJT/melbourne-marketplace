package com.melbournemarketplace.gateway;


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
                                    // Never answers: a 503 can only come from the gateway's own deadline.
                                    response.sendString(Mono.<String>never()).then())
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
        client.mutate().responseTimeout(Duration.ofSeconds(30)).build().get()
                .uri("/api/v1/search/listings?q=chairs")
                .exchange()
                .expectStatus()
                .isEqualTo(503)
                .expectBody()
                .jsonPath("$.code")
                .isEqualTo("UPSTREAM_UNAVAILABLE");
    }
}
