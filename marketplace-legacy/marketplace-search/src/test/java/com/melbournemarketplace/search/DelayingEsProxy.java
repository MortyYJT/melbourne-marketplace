package com.melbournemarketplace.search;

import com.sun.net.httpserver.HttpServer;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.Executors;

/** Forwards every request to real Elasticsearch, delaying only paths that end with a suffix. */
class DelayingEsProxy implements AutoCloseable {
    private static final Set<String> RESTRICTED =
            Set.of("host", "content-length", "connection", "expect", "upgrade");
    private final HttpServer server;
    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    volatile String delayedSuffix = "/_refresh";
    volatile Duration delay = Duration.ZERO;
    /**
     * When set, a matching request is held until the latch is released (by the test or by close()) and then dropped
     * unanswered. Unlike {@code delay} it does not race the client's timeout: the client can only get out by timing out.
     */
    volatile java.util.concurrent.CountDownLatch stall;
    /** With {@code stall}: only requests that arrive while this is true are held; the rest are forwarded at once. */
    volatile java.util.function.BooleanSupplier stallWhen;
    /** With {@code stall}: after the release, forward the held request instead of dropping it (it reaches ES late). */
    volatile boolean forwardAfterRelease;
    final java.util.concurrent.atomic.AtomicInteger stalled = new java.util.concurrent.atomic.AtomicInteger();
    /**
     * GETs whose path starts with this prefix get an Elasticsearch 403 error body, which the
     * client raises as ElasticsearchException (a RuntimeException); HEADs are forwarded.
     */
    volatile String failingPrefix;

    DelayingEsProxy(String target) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", exchange -> {
            try {
                byte[] body = exchange.getRequestBody().readAllBytes();
                var uri = exchange.getRequestURI();
                if (failingPrefix != null && exchange.getRequestMethod().equals("GET")
                        && uri.getPath().startsWith(failingPrefix)) {
                    byte[] error = ("{\"error\":{\"root_cause\":[{\"type\":\"security_exception\","
                                    + "\"reason\":\"injected\"}],\"type\":\"security_exception\","
                                    + "\"reason\":\"injected\"},\"status\":403}")
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.getResponseHeaders().set("X-Elastic-Product", "Elasticsearch");
                    exchange.sendResponseHeaders(403, error.length);
                    exchange.getResponseBody().write(error);
                    return;
                }
                if (uri.getPath().endsWith(delayedSuffix)) {
                    var gate = stall;
                    if (gate == null) Thread.sleep(delay.toMillis());
                    else if (stallWhen == null || stallWhen.getAsBoolean()) {
                        stalled.incrementAndGet();
                        gate.await();
                        if (!forwardAfterRelease) return;
                    }
                }
                var request = HttpRequest.newBuilder(URI.create(target + uri.getRawPath()
                                + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery())))
                        .method(exchange.getRequestMethod(), body.length == 0
                                ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
                exchange.getRequestHeaders().forEach((name, values) -> {
                    if (!RESTRICTED.contains(name.toLowerCase())) values.forEach(v -> request.header(name, v));
                });
                var response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
                response.headers().map().forEach((name, values) -> {
                    if (!RESTRICTED.contains(name.toLowerCase()) && !name.equalsIgnoreCase("transfer-encoding"))
                        exchange.getResponseHeaders().put(name, values);
                });
                byte[] answer = response.body();
                boolean empty = exchange.getRequestMethod().equals("HEAD") || answer.length == 0;
                exchange.sendResponseHeaders(response.statusCode(), empty ? -1 : answer.length);
                if (!empty) exchange.getResponseBody().write(answer);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
    }

    String uri() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

    @Override
    public void close() {
        if (stall != null) stall.countDown();
        server.stop(0);
        client.shutdownNow(); // do not wait for exchanges still held by a delay
    }
}
