package com.melbournemarketplace.gateway;

import java.time.Duration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PublicHealthTests {

    private static volatile Reply listingReply = new Reply(200, "{\"status\":\"UP\"}", Duration.ZERO);
    private static final DisposableServer BACKENDS = HttpServer.create()
            .host("localhost").port(0)
            .route(routes -> routes.get("/{service}/actuator/health", (request, response) -> {
                Reply reply = "listing".equals(request.param("service"))
                        ? listingReply : new Reply(200, "{\"status\":\"UP\"}", Duration.ZERO);
                return response.status(reply.httpStatus()).header("Content-Type", "application/json")
                        .sendString(Mono.delay(reply.delay()).thenReturn(reply.body()));
            })).bindNow();

    @Autowired
    private WebTestClient client;

    @DynamicPropertySource
    static void serviceUrls(DynamicPropertyRegistry registry) {
        String base = "http://localhost:" + BACKENDS.port();
        registry.add("marketplace.health.user-url", () -> base + "/user");
        registry.add("marketplace.health.listing-url", () -> base + "/listing");
        registry.add("marketplace.health.trade-url", () -> base + "/trade");
    }

    @BeforeEach
    void healthyByDefault() {
        listingReply = new Reply(200, "{\"status\":\"UP\"}", Duration.ZERO);
    }

    @AfterAll
    static void stopBackends() {
        BACKENDS.disposeNow();
    }

    @Test
    void reportsAllHealthyServices() {
        client.get().uri("/api/v1/health").exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("UP")
                .jsonPath("$.services.user.status").isEqualTo("UP")
                .jsonPath("$.services.listing.status").isEqualTo("UP")
                .jsonPath("$.services.trade.status").isEqualTo("UP");
    }

    @Test
    void preservesHealthyServicesWhenOneReturnsAnHttpError() {
        listingReply = new Reply(503, "{\"status\":\"DOWN\"}", Duration.ZERO);
        expectListingDown();
    }

    @Test
    void treatsNonUpStatusAsDownEvenWithHttp200() {
        listingReply = new Reply(200, "{\"status\":\"OUT_OF_SERVICE\"}", Duration.ZERO);
        expectListingDown();
    }

    @Test
    void boundsTheWholeProbeWithAOneSecondTimeout() {
        listingReply = new Reply(200, "{\"status\":\"UP\"}", Duration.ofSeconds(3));
        client = client.mutate().responseTimeout(Duration.ofSeconds(2)).build();
        expectListingDown();
    }

    @Test
    void reportsMalformedResponsesAsDown() {
        listingReply = new Reply(200, "not-json", Duration.ZERO);
        expectListingDown();
    }

    @Test
    void reportsEmptyResponsesAsDown() {
        listingReply = new Reply(200, "", Duration.ZERO);
        expectListingDown();
    }

    private void expectListingDown() {
        client.get().uri("/api/v1/health").exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("DOWN")
                .jsonPath("$.services.user.status").isEqualTo("UP")
                .jsonPath("$.services.listing.status").isEqualTo("DOWN")
                .jsonPath("$.services.trade.status").isEqualTo("UP");
    }

    private record Reply(int httpStatus, String body, Duration delay) {
    }
}
