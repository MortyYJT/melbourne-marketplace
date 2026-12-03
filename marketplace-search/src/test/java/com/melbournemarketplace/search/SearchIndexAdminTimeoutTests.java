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
 * waited for shard allocation). A local server that acknowledges after 2.5 s reproduces it without
 * Elasticsearch: the default path times out, the admin path does not.
 */
class SearchIndexAdminTimeoutTests {
    @Test
    void indexAdministrationOutlastsTheQuerySocketTimeout() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            try {
                Thread.sleep(2500);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            String index = exchange.getRequestURI().getPath().substring(1);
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
            server.stop(0);
        }
    }

    static java.util.List<Throwable> causes(Throwable failure) {
        var chain = new java.util.ArrayList<Throwable>();
        for (var t = failure; t != null && !chain.contains(t); t = t.getCause()) chain.add(t);
        return chain;
    }
}
