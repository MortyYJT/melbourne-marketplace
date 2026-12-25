package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ListingPageTests extends DraftHttpSupport {
    private static final String MINE = "listings/mine";
    private static final String SAVED = "favorites";
    private String buyer;
    private UUID buyerId;

    @BeforeEach
    void buyer() throws Exception {
        var other = new AuthHttp(port, json);
        buyerId = UUID.fromString(other.register().get("userId").asText());
        buyer = other.expect(other.login(), 200).get("accessToken").asText();
    }

    private HttpResponse<String> call(String token, String method, String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/" + path))
                .header("X-User-Id", owner.toString()).method(method, HttpRequest.BodyPublishers.noBody());
        if (token != null) request.header("Authorization", "Bearer " + token);
        var response = api.send(request);
        assertThat(response.headers().allValues("Set-Cookie")).isEmpty();
        return response;
    }

    private JsonNode page(String token, String path) throws Exception {
        var response = call(token, "GET", path);
        var body = api.expect(response, 200);
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
        assertThat(body.get("items").isArray()).isTrue();
        assertThat(body.size()).isEqualTo(body.has("nextCursor") ? 2 : 1);
        return body;
    }

    private void save(String token, String method, UUID id) throws Exception {
        var response = call(token, method, SAVED + "/" + id);
        assertThat(response.statusCode()).isEqualTo(204);
        assertThat(response.body()).isEmpty();
    }

    private UUID draft() throws Exception {
        var result = created("{}", UUID.randomUUID().toString());
        return UUID.fromString(result.get("listingId").asText());
    }

    private UUID available() throws Exception {
        var id = draft();
        jdbc.update("""
                UPDATE listings SET status='AVAILABLE',published_at=now()-interval '1 day',
                    expires_at=now()+interval '1 day' WHERE id=?
                """, id);
        return id;
    }

    @Test
    void routesRequireTokensAndRejectBadParameters() throws Exception {
        var path = SAVED + "/" + draft();
        for (var route : List.of(MINE, SAVED)) {
            api.expect(call(null, "GET", route), 401);
            assertThat(page(buyer, route).get("items").isEmpty()).isTrue();
            for (var query : List.of("limit=0", "limit=101", "limit=1.5", "limit=", "limit=1&limit=2",
                    "cursor=", "cursor=bad", "cursor=a&cursor=b", "status=", "status=unknown",
                    "status=SOLD&status=DRAFT")) {
                error(call(buyer, "GET", route + "?" + query), 400, "BAD_REQUEST", false);
            }
        }
        for (var method : List.of("PUT", "DELETE")) api.expect(call(null, method, path), 401);
        error(call(buyer, "GET", SAVED + "?status=SOLD"), 400, "BAD_REQUEST", false);
        error(call(buyer, "PUT", path), 404, "NOT_FOUND", false);
        error(call(buyer, "PUT", SAVED + "/" + UUID.randomUUID()), 404, "NOT_FOUND", false);
        save(buyer, "DELETE", UUID.randomUUID());
    }

    @Test
    void savesOnceAndKeepsOnlyStatusAfterLossOfAccess() throws Exception {
        var id = available();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = pool.submit(() -> call(buyer, "PUT", SAVED + "/" + id));
            var b = pool.submit(() -> call(buyer, "PUT", SAVED + "/" + id));
            assertThat(a.get().statusCode()).isEqualTo(204);
            assertThat(b.get().statusCode()).isEqualTo(204);
        }
        var sql = "SELECT created_at FROM favorites WHERE user_id=? AND listing_id=?";
        var original = jdbc.queryForMap(sql, buyerId, id);
        save(buyer, "PUT", id);
        save(access, "DELETE", id);
        assertThat(page(access, SAVED).get("items").isEmpty()).isTrue();
        assertThat(page(buyer, SAVED).at("/items/0/contentVersion").asInt()).isOne();
        jdbc.update("UPDATE listings SET expires_at=clock_timestamp() WHERE id=?", id);
        save(buyer, "PUT", id);
        assertThat(jdbc.queryForMap(sql, buyerId, id)).isEqualTo(original);
        assertThat(page(buyer, SAVED)).isEqualTo(json.readTree("""
                {"items":[{"listingId":"%s","status":"OFFLINE"}]}
                """.formatted(id)));
        assertThat(page(access, MINE + "?status=AVAILABLE").get("items").isEmpty()).isTrue();
        assertThat(page(access, MINE + "?status=OFFLINE").at("/items/0/status").asText()).isEqualTo("OFFLINE");
        assertThat(jdbc.queryForObject("SELECT status FROM listings WHERE id=?", String.class, id)).isEqualTo("AVAILABLE");
        save(buyer, "DELETE", id);
        save(buyer, "DELETE", id);
        error(call(buyer, "PUT", SAVED + "/" + id), 404, "NOT_FOUND", false);
        assertThat(page(buyer, SAVED).get("items").size()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id=?", Integer.class, id)).isZero();
    }

    @Test
    void microsecondTiesContinueOnlyWithinTheOriginalUserRouteAndFilter() throws Exception {
        for (int i = 0; i < 5; i++) save(buyer, "PUT", available());
        jdbc.update("""
                UPDATE listings SET created_at='2026-01-01T00:00:00.123456Z' WHERE seller_id=?
                """, owner);
        jdbc.update("""
                UPDATE listings SET created_at=created_at+interval '1 microsecond' WHERE id=(
                    SELECT id FROM listings WHERE seller_id=? ORDER BY id LIMIT 1)
                """, owner);
        jdbc.update("UPDATE favorites SET created_at=l.created_at FROM listings l WHERE listing_id=l.id AND user_id=?", buyerId);
        var expected = jdbc.queryForList("""
                SELECT id::text FROM listings WHERE seller_id=? ORDER BY created_at DESC,listings.id DESC
                """, String.class, owner);
        for (var route : List.of(MINE, SAVED)) {
            var token = route.equals(MINE) ? access : buyer;
            var path = route + "?limit=2";
            var first = page(token, path);
            var cursor = first.required("nextCursor").asText();
            var second = page(token, path + "&cursor=" + cursor);
            var last = page(token, path + "&cursor=" + second.required("nextCursor").asText());
            assertThat(last.has("nextCursor")).isFalse();
            var ids = List.of(first, second, last).stream().flatMap(p -> p.get("items").valueStream())
                    .map(row -> row.get("listingId").asText()).toList();
            assertThat(ids).containsExactlyElementsOf(expected);
            assertThat(new HashSet<>(ids)).hasSize(5);
            error(call(route.equals(MINE) ? buyer : access, "GET", path + "&cursor=" + cursor), 400, "BAD_REQUEST", false);
            error(call(token, "GET", (route.equals(MINE) ? SAVED : MINE) + "?cursor=" + cursor), 400, "BAD_REQUEST", false);
            error(call(token, "GET", path + "&cursor=" + cursor + "a"), 400, "BAD_REQUEST", false);
            if (route.equals(MINE)) {
                error(call(token, "GET", path + "&status=AVAILABLE&cursor=" + cursor), 400, "BAD_REQUEST", false);
            }
        }
        assertThat(page(buyer, MINE).get("items").size()).isZero();
    }

    @Test
    void ownerSeesSparseDraftAndStatusOnlyFavoriteNeedsNoSigningConfiguration() throws Exception {
        var blank = draft();
        assertThat(page(access, MINE + "?status=DRAFT")).isEqualTo(json.readTree("""
                {"items":[{"listingId":"%s","status":"DRAFT","contentVersion":1,"readVersion":1}]}
                """.formatted(blank)));
        var id = available();
        save(buyer, "PUT", id);
        jdbc.update("INSERT INTO listing_version_images VALUES (?,1,?,1,NULL)", id, photo(owner));
        error(call(buyer, "GET", SAVED), 503, "DEPENDENCY_UNAVAILABLE", true);
        jdbc.update("UPDATE listings SET status='SOLD',sale_source='MANUAL',expires_at=NULL WHERE id=?", id);
        assertThat(page(buyer, SAVED)).isEqualTo(json.readTree("""
                {"items":[{"listingId":"%s","status":"SOLD"}]}
                """.formatted(id)));
        error(call(access, "GET", MINE + "?status=SOLD"), 503, "DEPENDENCY_UNAVAILABLE", true);
    }

    @Test
    void defaultLimitAndMaximumUseLookaheadWithoutReturningTheExtraItem() throws Exception {
        jdbc.update("""
                WITH drafts AS (
                    INSERT INTO listings(id,seller_id,status)
                    SELECT gen_random_uuid(),?,'DRAFT' FROM generate_series(1,101) RETURNING id
                )
                INSERT INTO listing_versions(listing_id,version_no) SELECT id,1 FROM drafts
                """, owner);
        assertThat(page(access, MINE).get("items").size()).isEqualTo(20);
        var first = page(access, MINE + "?status=DRAFT&limit=100");
        assertThat(first.get("items").size()).isEqualTo(100);
        var last = page(access, MINE + "?limit=1&status=DRAFT&cursor=" + first.required("nextCursor").asText());
        assertThat(last.get("items").size()).isOne();
        assertThat(last.has("nextCursor")).isFalse();
    }
}
