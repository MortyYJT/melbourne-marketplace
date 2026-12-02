package com.melbournemarketplace.search;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.FieldValue;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.melbournemarketplace.common.BusinessException;
import com.melbournemarketplace.common.ErrorCode;

import org.springframework.stereotype.Service;

import java.io.*;
import java.time.Instant;
import java.util.*;

@Service
class ElasticsearchSearch {
    private final ElasticsearchClient es;
    private final ObjectMapper json;
    private final CursorCodec cursors;
    private final Centroids centroids;

    ElasticsearchSearch(
            ElasticsearchClient es, ObjectMapper json, CursorCodec cursors, Centroids centroids) {
        this.es = es;
        this.json = json;
        this.cursors = cursors;
        this.centroids = centroids;
    }

    SearchPage search(SearchQuery query) throws IOException {
        var origin = centroids.origin(query);
        var cursor = query.cursor() == null ? null : cursors.decode(query, "es");
        String pit =
                cursor == null
                        ? es.openPointInTime(
                                        p ->
                                                p.index(SearchIndex.ALIAS)
                                                        .keepAlive(k -> k.time("60s")))
                                .id()
                        : cursor.pit();
        long expires =
                cursor == null ? Instant.now().plusSeconds(60).toEpochMilli() : cursor.expires();
        String acquiredPit = pit;
        try {
            ObjectNode body = json.createObjectNode();
            body.put("size", query.size() + 1);
            body.put("track_total_hits", false);
            body.putObject("pit").put("id", pit).put("keep_alive", "60s");
            var bool = body.putObject("query").putObject("bool");
            var filters = bool.putArray("filter");
            filters.addObject().putObject("term").put("visible", true);
            filters.addObject().putObject("term").put("deleted", false);
            if (query.q() != null) {
                var match = bool.putObject("must").putObject("multi_match");
                match.put("query", query.q()).put("type", "cross_fields").put("operator", "and");
                match.putArray("fields").add("title^2").add("description");
            }
            for (var filter :
                    List.of(
                            new Object[] {"category", query.category()},
                            new Object[] {"condition", query.condition()},
                            new Object[] {"status", query.status()}))
                if (filter[1] != null)
                    filters.addObject()
                            .putObject("term")
                            .put((String) filter[0], filter[1].toString());
            if (query.minPriceCents() != null || query.maxPriceCents() != null) {
                var price = filters.addObject().putObject("range").putObject("priceCents");
                if (query.minPriceCents() != null) price.put("gte", query.minPriceCents());
                if (query.maxPriceCents() != null) price.put("lte", query.maxPriceCents());
            }
            if (origin != null) {
                filters.addObject().putObject("exists").put("field", "location");
                if (query.radiusKm() != null) {
                    var geo = filters.addObject().putObject("geo_distance");
                    geo.put("distance", query.radiusKm() + "km");
                    geo.set("location", json.valueToTree(origin));
                }
            }
            var sorts = body.putArray("sort");
            switch (query.sort()) {
                case RELEVANCE -> sorts.addObject().putObject("_score").put("order", "desc");
                case NEWEST -> sorts.addObject().putObject("createdAt").put("order", "desc");
                case DISTANCE -> {
                    var geo = sorts.addObject().putObject("_geo_distance");
                    geo.set("location", json.valueToTree(origin));
                    geo.put("order", "asc").put("unit", "km").put("distance_type", "arc");
                }
            }
            sorts.addObject().putObject("id").put("order", "asc");
            if (cursor != null) body.set("search_after", json.valueToTree(cursor.after()));
            try {
                var response =
                        es.search(s -> s.withJson(new StringReader(body.toString())), Map.class);
                if (response.pitId() != null) acquiredPit = response.pitId();
                var hits = response.hits().hits();
                boolean more = hits.size() > query.size();
                var selected = hits.subList(0, Math.min(hits.size(), query.size()));
                List<SearchPage.Item> items = new ArrayList<>();
                for (var hit : selected)
                    items.add(json.convertValue(hit.source(), Snapshot.class).item(origin));
                String latest = response.pitId() == null ? pit : response.pitId();
                String next = null;
                if (more) {
                    var values = selected.getLast().sort().stream().map(this::sortValue).toList();
                    next =
                            cursors.encode(
                                    new CursorCodec.Cursor(
                                            "es", latest, expires, cursors.hash(query), values));
                } else {
                    es.closePointInTime(p -> p.id(latest));
                }
                return new SearchPage(items, next, more ? Instant.ofEpochMilli(expires) : null);
            } catch (org.elasticsearch.client.ResponseException exception) {
                if (exception.getResponse().getStatusLine().getStatusCode() == 404
                        && cursor != null)
                    throw new BusinessException(
                            ErrorCode.VALIDATION_FAILED,
                            "Cursor PIT is no longer available; restart search.");
                throw exception;
            } catch (ElasticsearchException exception) {
                if (exception.status() == 404 && cursor != null)
                    throw new BusinessException(
                            ErrorCode.VALIDATION_FAILED,
                            "Cursor PIT is no longer available; restart search.");
                throw exception;
            }
        } catch (IOException | RuntimeException exception) {
            // A failed first page gives the caller no cursor to reuse or release.
            if (cursor == null) {
                String toClose = acquiredPit;
                try {
                    es.closePointInTime(p -> p.id(toClose));
                } catch (IOException | RuntimeException cleanup) {
                    exception.addSuppressed(cleanup);
                }
            }
            throw exception;
        }
    }

    private JsonNode sortValue(FieldValue value) {
        if (value.isString()) return TextNode.valueOf(value.stringValue());
        if (value.isLong()) return LongNode.valueOf(value.longValue());
        return DoubleNode.valueOf(value.doubleValue());
    }
}
