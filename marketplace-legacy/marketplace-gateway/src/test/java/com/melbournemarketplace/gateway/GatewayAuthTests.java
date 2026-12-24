package com.melbournemarketplace.gateway;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.*;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import java.net.URI;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.testcontainers.containers.GenericContainer;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import static org.assertj.core.api.Assertions.assertThat;

@org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "marketplace.auth.jwks-refresh-interval=3s")
class GatewayAuthTests {
    static final KeyPair KEYS = keys();
    static final String REDIS_PASSWORD = "gateway-test-password";
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7.4").withExposedPorts(6379)
            .withCommand("redis-server", "--requirepass", REDIS_PASSWORD);
    static final AtomicInteger API_REQUESTS = new AtomicInteger();
    static final AtomicInteger JWKS_REQUESTS = new AtomicInteger();
    static final AtomicBoolean JWKS_DOWN = new AtomicBoolean();
    static final JWKSet ORIGINAL_KEYS = new JWKSet(publicKey(KEYS, "gateway-test"));
    static final AtomicReference<JWKSet> PUBLISHED_KEYS = new AtomicReference<>(ORIGINAL_KEYS);
    static final DisposableServer USER = HttpServer.create().host("localhost").port(0)
            .handle((request, response) -> {
                response.header("Content-Type", "application/json");
                if (request.uri().equals("/.well-known/jwks.json")) {
                    JWKS_REQUESTS.incrementAndGet();
                    if (JWKS_DOWN.get()) {
                        return response.status(503).sendString(Mono.just("{\"error\":\"unavailable\"}"));
                    }
                    return response.sendString(Mono.just(PUBLISHED_KEYS.get().toString()));
                }
                API_REQUESTS.incrementAndGet();
                String id = request.requestHeaders().get("X-Correlation-Id", "");
                return request.receive().aggregate().asString().defaultIfEmpty("")
                        .flatMap(body -> response.status(request.uri().endsWith("/register") ? 201 : 200)
                                .header("X-Correlation-Id", id)
                                .sendString(Mono.just("{\"forwarded\":true,\"correlationId\":\"" + id + "\"}"))
                                .then());
            }).bindNow();

    static final AtomicInteger TRADE_REQUESTS = new AtomicInteger();
    static final DisposableServer TRADE = HttpServer.create().host("localhost").port(0)
            .handle((request,response)-> {
                TRADE_REQUESTS.incrementAndGet();
                return request.receive().aggregate().asString().defaultIfEmpty("").flatMap(body -> response
                        .header("Content-Type","application/json").sendString(Mono.just("{\"trade\":true}")).then());
            }).bindNow();
    static { REDIS.start(); }

