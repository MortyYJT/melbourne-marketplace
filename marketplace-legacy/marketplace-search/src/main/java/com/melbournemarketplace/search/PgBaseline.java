package com.melbournemarketplace.search;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.*;

/** Experiment-only FTS/keyset baseline: immutable fixtures, not an ES PIT fallback. */
@Service
@Profile("pg-baseline")
class PgBaseline {
    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final CursorCodec cursors;
    private final Centroids centroids;
    private final ObjectMapper json;

    PgBaseline(
            NamedParameterJdbcTemplate baselineJdbc,
            TransactionTemplate baselineTransaction,
            CursorCodec cursors,
            Centroids centroids,
            ObjectMapper json) {
        this.jdbc = baselineJdbc;
        this.transaction = baselineTransaction;
        this.cursors = cursors;
        this.centroids = centroids;
        this.json = json;
    }

    private record Row(SearchPage.Item item, Object rank) {}

    /** The exact SQL and named parameters that search() executes; experiments EXPLAIN it. */
    record Statement(String sql, Map<String, Object> params, CursorCodec.Cursor cursor) {}

    Statement statement(SearchQuery query) {
        var origin = centroids.origin(query);
        var cursor = query.cursor() == null ? null : cursors.decode(query, "pg");
        Map<String, Object> params = new HashMap<>();
        params.put("q", query.q() == null ? "" : query.q());
        params.put("size", query.size() + 1);
        StringBuilder where =
                new StringBuilder("NOT l.archived AND l.status IN ('AVAILABLE','RESERVED','SOLD')");
        for (var pair :
                List.of(
                        new Object[] {"category", query.category()},
                        new Object[] {"condition", query.condition()},
                        new Object[] {"status", query.status()})) {
            if (pair[1] != null) {
                where.append(" AND l.").append(pair[0]).append("=:").append(pair[0]);
                params.put(pair[0].toString(), pair[1].toString());
            }
        }
        if (query.minPriceCents() != null) {
            where.append(" AND l.price_cents>=:min");
            params.put("min", query.minPriceCents());
        }
        if (query.maxPriceCents() != null) {
            where.append(" AND l.price_cents<=:max");
            params.put("max", query.maxPriceCents());
        }
        if (query.q() != null)
            where.append(
                    " AND to_tsvector('english',l.title || ' ' || l.description) @@"
                        + " plainto_tsquery('english',:q)");
        String distance = "NULL::double precision";
        if (origin != null) {
            where.append(" AND c.suburb IS NOT NULL");
            params.put("lat", origin.lat());
            params.put("lon", origin.lon());
            distance =
                    "6371.0087714*acos(least(1.0,greatest(-1.0,sin(radians(c.lat))*sin(radians(:lat))+cos(radians(c.lat))*cos(radians(:lat))*cos(radians(c.lon-:lon)))))";
        }
        String rank =
                switch (query.sort()) {
                    case NEWEST -> "l.created_at";
                    case DISTANCE -> distance;
                    case RELEVANCE ->
                            "ts_rank_cd(setweight(to_tsvector('english',l.title),'A') ||"
                                + " setweight(to_tsvector('english',l.description),'B'),plainto_tsquery('english',:q))::double"
                                + " precision";
                };
        String order = query.sort() == SearchQuery.Sort.DISTANCE ? "ASC" : "DESC";
        String outer = " WHERE true";
        if (query.radiusKm() != null) {
            outer += " AND distance<=:radius";
            params.put("radius", query.radiusKm());
        }
        if (cursor != null) {
            outer +=
                    " AND (rank "
                            + (order.equals("ASC") ? ">" : "<")
                            + " :after OR (rank=:after AND id>:id))";
            params.put(
                    "after",
                    query.sort() == SearchQuery.Sort.NEWEST
                            ? java.sql.Timestamp.from(Instant.parse(cursor.after().get(0).asText()))
                            : cursor.after().get(0).asDouble());
            params.put("id", UUID.fromString(cursor.after().get(1).asText()));
        }
        String sql =
                "SELECT * FROM (SELECT l.*, "
                        + distance
                        + " AS distance,"
                        + rank
                        + " AS rank FROM listings l LEFT JOIN baseline_suburb_centroids c ON"
                        + " lower(l.suburb)=lower(c.suburb) WHERE "
                        + where
                        + ") matches"
                        + outer
                        + " ORDER BY rank "
                        + order
                        + ",id ASC LIMIT :size";
        return new Statement(sql, params, cursor);
    }

    SearchPage search(SearchQuery query) {
        var statement = statement(query);
        var cursor = statement.cursor();
        var rows =
                transaction.execute(
                        status ->
                                jdbc.query(
                                        statement.sql(),
                                        statement.params(),
                                        (rs, n) -> {
                                            Double km = (Double) rs.getObject("distance");
                                            var item =
                                                    new SearchPage.Item(
                                                            rs.getString("id"),
                                                            rs.getString("seller_id"),
                                                            rs.getString("title"),
                                                            rs.getString("description"),
                                                            rs.getString("category"),
                                                            rs.getString("condition"),
                                                            rs.getString("status"),
                                                            rs.getString("suburb"),
                                                            rs.getLong("price_cents"),
                                                            Arrays.asList(
                                                                    (String[])
                                                                            rs.getArray(
                                                                                            "image_refs")
                                                                                    .getArray()),
                                                            rs.getTimestamp("created_at")
                                                                    .toInstant(),
                                                            rs.getTimestamp("updated_at")
                                                                    .toInstant(),
                                                            km == null
                                                                    ? null
                                                                    : Math.round(km * 10) / 10.0);
                                            Object value =
                                                    query.sort() == SearchQuery.Sort.NEWEST
                                                            ? rs.getTimestamp("created_at")
                                                                    .toInstant()
                                                                    .toString()
                                                            : rs.getDouble("rank");
                                            return new Row(item, value);
                                        }));
        boolean more = rows.size() > query.size();
        var selected = rows.subList(0, Math.min(rows.size(), query.size()));
        long expiry =
                cursor == null ? Instant.now().plusSeconds(60).toEpochMilli() : cursor.expires();
        String next =
                more
                        ? cursors.encode(
                                new CursorCodec.Cursor(
                                        "pg",
                                        "",
                                        expiry,
                                        cursors.hash(query),
                                        List.of(
                                                json.valueToTree(selected.getLast().rank()),
                                                json.valueToTree(selected.getLast().item().id()))))
                        : null;
        return new SearchPage(
                selected.stream().map(Row::item).toList(),
                next,
                more ? Instant.ofEpochMilli(expiry) : null);
    }
}
