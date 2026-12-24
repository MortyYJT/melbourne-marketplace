package com.melbournemarketplace.gateway;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.reactive.server.WebTestClient;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SearchDisabledTests {
    @Autowired WebTestClient client;

    @Test
    void unconfiguredIs404ProblemEvenWithStaleBearer() {
        client.get()
                .uri("/api/v1/search/listings?q=chair")
                .header("Authorization", "Bearer stale")
                .exchange()
                .expectStatus()
                .isNotFound()
                .expectBody()
                .jsonPath("$.code")
                .isEqualTo("NOT_FOUND");
    }
}
