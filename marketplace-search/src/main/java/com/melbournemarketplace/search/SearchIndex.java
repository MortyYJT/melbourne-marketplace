package com.melbournemarketplace.search;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.VersionType;
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesClient;
import co.elastic.clients.transport.rest_client.RestClientOptions;
import co.elastic.clients.json.JsonData;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.apache.http.client.config.RequestConfig;
import org.elasticsearch.client.RequestOptions;

import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.*;

@Component
public class SearchIndex {
    public static final String ALIAS = "listings-read";
    // Index create/alias/refresh/delete wait for cluster-state updates and shard allocation, which
    // can take seconds on a busy host; they get ES's own 30 s ack budget, not the 2 s query timeout.
    // A per-request RequestConfig replaces the client default, so the connect timeout is repeated.
    private static final RestClientOptions ADMIN = options(35_000);
    // While a rebuild holds the SHARE lock every Listing write waits (and holds a pool connection),
    // so calls made inside that pause get a short bound: a timeout aborts and releases the lock.
    static final int PAUSED_SOCKET_TIMEOUT_MS = 3000;
    private static final RestClientOptions PAUSED = options(PAUSED_SOCKET_TIMEOUT_MS);

    private static RestClientOptions options(int socketTimeoutMillis) {
        return new RestClientOptions(
                RequestOptions.DEFAULT.toBuilder()
                        .setRequestConfig(
                                RequestConfig.custom()
                                        .setConnectTimeout(1000)
                                        .setSocketTimeout(socketTimeoutMillis)
                                        .build())
                        .build(),
                false);
    }
    private final ElasticsearchClient es;
    private final ObjectMapper json;
    private final Centroids centroids;

    SearchIndex(ElasticsearchClient es, ObjectMapper json, Centroids centroids) {
        this.es = es;
        this.json = json;
        this.centroids = centroids;
    }

    /** Index administration client; searches and document writes keep the default 2 s budget. */
    public ElasticsearchIndicesClient admin() {
        return es.indices().withTransportOptions(ADMIN);
    }

    /** Index calls made while Listing writes are paused; bounded by PAUSED_SOCKET_TIMEOUT_MS. */
    ElasticsearchIndicesClient paused() {
        return es.indices().withTransportOptions(PAUSED);
    }

    /** Indices the read alias currently serves (read with the admin budget). */
    java.util.Set<String> aliasTargets() throws IOException {
        if (!admin().existsAlias(a -> a.name(ALIAS)).value()) return java.util.Set.of();
        return admin().getAlias(a -> a.name(ALIAS)).result().keySet();
    }

    public String create(String run) throws IOException {
        if (!run.matches("[a-z0-9-]+"))
            throw new IllegalArgumentException("Invalid index generation");
        String name = "listings-v1-" + run;
        try (var input = new ClassPathResource("search/mapping-v1.json").getInputStream()) {
            admin().create(i -> i.index(name).withJson(input));
        }
        return name;
    }

    boolean exists(String name) throws IOException { return admin().exists(e -> e.index(name)).value(); }

    public void activate(String name) throws IOException {
        swapAlias(admin(), name);
    }

    /** The atomic alias swap inside a rebuild's write pause. */
    void activateDuringPause(String name) throws IOException {
        swapAlias(paused(), name);
    }

    private static void swapAlias(ElasticsearchIndicesClient client, String name) throws IOException {
        client.updateAliases(
                        a ->
                                a.actions(
                                                x ->
                                                        x.remove(
                                                                v ->
                                                                        v.index("listings-v1-*")
                                                                                .alias(ALIAS)
                                                                                .mustExist(false)))
                                        .actions(x -> x.add(v -> v.index(name).alias(ALIAS))));
    }

    public void write(String index, Snapshot snapshot) throws IOException {
        var doc = json.valueToTree(snapshot);
        ((com.fasterxml.jackson.databind.node.ObjectNode) doc).remove("location");
        var point = centroids.find(snapshot.suburb());
        if (point != null)
            ((com.fasterxml.jackson.databind.node.ObjectNode) doc)
                    .set("location", json.valueToTree(point));
        var document = JsonData.fromJson(json.writeValueAsString(doc));
        es.index(
                i ->
                        i.index(index)
                                .id(snapshot.id())
                                .version(snapshot.readVersion())
                                .versionType(VersionType.External)
                                .document(document));
    }
}
