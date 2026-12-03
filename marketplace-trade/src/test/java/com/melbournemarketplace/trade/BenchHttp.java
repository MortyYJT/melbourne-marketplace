package com.melbournemarketplace.trade;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.*;
import com.nimbusds.jwt.*;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.LockSupport;

/**
 * Load driver for T1: a local JWKS endpoint that the Trade instances trust, RS256 user tokens, an
 * open-loop scheduler for measured batches and a bounded closed loop for setup.
 */
final class BenchHttp implements AutoCloseable {
    /** One HTTP command; listing/subject identify the business object it competes for. */
    record Call(String batch, String kind, int instance, String method, String path, UUID user, UUID key,
                String body, UUID listing, UUID subject) {}

    /** Intended/actual send and completion times share System.nanoTime; status -1 means no response. */
    record Outcome(Call call, long intendedNanos, long sentNanos, long doneNanos, int status, String code,
                   String body, String error) {
        long latencyFromIntended() { return doneNanos - intendedNanos; }
        long latencyFromSend() { return doneNanos - sentNanos; }
    }

    private final HttpServer jwks;
    private final RSASSASigner signer;
    private final Map<UUID, String> tokens = new ConcurrentHashMap<>();
    private final HttpClient client;
    private final ObjectMapper json;
    private final String internalToken;
    final List<Integer> ports = new ArrayList<>();

    BenchHttp(ObjectMapper json, String internalToken) throws Exception {
        this.json = json;
        this.internalToken = internalToken;
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        var keys = generator.generateKeyPair();
        signer = new RSASSASigner((RSAPrivateKey) keys.getPrivate());
        byte[] body = new JWKSet(new RSAKey.Builder((RSAPublicKey) keys.getPublic()).keyID("bench").build())
                .toString().getBytes(StandardCharsets.UTF_8);
        jwks = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        jwks.createContext("/jwks", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        jwks.start();
        // Idle connections close before Tomcat's 20 s keep-alive does, so a reused socket is never stale.
        System.setProperty("jdk.httpclient.keepalive.timeout", "10");
        client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).executor(Executors.newFixedThreadPool(16)).build();
    }

    String jwksUri() { return "http://127.0.0.1:" + jwks.getAddress().getPort() + "/jwks"; }

    /** Cached per user; openLoop builds every request (and so every token) before its clock starts. */
    String token(UUID user) {
        return tokens.computeIfAbsent(user, id -> {
            try {
                var now = new Date();
                var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("bench").build(),
                        new JWTClaimsSet.Builder().subject(id.toString()).jwtID(UUID.randomUUID().toString())
                                .issueTime(now).expirationTime(new Date(now.getTime() + 4 * 3600_000L)).build());
                jwt.sign(signer);
                return jwt.serialize();
            } catch (JOSEException exception) {
                throw new IllegalStateException(exception);
            }
        });
    }

    HttpRequest request(Call call) {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + ports.get(call.instance()) + call.path()))
                .timeout(Duration.ofSeconds(30)).header("Content-Type", "application/json")
                .header("Idempotency-Key", call.key().toString())
                .method(call.method(), HttpRequest.BodyPublishers.ofString(call.body()));
        if (call.path().startsWith("/internal/")) builder.header("X-Internal-Token", internalToken);
        else builder.header("Authorization", "Bearer " + token(call.user()));
        return builder.build();
    }

    private CompletableFuture<Outcome> send(Call call, HttpRequest request, long intended) {
        long sent = System.nanoTime();
        return client.sendAsync(request, HttpResponse.BodyHandlers.ofString()).handle((response, failure) -> {
            long done = System.nanoTime();
            if (response == null) return new Outcome(call, intended, sent, done, -1, null, null, String.valueOf(failure));
            String code = null;
            if (response.statusCode() >= 400) {
                try { code = json.readTree(response.body()).path("code").asText(null); } catch (Exception ignored) { /* raw body kept */ }
            }
            return new Outcome(call, intended, sent, done, response.statusCode(), code, response.body(), null);
        });
    }

    /**
     * Open loop: call i is due at start + i/rate regardless of earlier responses, so a slow server
     * cannot slow the arrivals (no coordinated omission). Latency is measured from the due time.
     */
    List<Outcome> openLoop(List<Call> calls, double perSecond) {
        // Requests (and their RS256 tokens) are built before the clock starts; signing is not latency.
        var requests = calls.stream().map(this::request).toList();
        long start = System.nanoTime() + 50_000_000L;
        var futures = new ArrayList<CompletableFuture<Outcome>>(calls.size());
        for (int i = 0; i < calls.size(); i++) {
            long intended = start + (long) (i * 1e9 / perSecond);
            for (long wait; (wait = intended - System.nanoTime()) > 0; ) LockSupport.parkNanos(wait);
            futures.add(send(calls.get(i), requests.get(i), intended));
        }
        return futures.stream().map(CompletableFuture::join).toList();
    }

    /** Closed loop for setup only: at most `concurrency` requests in flight. */
    List<Outcome> closedLoop(List<Call> calls, int concurrency) throws InterruptedException {
        var permits = new Semaphore(concurrency);
        var futures = new ArrayList<CompletableFuture<Outcome>>(calls.size());
        for (var call : calls) {
            permits.acquire();
            futures.add(send(call, request(call), System.nanoTime()).whenComplete((outcome, failure) -> permits.release()));
        }
        return futures.stream().map(CompletableFuture::join).toList();
    }

    @Override
    public void close() {
        jwks.stop(0);
        client.close();
    }
}
