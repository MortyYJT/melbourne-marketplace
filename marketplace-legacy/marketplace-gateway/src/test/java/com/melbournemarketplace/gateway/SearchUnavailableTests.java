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
    @Autowired org.springframework.cloud.gateway.route.RouteLocator routes;

    @Test
    void actuatorPathsHaveNoForwardingRouteEvenWhenSearchIsEnabled() {
        for (String path :
                java.util.List.of(
                        "/actuator/prometheus",
                        "/actuator/health",
                        "/api/v1/actuator/prometheus",
                        "/api/v1/search/actuator/prometheus")) {
            var exchange =
                    org.springframework.mock.web.server.MockServerWebExchange.from(
                            org.springframework.mock.http.server.reactive.MockServerHttpRequest.get(
                                    path));
            var matching =
                    routes.getRoutes()
                            .filterWhen(route -> route.getPredicate().apply(exchange))
                            .collectList()
                            .block(java.time.Duration.ofSeconds(5));
            org.assertj.core.api.Assertions.assertThat(matching).as(path).isEmpty();
        }
    }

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