    @DynamicPropertySource
    static void dependencies(DynamicPropertyRegistry properties) {
        properties.add("marketplace.services.trade-url", () -> "http://localhost:" + TRADE.port());
        properties.add("marketplace.services.listing-url", () -> "http://localhost:" + USER.port());
        properties.add("marketplace.services.user-url", () -> "http://localhost:" + USER.port());
        properties.add("marketplace.auth.jwk-set-uri", () -> "http://localhost:" + USER.port() + "/.well-known/jwks.json");
        properties.add("marketplace.redis.address", () -> "redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379));
        properties.add("marketplace.redis.password", () -> REDIS_PASSWORD);
    }

    @Autowired WebTestClient client;
    @LocalServerPort int port;
    @Autowired ReactiveStringRedisTemplate redis;

    // Diagnostic, root cause unknown: two CI runs stalled one request for 5 s with no gateway log
    // output (:126 authenticated GET /api/v1/offers/mine; :157 expired-token 401). Every gateway
    // wait is bounded (JWKS 1+2 s, deny-list 1+2 s, route 0.5+3.5 s) and fails the request when
    // exceeded, so the client must outlast the gateway's ~10 s outer budget for a stall to surface
    // as the gateway's own response. The watchdog dumps all threads if a request takes over 3 s.
    // Ruled out: context churn. Closing one gateway context disposes reactor-netty's shared global
    // resources, after which the next context in the same JVM fails every JWKS fetch
    // (GatewayColdStartProbe trial), so a probe cannot boot several contexts. The default tests
    // never close a context mid-run, so that effect cannot explain these stalls.
    @BeforeEach
    void diagnoseStalls() {
        client = client.mutate().responseTimeout(Duration.ofSeconds(15))
                .filter(StallWatchdog.filter(Duration.ofSeconds(3))).build();
    }

    @AfterAll
    static void stopUser() { USER.disposeNow(); TRADE.disposeNow(); }

    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/listings", "/api/v1/listings/01950000-0000-7000-8000-000000000002"})
    void listingReadsAllowAnonymousButAuthenticateSuppliedBearer(String path) throws Exception {
        client.get().uri(path).exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.forwarded").isEqualTo(true);
        client.get().uri(path).headers(headers -> headers.setBearerAuth(token(claims(), KEYS)))
                .exchange().expectStatus().isOk();
        int before = API_REQUESTS.get();
        client.get().uri(path).headers(headers -> headers.setBearerAuth("stale-token"))
                .exchange().expectStatus().isUnauthorized();
        var denied = claims();
        redis.opsForValue().set("auth:deny:" + denied.get("jti"), "1", Duration.ofMinutes(15)).block();
        client.get().uri(path).headers(headers -> headers.setBearerAuth(token(denied, KEYS)))
                .exchange().expectStatus().isUnauthorized().expectBody()
                .jsonPath("$.code").isEqualTo("UNAUTHENTICATED");
        assertThat(API_REQUESTS.get()).isEqualTo(before);
    }

    @Test
    void tradeRoutesArePrivateAndOfferSubmissionPrecedesListingRoute() throws Exception {
        String offer="/api/v1/listings/01950000-0000-7000-8000-000000000002/offers";
        for(String path:List.of(offer,"/api/v1/offers/some-id/accept")) {
            client.post().uri(path).exchange().expectStatus().isUnauthorized();
            client.post().uri(path).headers(h->h.setBearerAuth(token(claims(),KEYS)))
                    .contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange().expectStatus().isOk()
                    .expectBody().jsonPath("$.trade").isEqualTo(true);
        }
        for(String path:List.of("/api/v1/offers/mine","/api/v1/trades/mine")) {
            client.get().uri(path).exchange().expectStatus().isUnauthorized();
            client.get().uri(path).headers(h->h.setBearerAuth(token(claims(),KEYS))).exchange().expectStatus().isOk()
                    .expectBody().jsonPath("$.trade").isEqualTo(true);
        }
        var denied=claims();
        redis.opsForValue().set("auth:deny:"+denied.get("jti"),"1",Duration.ofMinutes(15)).block();
        int before=TRADE_REQUESTS.get();
        client.post().uri(offer).headers(h->h.setBearerAuth(token(denied,KEYS))).exchange().expectStatus().isUnauthorized();
        assertThat(TRADE_REQUESTS.get()).isEqualTo(before);
        client.get().uri(offer).headers(h->h.setBearerAuth(token(claims(),KEYS))).exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.forwarded").isEqualTo(true);
    }

    @Test
    void photoUploadsRequireAuthenticationAndRouteToListing() {
        client.post().uri("/api/v1/photos").contentType(org.springframework.http.MediaType.MULTIPART_FORM_DATA)
                .exchange().expectStatus().isUnauthorized();
        int before = API_REQUESTS.get();
        client.post().uri("/api/v1/photos").contentType(org.springframework.http.MediaType.MULTIPART_FORM_DATA)
                .headers(h -> h.setBearerAuth(token(claims(), KEYS))).exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.forwarded").isEqualTo(true);
        assertThat(API_REQUESTS.get()).isEqualTo(before + 1);
    }

    @Test
    void myListingsAndListingMutationsRemainPrivate() {
        client.get().uri("/api/v1/listings/mine").exchange().expectStatus().isUnauthorized();
        client.post().uri("/api/v1/listings").exchange().expectStatus().isUnauthorized();
    }

    @Test
    void validTokenIsVerifiedUsingPrivateJwksAndForwardedWithOneCorrelationId() throws Exception {
        client.get().uri("/api/v1/users/me").headers(headers -> headers.setBearerAuth(token(claims(), KEYS)))
                .header("X-Correlation-Id", "gateway-42").exchange().expectStatus().isOk()
                .expectHeader().valueEquals("X-Correlation-Id", "gateway-42")
                .expectBody().jsonPath("$.forwarded").isEqualTo(true)
                .jsonPath("$.correlationId").isEqualTo("gateway-42");
    }

    @Test
    void expiredTokenIsRejectedWithZeroSkew() throws Exception {
        var claims = claims();
        claims.put("exp", Instant.now().minusSeconds(1).getEpochSecond());
        unauthorized(token(claims, KEYS));
    }

    @Test
    void jwksOutageReturns503AndRecoversOnTheVeryNextRequest() throws Exception {
        var recovered = keys();
        String access = token(claims(), recovered, "recovered-key");
        try {
            PUBLISHED_KEYS.set(new JWKSet(List.of(publicKey(KEYS, "gateway-test"), publicKey(recovered, "recovered-key"))));
            // Expire any successful response cached by a preceding test.
            Thread.sleep(3100);
            JWKS_DOWN.set(true);
            client.get().uri("/api/v1/users/me").headers(headers -> headers.setBearerAuth(access))
                    .header("X-Correlation-Id", "jwks-outage-42").exchange()
                    .expectStatus().isEqualTo(503)
                    .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON)
                    .expectBody().jsonPath("$.code").isEqualTo("UPSTREAM_UNAVAILABLE")
                    .jsonPath("$.correlationId").isEqualTo("jwks-outage-42");
            int afterFailure = JWKS_REQUESTS.get();
            JWKS_DOWN.set(false);
            client.get().uri("/api/v1/users/me").headers(headers -> headers.setBearerAuth(access))
                    .exchange().expectStatus().isOk();
            assertThat(JWKS_REQUESTS.get() - afterFailure).isEqualTo(1);
        } finally {
            JWKS_DOWN.set(false);
            PUBLISHED_KEYS.set(ORIGINAL_KEYS);
        }
    }

