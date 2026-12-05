package com.melbournemarketplace.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.testcontainers.containers.GenericContainer;

import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "marketplace.governance.enabled=true")
class GatewayProxyBudgetTests {
    static final GenericContainer<?> REDIS =
            new GenericContainer<>("redis:7.4").withExposedPorts(6379);
    static final GenericContainer<?> LIMITER_REDIS =
            new GenericContainer<>("redis:7.4").withExposedPorts(6379);
    static final AtomicInteger CALLS = new AtomicInteger();
    static final DisposableServer BACKEND =
            HttpServer.create()
                    .host("localhost")
                    .port(0)
                    .handle(
                            (request, response) -> {
                                if (request.uri().endsWith("register"))
                                    return response.status(201).sendString(Mono.just("{}"));
                                CALLS.incrementAndGet();
                                // Never answers: only the gateway's own deadline can end the call.
                                return response.sendString(Mono.<String>never());
                            })
                    .bindNow();

    static {
        REDIS.start();
        LIMITER_REDIS.start();
    }

    @DynamicPropertySource
    static void dependencies(DynamicPropertyRegistry properties) {
        properties.add("marketplace.services.user-url", () -> "http://localhost:" + BACKEND.port());
        properties.add("marketplace.services.listing-url", () -> "http://localhost:1");
        properties.add(
                "marketplace.redis.address",
                () -> "redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379));
        properties.add(
                "marketplace.governance.redis-address",
                () ->
                        "redis://"
                                + LIMITER_REDIS.getHost()
                                + ":"
                                + LIMITER_REDIS.getMappedPort(6379));
    }

    @Autowired WebTestClient client;

    @AfterAll
    static void stop() {
        BACKEND.disposeNow();
    }

    @Test
    void proxyReadDeadlineReturns503WithoutRetry() {
        long started = System.nanoTime();
        client.mutate()
                .responseTimeout(Duration.ofSeconds(30))
                .build()
                .post()
                .uri("/api/v1/auth/login")
                .exchange()
                .expectStatus()
                .isEqualTo(503)
                .expectBody()
                .jsonPath("$.code")
                .isEqualTo("UPSTREAM_UNAVAILABLE");
        // No upper bound (a slow machine may take longer); the call must not end before the 3.5 s deadline.
        assertThat(Duration.ofNanos(System.nanoTime() - started).toMillis())
                .isGreaterThanOrEqualTo(3300L);
        assertThat(CALLS).hasValue(1);
    }

    @Test
    void limiterOutageDoesNotRejectAuthOrMakeGatewayUnhealthy() {
        LIMITER_REDIS.stop();
        client.post().uri("/api/v1/auth/register").exchange().expectStatus().isCreated();
        client.get()
                .uri("/actuator/health")
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.status")
                .isEqualTo("UP");
    }

    @Test
    void refusedConnectionReturns503() {
        client.get()
                .uri("/api/v1/listings")
                .exchange()
                .expectStatus()
                .isEqualTo(503)
                .expectBody()
                .jsonPath("$.code")
                .isEqualTo("UPSTREAM_UNAVAILABLE");
    }
}
