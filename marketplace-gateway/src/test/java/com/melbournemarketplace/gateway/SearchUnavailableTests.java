package com.melbournemarketplace.gateway;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.reactive.server.WebTestClient;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "marketplace.search.enabled=true",
            "marketplace.search.uri=http://127.0.0.1:1"
        })
class SearchUnavailableTests {
    @Autowired WebTestClient client;

    @Test
    void enabledDownIs503Problem() {
        client.get()
                .uri("/api/v1/search/listings?q=chair")
                .header("X-Correlation-Id", "search-down-42")
                .exchange()
                .expectStatus()
                .isEqualTo(503)
                .expectHeader()
                .contentTypeCompatibleWith("application/problem+json")
                .expectBody()
                .jsonPath("$.code")
                .isEqualTo("UPSTREAM_UNAVAILABLE")
                .jsonPath("$.correlationId")
                .isEqualTo("search-down-42");
    }
}