    @Test
    void bogusKidsFetchAtMostOnceAndRotatedKeyAppearsAfterRefreshInterval() throws Exception {
        var rotated = keys();
        int before = JWKS_REQUESTS.get();
        for (int i = 0; i < 5; i++) {
            unauthorized(token(claims(), KEYS, "bogus-" + i));
        }
        assertThat(JWKS_REQUESTS.get() - before).isLessThanOrEqualTo(1);
        try {
            PUBLISHED_KEYS.set(new JWKSet(List.of(publicKey(KEYS, "gateway-test"), publicKey(rotated, "rotated-key"))));
            Thread.sleep(3100);
            int beforeRotation = JWKS_REQUESTS.get();
            client.get().uri("/api/v1/users/me")
                    .headers(headers -> headers.setBearerAuth(token(claims(), rotated, "rotated-key")))
                    .exchange().expectStatus().isOk();
            assertThat(JWKS_REQUESTS.get() - beforeRotation).isEqualTo(1);
        } finally {
            PUBLISHED_KEYS.set(ORIGINAL_KEYS);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"//api/v1/users/me", "/api/v1/./users/me",
            "/api/v1/auth/../users/me", "/api/v1/users/me;x", "/api/v1/%2e%2e/users/me"})
    void firewallRejectionsUseCorrelatedProblemDetails(String path) {
        client.get().uri(URI.create("http://localhost:" + port + path))
                .header("X-Correlation-Id", "bad-path-42").exchange().expectStatus().isBadRequest()
                .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().valueEquals("X-Correlation-Id", "bad-path-42")
                .expectBody().jsonPath("$.code").isEqualTo("VALIDATION_FAILED")
                .jsonPath("$.correlationId").isEqualTo("bad-path-42");
    }

