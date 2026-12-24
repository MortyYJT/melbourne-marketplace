package com.melbournemarketplace.search;

import static org.assertj.core.api.Assertions.*;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;

/**
 * Index creation on a busy cluster can take longer than the 2 s query budget (CI flake: create
 * waited for shard allocation). A local server reproduces it without Elasticsearch: the default
 * path times out, the admin path does not.
 *
 * <p>No assertion races the clock. The query-budget request is never answered until the test is
 * over, so the client can only leave it by timing out (the timeout is detected on the I/O
 * reactor's select tick, which can be late; a fixed 2.5 s reply could win that race). The admin
 * request is answered after 2.5 s, longer than the 2 s query budget, and succeeds because its
 * budget is 35 s: only a lower bound on the delay matters, so load cannot make it fail.
 */
class SearchIndexAdminTimeoutTests {
    @Test
    void indexAdministrationOutlastsTheQuerySocketTimeout() throws Exception {
        var neverAnswered = new java.util.concurrent.CountDownLatch(1);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            String index = exchange.getRequestURI().getPath().substring(1);
            try {
                if (index.equals("query-budget")) {
                    neverAnswered.await();
                    return;
                }
                Thread.sleep(2500);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                if (index.equals("query-budget")) exchange.close();
            }
            byte[] body = ("{\"acknowledged\":true,\"shards_acknowledged\":true,\"index\":\"" + index + "\"}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.getResponseHeaders().set("X-Elastic-Product", "Elasticsearch");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.start();
        try (var rest = new SearchConfiguration().searchRestClient("http://127.0.0.1:" + server.getAddress().getPort());
                var transport = new RestClientTransport(rest, new JacksonJsonpMapper())) {
            var es = new ElasticsearchClient(transport);
            var failure = catchThrowable(() -> es.indices().create(c -> c.index("query-budget")));
            assertThat(causes(failure)).as("default 2 s budget").anyMatch(SocketTimeoutException.class::isInstance);
            assertThat(new SearchIndex(es, new ObjectMapper(), null).create("ci01")).isEqualTo("listings-v1-ci01");
        } finally {
            neverAnswered.countDown();
            server.stop(0);
        }
    }

    static java.util.List<Throwable> causes(Throwable failure) {
        var chain = new java.util.ArrayList<Throwable>();
        for (var t = failure; t != null && !chain.contains(t); t = t.getCause()) chain.add(t);
        return chain;
    }
}
