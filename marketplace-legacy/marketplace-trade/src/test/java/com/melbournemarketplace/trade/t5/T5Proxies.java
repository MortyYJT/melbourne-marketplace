package com.melbournemarketplace.trade.t5;

import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.LockSupport;

final class T5Proxies {
    static final class Http implements AutoCloseable {
        final HttpServer server;
        final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(500)).build();
        final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        final AtomicInteger next = new AtomicInteger(), active = new AtomicInteger(), peak = new AtomicInteger();
        final List<Integer> targets;
        volatile long delayMs;
        Http(int port, List<Integer> targets) throws IOException {
            this.targets = targets;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 256);
            server.setExecutor(executor);
            server.createContext("/", exchange -> {
                boolean authority = exchange.getRequestURI().getPath().startsWith("/internal/");
                if (authority) peak.accumulateAndGet(active.incrementAndGet(), Math::max);
                try {
                    if (authority && delayMs > 0) Thread.sleep(delayMs);
                    int target = targets.get(Math.floorMod(next.getAndIncrement(), targets.size()));
                    var request = HttpRequest.newBuilder(URI.create("http://localhost:" + target + exchange.getRequestURI()))
                            .timeout(Duration.ofSeconds(6));
                    exchange.getRequestHeaders().forEach((name, values) -> {
                        if (!Set.of("host", "content-length", "transfer-encoding", "connection", "upgrade", "http2-settings", "expect").contains(name.toLowerCase()))
                            values.forEach(value -> request.header(name, value));
                    });
                    byte[] body = exchange.getRequestBody().readAllBytes();
                    request.method(exchange.getRequestMethod(), HttpRequest.BodyPublishers.ofByteArray(body));
                    var response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
                    for (String name : List.of("Content-Type", "Cache-Control", "Retry-After", "X-Correlation-Id"))
                        response.headers().firstValue(name).ifPresent(value -> exchange.getResponseHeaders().set(name, value));
                    exchange.sendResponseHeaders(response.statusCode(), response.body().length == 0 ? -1 : response.body().length);
                    exchange.getResponseBody().write(response.body());
                } catch (InterruptedException exception) {Thread.currentThread().interrupt();}
                catch (IOException exception) {
                    try {
                        byte[] body = "{\"status\":503,\"code\":\"UPSTREAM_UNAVAILABLE\",\"detail\":\"Local fault proxy could not reach Trade.\"}".getBytes();
                        exchange.getResponseHeaders().set("Content-Type", "application/problem+json");
                        exchange.sendResponseHeaders(503, body.length); exchange.getResponseBody().write(body);
                    } catch (IOException ignored) { /* A deliberately timed-out caller already closed. */ }
                } finally {if (authority) active.decrementAndGet(); exchange.close();}
            });
            server.start();
        }
        public void close() {server.stop(0); executor.shutdownNow(); client.close();}
    }

    // Both links reach the same cache Redis; pausing one isolates its caller's failure.
    static final class RedisLink implements AutoCloseable {
        final ServerSocket listener;
        final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
        volatile boolean paused, closed;
        RedisLink(int port, String host, int target) throws IOException {
            listener = new ServerSocket(); listener.bind(new InetSocketAddress("127.0.0.1", port));
            executor.submit(() -> {
                while (!closed) {
                    try {
                        Socket inbound = listener.accept(), outbound = new Socket(host, target);
                        sockets.add(inbound); sockets.add(outbound);
                        executor.submit(() -> copy(inbound, outbound, true));
                        executor.submit(() -> copy(outbound, inbound, false));
                    } catch (IOException exception) {if (!closed) throw new UncheckedIOException(exception);}
                }
            });
        }
        void copy(Socket from, Socket to, boolean clientToRedis) {
            try {
                byte[] buffer = new byte[8192];
                for (int size; (size = from.getInputStream().read(buffer)) >= 0;) {
                    while (clientToRedis && paused && !closed) LockSupport.parkNanos(1_000_000);
                    to.getOutputStream().write(buffer, 0, size); to.getOutputStream().flush();
                }
            } catch (IOException ignored) { /* Expected when applications/links stop. */ }
            finally {
                try {from.close(); to.close();} catch (IOException ignored) {}
                sockets.remove(from); sockets.remove(to);
            }
        }
        public void close() throws IOException {
            closed = true; paused = false; listener.close();
            for (Socket socket : sockets) socket.close();
            executor.shutdownNow();
        }
    }
}