    @Test
    void firewallRejectionGeneratesCorrelationIdWhenMissing() {
        var result = client.get().uri(URI.create("http://localhost:" + port + "/api/v1/users/me;x"))
                .exchange().expectStatus().isBadRequest()
                .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON)
                .expectBody().jsonPath("$.code").isEqualTo("VALIDATION_FAILED").returnResult();
        String id = result.getResponseHeaders().getFirst("X-Correlation-Id");
        assertThat(UUID.fromString(id).version()).isEqualTo(4);
        assertThat(new String(result.getResponseBody(), java.nio.charset.StandardCharsets.UTF_8)).contains(id);
    }

    @Test
    void forgedTokenIsRejected() throws Exception { unauthorized(token(claims(), keys())); }

    @Test
    void denylistedTokenIsRejectedWithoutForwarding() throws Exception {
        var claims = claims();
        redis.opsForValue().set("auth:deny:" + claims.get("jti"), "1", Duration.ofMinutes(15)).block();
        int before = API_REQUESTS.get();
        unauthorized(token(claims, KEYS));
        assertThat(API_REQUESTS.get()).isEqualTo(before);
    }

    @Test
    void redisTimeoutFailsClosedWithoutForwarding() throws Exception {
        String token = token(claims(), KEYS);
        int before = API_REQUESTS.get();
        REDIS.execInContainer("redis-cli", "-a", REDIS_PASSWORD, "CLIENT", "PAUSE", "5000", "ALL");
        try {
            client.get().uri("/api/v1/users/me").headers(headers -> headers.setBearerAuth(token))
                    .header("X-Correlation-Id", "redis-timeout-42").exchange()
                    .expectStatus().isEqualTo(503).expectBody()
                    .jsonPath("$.code").isEqualTo("UPSTREAM_UNAVAILABLE")
                    .jsonPath("$.correlationId").isEqualTo("redis-timeout-42");
            assertThat(API_REQUESTS.get()).isEqualTo(before);
        } finally {
            REDIS.execInContainer("redis-cli", "-a", REDIS_PASSWORD, "CLIENT", "UNPAUSE");
        }
    }

    @Test
    void missingTokenIsRejectedWithGeneratedCorrelationId() {
        var result = client.get().uri("/api/v1/users/me").exchange().expectStatus().isUnauthorized()
                .expectBody().jsonPath("$.code").isEqualTo("UNAUTHENTICATED").returnResult();
        String id = result.getResponseHeaders().getFirst("X-Correlation-Id");
        assertThat(UUID.fromString(id).version()).isEqualTo(4);
        assertThat(new String(result.getResponseBody(), java.nio.charset.StandardCharsets.UTF_8)).contains(id);
    }

    @ParameterizedTest
    @ValueSource(strings = {"sub", "jti", "iat", "exp"})
    void missingRawClaimIsRejected(String missing) throws Exception {
        var claims = claims();
        claims.remove(missing);
        unauthorized(token(claims, KEYS));
    }

    @Test
    void nullIssuedAtCannotBeSynthesizedFromExpiration() throws Exception {
        var claims = claims();
        claims.put("iat", null);
        unauthorized(token(claims, KEYS));
    }

    @Test
    void nonRs256TokenIsRejected() throws Exception {
        var signed = new JWSObject(new JWSHeader.Builder(JWSAlgorithm.RS512).keyID("gateway-test").build(),
                new Payload(claims()));
        signed.sign(new RSASSASigner((RSAPrivateKey) KEYS.getPrivate()));
        unauthorized(signed.serialize());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/auth/login", "/api/v1/auth/refresh", "/api/v1/auth/register"})
    void expiredBearerIsIgnoredOnPublicAuthRoutes(String path) throws Exception {
        var claims = claims();
        claims.put("exp", Instant.now().minusSeconds(10).getEpochSecond());
        client.post().uri(path).headers(headers -> headers.setBearerAuth(token(claims, KEYS)))
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange()
                .expectStatus().isEqualTo(path.endsWith("/register") ? 201 : 200)
                .expectBody().jsonPath("$.forwarded").isEqualTo(true);
    }

    @Test
    void expiredBearerIsIgnoredOnPublicProfileButNotOnMe() throws Exception {
        var claims = claims();
        claims.put("exp", Instant.now().minusSeconds(10).getEpochSecond());
        String expired = token(claims, KEYS);
        client.get().uri("/api/v1/users/" + UUID.randomUUID())
                .headers(headers -> headers.setBearerAuth(expired)).exchange().expectStatus().isOk();
        unauthorized(expired);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/internal/probe", "/internal", "/%69nternal/probe",
            "/internal;x/probe", "/.well-known/jwks.json"})
    void internalAndJwksPathsAreNeverExposed(String path) throws Exception {
        int before = API_REQUESTS.get();
        client.get().uri(URI.create("http://localhost:" + port + path))
                .headers(headers -> headers.setBearerAuth(token(claims(), KEYS)))
                .header("X-Correlation-Id", "blocked-42").exchange().expectStatus().isNotFound()
                .expectHeader().valueEquals("X-Correlation-Id", "blocked-42")
                .expectBody().jsonPath("$.code").isEqualTo("NOT_FOUND")
                .jsonPath("$.correlationId").isEqualTo("blocked-42");
        assertThat(API_REQUESTS.get()).isEqualTo(before);
    }

    @Test
    void invalidCorrelationIdIsReplacedBeforeForwarding() {
        var result = client.get().uri("/api/v1/users/" + UUID.randomUUID())
                .header("X-Correlation-Id", "bad value").exchange().expectStatus().isOk()
                .expectBody().returnResult();
        String id = result.getResponseHeaders().getFirst("X-Correlation-Id");
        assertThat(UUID.fromString(id).version()).isEqualTo(4);
        assertThat(new String(result.getResponseBody(), java.nio.charset.StandardCharsets.UTF_8)).contains(id);
    }

    private void unauthorized(String token) {
        client.get().uri("/api/v1/users/me").headers(headers -> headers.setBearerAuth(token))
                .header("X-Correlation-Id", "rejected-42").exchange().expectStatus().isUnauthorized()
                .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().valueEquals("X-Correlation-Id", "rejected-42")
                .expectBody().jsonPath("$.code").isEqualTo("UNAUTHENTICATED")
                .jsonPath("$.correlationId").isEqualTo("rejected-42");
    }

    private Map<String, Object> claims() {
        return new HashMap<>(Map.of("sub", UUID.randomUUID().toString(), "jti", UUID.randomUUID().toString(),
                "iat", Instant.now().minusSeconds(30).getEpochSecond(),
                "exp", Instant.now().plusSeconds(900).getEpochSecond()));
    }

    private static String token(Map<String, Object> claims, KeyPair keys) {
        return token(claims, keys, "gateway-test");
    }

    private static String token(Map<String, Object> claims, KeyPair keys, String kid) {
        try {
            var object = new JWSObject(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(kid).build(),
                    new Payload(claims));
            object.sign(new RSASSASigner((RSAPrivateKey) keys.getPrivate()));
            return object.serialize();
        } catch (JOSEException exception) { throw new IllegalStateException(exception); }
    }

    private static RSAKey publicKey(KeyPair keys, String kid) {
        return new RSAKey.Builder((RSAPublicKey) keys.getPublic())
                .keyID(kid).keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.RS256).build();
    }

    private static KeyPair keys() {
        try {
            var generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (java.security.GeneralSecurityException exception) { throw new IllegalStateException(exception); }
    }
    @Test void metricsAreLocalAndHaveNoForwardingRoute() {
        int before=API_REQUESTS.get();
        client.get().uri("/actuator/prometheus").exchange().expectStatus().isOk()
                .expectBody(String.class).value(body -> assertThat(body).contains("jvm_memory_used_bytes"));
        assertThat(API_REQUESTS.get()).isEqualTo(before);
        client.get().uri("/api/v1/actuator/prometheus").exchange().expectStatus().isUnauthorized();
        assertThat(API_REQUESTS.get()).isEqualTo(before);
    }
}
