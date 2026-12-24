package com.melbournemarketplace.search;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Real ES behind a faulting HTTP boundary: successful items are genuinely durable. */
class CdcFaultProxy implements AutoCloseable {
    enum Mode {
        NORMAL,
        PARTIAL,
        MAPPING,
        OTHER_CONFLICT,
        HOLD_AFTER_WRITE
    }

    final AtomicReference<Mode> mode = new AtomicReference<>(Mode.NORMAL);
    final AtomicInteger calls = new AtomicInteger();
    final AtomicInteger retryStatus = new AtomicInteger(429);
    volatile String holdId;
    volatile long holdVersion;
    final List<Integer> counts = Collections.synchronizedList(new ArrayList<>());
    final List<Integer> sizes = Collections.synchronizedList(new ArrayList<>());
    final CountDownLatch written = new CountDownLatch(1), release = new CountDownLatch(1);
    private final HttpServer server;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final HttpClient client =
            HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(2))
                    .build();
    private final ObjectMapper json;

    CdcFaultProxy(String target, ObjectMapper json) throws Exception {
        this.json = json;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(executor);
        server.createContext(
                "/",
                exchange -> {
                    try {
                        byte[] body = exchange.getRequestBody().readAllBytes();
                        calls.incrementAndGet();
                        sizes.add(body.length);
                        var lines = new String(body, StandardCharsets.UTF_8).split("\n");
                        int count = lines.length / 2;
                        counts.add(count);
                        Mode current = mode.get();
                        String response;
                        int status = 200;
                        if (current == Mode.MAPPING || current == Mode.OTHER_CONFLICT) {
                            var items = json.createArrayNode();
                            for (int i = 0; i < count; i++)
                                items.addObject()
                                        .putObject("index")
                                        .put("status", current == Mode.MAPPING ? 400 : 409)
                                        .putObject("error")
                                        .put(
                                                "type",
                                                current == Mode.MAPPING
                                                        ? "mapper_parsing_exception"
                                                        : "resource_already_exists_exception");
                            response =
                                    json.createObjectNode()
                                            .put("errors", true)
                                            .set("items", items)
                                            .toString();
                        } else {
                            byte[] sent =
                                    current == Mode.PARTIAL
                                            ? (lines[0] + "\n" + lines[1] + "\n")
                                                    .getBytes(StandardCharsets.UTF_8)
                                            : body;
                            var result =
                                    client.send(
                                            HttpRequest.newBuilder(
                                                            URI.create(
                                                                    target
                                                                            + exchange
                                                                                    .getRequestURI()))
                                                    .header("Content-Type", "application/x-ndjson")
                                                    .POST(
                                                            HttpRequest.BodyPublishers.ofByteArray(
                                                                    sent))
                                                    .build(),
                                            HttpResponse.BodyHandlers.ofString());
                            response = result.body();
                            status = result.statusCode();
                            if (current == Mode.PARTIAL) {
                                var items = json.createArrayNode();
                                items.add(json.readTree(response).required("items").get(0));
                                if (count == 1)
                                    items.get(0)
                                            .withObject("index")
                                            .put("status", retryStatus.get())
                                            .putObject("error")
                                            .put("type", "es_rejected_execution_exception");
                                for (int i = 1; i < count; i++)
                                    items.addObject()
                                            .putObject("index")
                                            .put("status", retryStatus.get())
                                            .putObject("error")
                                            .put("type", "es_rejected_execution_exception");
                                response =
                                        json.createObjectNode()
                                                .put("errors", true)
                                                .set("items", items)
                                                .toString();
                            }
                            if (current == Mode.HOLD_AFTER_WRITE && holds(lines)) {
                                written.countDown();
                                release.await(30, TimeUnit.SECONDS);
                            }
                        }
                        byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().add("Content-Type", "application/json");
                        exchange.sendResponseHeaders(status, bytes.length);
                        exchange.getResponseBody().write(bytes);
                    } catch (Exception failure) {
                        // The crash test deliberately kills a client before its response is
                        // delivered.
                    } finally {
                        exchange.close();
                    }
                });
        server.start();
    }

    private boolean holds(String[] lines) throws java.io.IOException {
        if (holdId == null) return true;
        for (int i = 0; i < lines.length; i += 2) {
            var metadata = json.readTree(lines[i]).path("index");
            if (metadata.path("_id").asText().equals(holdId)
                    && metadata.path("version").asLong() >= holdVersion) return true;
        }
        return false;
    }

    String uri() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Override
    public void close() {
        release.countDown();
        server.stop(0);
        executor.shutdownNow();
        client.close();
    }
}
