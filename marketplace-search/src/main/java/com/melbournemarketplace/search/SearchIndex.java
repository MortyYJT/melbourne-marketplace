package com.melbournemarketplace.search;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.VersionType;
import co.elastic.clients.json.JsonData;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.*;

@Component
public class SearchIndex {
    public static final String ALIAS = "listings-read";
    private final ElasticsearchClient es;
    private final ObjectMapper json;
    private final Centroids centroids;

    SearchIndex(ElasticsearchClient es, ObjectMapper json, Centroids centroids) {
        this.es = es;
        this.json = json;
        this.centroids = centroids;
    }

    public String create(String run) throws IOException {
        if (!run.matches("[a-z0-9-]+"))
            throw new IllegalArgumentException("Invalid index generation");
        String name = "listings-v1-" + run;
        try (var input = new ClassPathResource("search/mapping-v1.json").getInputStream()) {
            es.indices().create(i -> i.index(name).withJson(input));
        }
        return name;
    }

    boolean exists(String name) throws IOException { return es.indices().exists(e -> e.index(name)).value(); }

    public void activate(String name) throws IOException {
        es.indices()
                .updateAliases(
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
