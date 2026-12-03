package com.melbournemarketplace.gateway;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.*;
import java.net.URI;
import java.net.http.*;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.testcontainers.containers.GenericContainer;
import reactor.core.publisher.Mono;
import reactor.netty.http.server.HttpServer;

/**
 * Opt-in investigation for the CI stalls (not matched by Surefire patterns; run with
 * -Dtest=GatewayColdStartProbe [-Dprobe.governance=true]). Boots one fresh gateway context and
 * times its first requests: anonymous 401, authenticated proxied GET, expired-token 401 and a warm
 * repeat. A request over 2 s prints a thread dump.
 */
class GatewayColdStartProbe {
    @Test
    void firstRequestsInFreshContexts() throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        var keys = generator.generateKeyPair();
        String jwks = new JWKSet(new RSAKey.Builder((RSAPublicKey) keys.getPublic()).keyID("probe")
                .keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.RS256).build()).toString();
        var stub = HttpServer.create().host("localhost").port(0).handle((request, response) -> request.receive().aggregate()
                .asString().defaultIfEmpty("").flatMap(body -> response.header("Content-Type", "application/json")
                        .sendString(Mono.just(request.uri().endsWith("jwks.json") ? jwks : "{\"trade\":true}")).then())).bindNow();
        try (var denylist = new GenericContainer<>("redis:7.4").withExposedPorts(6379);
             var limiter = new GenericContainer<>("redis:7.4").withExposedPorts(6379);
             var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            denylist.start();
            limiter.start();
            var results = new ArrayList<String>();
            // One context per JVM: closing a context disposes reactor-netty's shared global resources,
            // after which a second context in the same JVM failed every JWKS fetch (503) in a trial run.
            for (int i = 0; i < 1; i++) {
                boolean governed = Boolean.getBoolean("probe.governance");
                long boot = System.nanoTime();
                // Command-line arguments: builder properties() are defaults that application.yml overrides.
                var settings = Map.of(
                        "server.port", "0",
                        "marketplace.services.trade-url", "http://localhost:" + stub.port(),
                        "marketplace.services.listing-url", "http://localhost:" + stub.port(),
                        "marketplace.services.user-url", "http://localhost:" + stub.port(),
                        "marketplace.auth.jwk-set-uri", "http://localhost:" + stub.port() + "/.well-known/jwks.json",
                        "marketplace.auth.jwks-refresh-interval", "3s",
                        "marketplace.redis.address", "redis://" + denylist.getHost() + ":" + denylist.getMappedPort(6379),
                        "marketplace.governance.enabled", Boolean.toString(governed),
                        "marketplace.governance.redis-address", "redis://" + limiter.getHost() + ":" + limiter.getMappedPort(6379));
                try (var context = new SpringApplicationBuilder(GatewayApplication.class)
                        .run(settings.entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue()).toArray(String[]::new))) {
                    double bootSeconds = (System.nanoTime() - boot) / 1e9;
                    String base = "http://localhost:" + context.getEnvironment().getProperty("local.server.port");
                    var timings = new LinkedHashMap<String, String>();
                    String valid = token(keys, 900), expired = token(keys, -60);
                    timings.put("anonymous-401", time(http, base, null, 401));
                    timings.put("bearer-proxied-200", time(http, base, valid, 200));
                    timings.put("expired-401", time(http, base, expired, 401));
                    timings.put("bearer-proxied-200-warm", time(http, base, token(keys, 900), 200));
                    String line = String.format(Locale.ROOT, "PROBE context=%d governance=%s boot=%.2fs first-requests-ms=%s",
                            i, governed, bootSeconds, timings);
                    System.out.println(line);
                    results.add(line);
                }
            }
            System.out.println("PROBE SUMMARY\n" + String.join("\n", results));
        } finally {
            stub.disposeNow();
        }
    }

    /** "status/milliseconds", plus the body when the status is not the expected one. */
    static String time(HttpClient http, String base, String token, int expected) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(base + "/api/v1/offers/mine")).timeout(Duration.ofSeconds(15)).GET();
        if (token != null) request.header("Authorization", "Bearer " + token);
        var watchdog = new Timer(true);
        String label = "GET /api/v1/offers/mine token=" + (token != null);
        watchdog.schedule(new TimerTask() {
            @Override public void run() { StallWatchdog.dump(label, Duration.ofSeconds(2)); }
        }, 2000);
        long start = System.nanoTime();
        try {
            var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            long millis = (System.nanoTime() - start) / 1_000_000;
            return response.statusCode() + "/" + millis + (response.statusCode() == expected ? "" : " " + response.body());
        } finally {
            watchdog.cancel();
        }
    }

    static String token(java.security.KeyPair keys, long expiresInSeconds) throws JOSEException {
        var now = Instant.now();
        var object = new JWSObject(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("probe").build(), new Payload(Map.of(
                "sub", UUID.randomUUID().toString(), "jti", UUID.randomUUID().toString(),
                "iat", now.minusSeconds(Math.max(30, -expiresInSeconds + 30)).getEpochSecond(),
                "exp", now.plusSeconds(expiresInSeconds).getEpochSecond())));
        object.sign(new RSASSASigner((RSAPrivateKey) keys.getPrivate()));
        return object.serialize();
    }
}
