package com.melbournemarketplace.trade.t5;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.Ids;
import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.*;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.security.*;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.testcontainers.containers.*;

final class T5Environment implements AutoCloseable {
    static final ObjectMapper JSON = new ObjectMapper();
    static final Path ROOT = Path.of("").toAbsolutePath();
    static final Path SCRATCH = ROOT.resolve("target/t5-runtime");
    static Path RESULTS = ROOT.resolve("docs/experiments/results/t5-governance");
    static final String PASSWORD = "t5-local-only";
    final int base = Integer.getInteger("t5.base-port", 23080);
    final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofMillis(500)).build();
    final PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("postgres").withUsername("postgres").withPassword(PASSWORD)
            .withCommand("postgres", "-c", "shared_buffers=64MB", "-c", "max_connections=50")
            .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withMemory(384L * 1024 * 1024));
    final GenericContainer<?> cache = new GenericContainer<>("redis:7.4").withExposedPorts(6379)
            .withCommand("redis-server", "--maxmemory", "8mb", "--maxmemory-policy", "allkeys-lru", "--save", "", "--appendonly", "no")
            .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withMemory(16L * 1024 * 1024));
    final GenericContainer<?> auth = new GenericContainer<>("redis:7.4").withExposedPorts(6379)
            .withCommand("redis-server", "--maxmemory", "12mb", "--maxmemory-policy", "noeviction", "--save", "", "--appendonly", "no")
            .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withMemory(32L * 1024 * 1024));
    final KeyPair keys;
    final HttpServer jwks;
    final UUID[] users = new UUID[64];
    final String[] tokens = new String[64];
    final UUID catalogueOwner = Ids.newId();
    final List<App> apps = new CopyOnWriteArrayList<>();
    final T5Proxies.Http listingLink, tradeLink;
    final T5Proxies.RedisLink limiterLink, cacheLink;
    App trade;
    final boolean governance;
    final String tag;

    T5Environment(boolean governance, String tag, boolean virtual, int platformThreads) throws Exception {
        this.governance = governance; this.tag = tag;
        Files.createDirectories(SCRATCH); Files.createDirectories(RESULTS);
        // Never bind a public interface or use an existing application port.
        for (int port = base; port < base + 10; port++) {
            try (var socket = new ServerSocket()) {socket.bind(new InetSocketAddress("127.0.0.1", port));}
        }
        pg.start(); cache.start(); auth.start();
        try (var c = connection("postgres"); var statement = c.createStatement()) {
            statement.execute("CREATE ROLE listing_svc LOGIN PASSWORD '" + PASSWORD + "'");
            statement.execute("CREATE ROLE trade_svc LOGIN PASSWORD '" + PASSWORD + "'");
            statement.execute("CREATE DATABASE listing_db OWNER listing_svc"); statement.execute("CREATE DATABASE trade_db OWNER trade_svc");
        }
        var generator = KeyPairGenerator.getInstance("RSA"); generator.initialize(2048); keys = generator.generateKeyPair();
        byte[] published = new JWKSet(new RSAKey.Builder((RSAPublicKey)keys.getPublic()).keyID("t5-local").build())
                .toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        jwks = HttpServer.create(new InetSocketAddress("127.0.0.1", base + 6), 0);
        jwks.createContext("/jwks", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, published.length); exchange.getResponseBody().write(published); exchange.close();
        }); jwks.start();
        for (int i = 0; i < users.length; i++) {users[i] = Ids.newId(); tokens[i] = token(users[i]);}
        listingLink = new T5Proxies.Http(base + 4, List.of(base + 1, base + 2));
        tradeLink = new T5Proxies.Http(base + 5, List.of(base + 3));
        limiterLink = new T5Proxies.RedisLink(base + 8, cache.getHost(), cache.getMappedPort(6379));
        cacheLink = new T5Proxies.RedisLink(base + 9, cache.getHost(), cache.getMappedPort(6379));
        try {
        trade = start("trade", "trade", base + 3, false, 50);
        start("listing-a", "listing", base + 1, virtual, platformThreads);
        start("listing-b", "listing", base + 2, virtual, platformThreads);
        start("gateway", "gateway", base, false, 50);
        } catch (Exception error) {close(); throw error;}
    }
    Connection connection(String database) throws SQLException {
        return DriverManager.getConnection("jdbc:postgresql://localhost:" + pg.getMappedPort(5432) + "/" + database, "postgres", PASSWORD);
    }
    String token(UUID user) throws JOSEException {
        Map<String, Object> claims = Map.of("sub", user.toString(), "jti", UUID.randomUUID().toString(),
                "iat", Instant.now().minusSeconds(5).getEpochSecond(), "exp", Instant.now().plusSeconds(14400).getEpochSecond());
        var signed = new JWSObject(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("t5-local").build(), new Payload(claims));
        signed.sign(new RSASSASigner((RSAPrivateKey)keys.getPrivate())); return signed.serialize();
    }
    App start(String name, String module, int port, boolean virtual, int threads) throws Exception {
        Path jar;
        try (var files = Files.list(ROOT.resolve("marketplace-" + module + "/target"))) {
            jar = files.filter(p -> p.getFileName().toString().matches("marketplace-" + module + "-[0-9].*\\.jar")).findFirst().orElseThrow();
        }
        var args = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin/java").toString(),
                "-Xmx160m", "-XX:+UseSerialGC", "-XX:MaxMetaspaceSize=96m", "-XX:MaxDirectMemorySize=" + (module.equals("gateway") ? "64m" : "32m"),
                "-XX:ReservedCodeCacheSize=48m", "-Xss512k", "-XX:ActiveProcessorCount=2",
                "-Dcsp.sentinel.metric.flush.interval=0", "-Dcsp.sentinel.log.output.type=console",
                "-Dcsp.sentinel.log.dir=" + SCRATCH.resolve("sentinel-" + name),
                "-DJM.LOG.PATH=" + SCRATCH.resolve("sentinel-" + name), "-jar", jar.toString(),
                "--server.port=" + port, "--server.address=127.0.0.1", "--spring.threads.virtual.enabled=" + virtual,
                "--server.tomcat.threads.max=" + threads, "--server.tomcat.threads.min-spare=4", "--server.tomcat.mbeanregistry.enabled=true",
                "--marketplace.governance.enabled=" + governance, "--marketplace.governance.trust-proxy=true",
                "--marketplace.auth.jwk-set-uri=http://localhost:" + (base + 6) + "/jwks",
                "--marketplace.internal-token=" + PASSWORD, "--marketplace.mq.enabled=false",
                "--marketplace.trade.expiry-scan.enabled=false", "--management.tracing.enabled=false",
                "--spring.datasource.hikari.maximum-pool-size=5", "--spring.datasource.hikari.minimum-idle=1"));
        if (!module.equals("gateway")) args.addAll(List.of(
                "--spring.datasource.url=jdbc:postgresql://localhost:" + pg.getMappedPort(5432) + "/" + module + "_db",
                "--spring.datasource.username=" + module + "_svc", "--spring.datasource.password=" + PASSWORD));
        if (module.equals("listing")) args.addAll(List.of(
                "--marketplace.redis.address=redis://localhost:" + (base + 9),
                "--marketplace.services.trade-url=http://localhost:" + (base + 5)));
        if (module.equals("gateway")) args.addAll(List.of(
                "--marketplace.redis.address=redis://" + auth.getHost() + ":" + auth.getMappedPort(6379),
                "--marketplace.governance.redis-address=redis://localhost:" + (base + 8),
                "--marketplace.services.listing-url=http://localhost:" + (base + 4),
                "--marketplace.services.trade-url=http://localhost:" + (base + 5),
                "--marketplace.services.user-url=http://localhost:" + (base + 6)));
        var process = new ProcessBuilder(args).redirectErrorStream(true)
                .redirectOutput(SCRATCH.resolve(tag + "-" + name + ".log").toFile()).start();
        var app = new App(name, module, port, virtual, threads, process); apps.add(app);
        long until = System.nanoTime() + Duration.ofSeconds(45).toNanos();
        while (true) {
            try {
                if (client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/health"))
                        .timeout(Duration.ofSeconds(1)).GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode() == 200) break;
            } catch (IOException ignored) { /* Startup readiness, not a request retry policy. */ }
            if (!process.isAlive() || System.nanoTime() > until) throw new IllegalStateException("Local " + name + " failed startup; see scratch log");
            Thread.sleep(100);
        }
        return app;
    }
    record App(String name, String module, int port, boolean virtual, int threads, Process process) {
        void stop() throws InterruptedException {
            process.destroy(); if (!process.waitFor(5, TimeUnit.SECONDS)) {process.destroyForcibly(); process.waitFor();}
        }
    }
    void restartTrade() throws Exception {trade = start("trade", "trade", base + 3, false, 50);}
    HttpResponse<String> call(int port, String path, int user, String token, UUID key, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).timeout(Duration.ofSeconds(12))
                .header("Authorization", "Bearer " + token).header("X-Forwarded-For", "192.0.2." + (user + 1))
                .header("X-Correlation-Id", "t5-" + key).header("Idempotency-Key", key.toString());
        if (body == null) request.GET();
        else request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
    void clear() throws Exception {
        for (String database : List.of("listing_db", "trade_db")) {
            try (var connection = connection(database); var statement = connection.createStatement()) {
                var names = new ArrayList<String>();
                try (var result = statement.executeQuery("SELECT tablename FROM pg_tables WHERE schemaname='public' AND tablename <> 'flyway_schema_history'")) {
                    while (result.next()) names.add(result.getString(1));
                }
                statement.execute("TRUNCATE " + String.join(",", names) + " CASCADE");
            }
        }
        try (var redis = new T5Redis(cache.getHost(), cache.getMappedPort(6379))) {redis.call("FLUSHALL");}
    }
    public void close() throws Exception {
        limiterLink.paused = false; cacheLink.paused = false; tradeLink.delayMs = 0;
        for (var app : apps) if (app.process().isAlive()) app.stop();
        listingLink.close(); tradeLink.close(); limiterLink.close(); cacheLink.close(); jwks.stop(0);
        cache.stop(); auth.stop(); pg.stop(); client.close();
    }
}
