package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class NotificationHttpTests extends DraftHttpSupport {
    private static final List<String> TYPES = List.of("N01", "N02", "N03", "N04", "N05", "N06", "N07", "N08",
            "RESERVATION_LAST_2H", "N10", "N11", "N12", "N13", "RESERVED_DAY_3", "RESERVED_DAY_7", "N16",
            "COMPLETION_LAST_24H", "N18", "N19", "LISTING_LAST_3D", "N21", "N22", "N23", "N24", "N25");
    private final UUID subject = UUID.randomUUID();

    private UUID insert(String type) {
        var id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO notifications(id,user_id,event_id,subject_id,business_key,type,payload,created_at)
                VALUES (?,?,?,?,?,?,'{"message":"private-marker"}','2025-02-01 10:00:00.000001Z')
                """, id, owner, UUID.randomUUID(), subject, id.toString(), type);
        return id;
    }

    private HttpResponse<String> request(String token, String method, String path) throws Exception {
        var uri = URI.create("http://localhost:" + port + "/api/v1/" + path);
        var builder = HttpRequest.newBuilder(uri).header("X-User-Id", owner.toString());
        if (token != null) builder.header("Authorization", "Bearer " + token);
        return api.send(builder.method(method, HttpRequest.BodyPublishers.noBody()));
    }

    private JsonNode page(String query) throws Exception {
        var response = request(access, "GET", "notifications" + query);
        var page = api.expect(response, 200);
        assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        return page;
    }

    private String otherToken() throws Exception {
        var other = new AuthHttp(port, json);
        other.register();
        return other.expect(other.login(), 200).required("accessToken").asText();
    }

    @Test
    void historicalSummariesUseTheStoredTypeAndNeverExposePayloadOrMarkMessages() throws Exception {
        assertThat(page("").toString()).isEqualTo("{\"items\":[]}");
        TYPES.forEach(this::insert);
        assertThat(page("").required("items").size()).isEqualTo(20);
        var all = page("?limit=100");
        assertThat(all.size()).isOne();
        var types = new HashSet<String>();
        var summaries = new HashSet<String>();
        for (var item : all.required("items")) {
            assertThat(item.size()).isEqualTo(5);
            assertThat(item.required("subjectId").asText()).isEqualTo(subject.toString());
            assertThat(item.required("createdAt").asText()).isEqualTo("2025-02-01T10:00:00.000001Z");
            assertThat(item.required("summary").asText()).isNotBlank().doesNotContain("private-marker", "http", "@");
            types.add(item.required("type").asText());
            summaries.add(item.required("summary").asText());
        }
        assertThat(types).containsExactlyInAnyOrderElementsOf(TYPES);
        assertThat(summaries).hasSize(25);
        assertThat(page("?unread=true&limit=100")).isEqualTo(all);
        assertThat(page("?unread=false").required("items").size()).isZero();
    }

    @Test
    void onlyTheRecipientCanSeeOrMarkAnExistingNotice() throws Exception {
        String path = "notifications/" + insert("N01") + "/read";
        api.expect(request(null, "GET", "notifications"), 401);
        api.expect(request(null, "PUT", path), 401);
        var other = otherToken();
        assertThat(api.expect(request(other, "GET", "notifications"), 200).required("items").size()).isZero();
        var hidden = api.expect(request(other, "PUT", path), 404);
        assertThat(hidden).isEqualTo(api.expect(request(access, "PUT", "notifications/" + UUID.randomUUID() + "/read"), 404));
        assertThat(hidden.required("code").asText()).isEqualTo("NOT_FOUND");
        assertThat(page("?unread=true").required("items").size()).isOne();
        api.expect(request(access, "PUT", "notifications/invalid/read"), 400);
        api.expect(request(access, "PUT", path + "?userId=" + owner), 400);
    }

    @Test
    void repeatedReadsPreserveTheFirstDatabaseTimestampAndRowVersion() throws Exception {
        var id = insert("N10");
        var path = "notifications/" + id + "/read";
        try (var threads = Executors.newFixedThreadPool(2)) {
            var first = threads.submit(() -> request(access, "PUT", path));
            var second = threads.submit(() -> request(access, "PUT", path));
            for (var response : List.of(first.get(), second.get())) {
                assertThat(response.statusCode()).isEqualTo(204);
                assertThat(response.body()).isEmpty();
                assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
            }
        }
        var sql = "SELECT xmin::text FROM notifications WHERE id=?";
        var version = jdbc.queryForObject(sql, String.class, id);
        var read = page("?unread=false").required("items").required(0);
        var at = jdbc.queryForObject("SELECT read_at FROM notifications WHERE id=?", java.sql.Timestamp.class, id);
        assertThat(Instant.parse(read.required("readAt").asText())).isEqualTo(at.toInstant());
        assertThat(request(access, "PUT", path).statusCode()).isEqualTo(204);
        assertThat(page("?unread=true").required("items").size()).isZero();
        assertThat(page("").required("items").required(0)).isEqualTo(read);
        assertThat(jdbc.queryForObject(sql, String.class, id)).isEqualTo(version);
    }

    @Test
    void signedPaginationUsesTheFullTieBreakerAndBindsAllFilterStates() throws Exception {
        for (int i = 0; i < 3; i++) insert("N03");
        var ids = jdbc.queryForList("SELECT id::text FROM notifications WHERE user_id=? ORDER BY id DESC", String.class, owner);
        var start = page("?limit=1");
        assertThat(start.required("items").required(0).required("notificationId").asText()).isEqualTo(ids.getFirst());
        var cursor = start.required("nextCursor").asText();
        var tail = page("?limit=2&cursor=" + cursor);
        assertThat(tail.has("nextCursor")).isFalse();
        for (int i = 0; i < 2; i++) {
            assertThat(tail.required("items").required(i).required("notificationId").asText()).isEqualTo(ids.get(i + 1));
        }
        for (var bad : List.of("limit=0", "limit=101", "limit=3&limit=2", "unread=1", "unread=",
                "unread=true&unread=true", "userId=" + owner, "cursor=", "cursor=" + cursor + "x",
                "unread=true&cursor=" + cursor, "unread=false&cursor=" + cursor)) {
            api.expect(request(access, "GET", "notifications?" + bad), 400);
        }
        api.expect(request(otherToken(), "GET", "notifications?cursor=" + cursor), 400);
        api.expect(request(access, "GET", "trades/mine?cursor=" + cursor), 400);
    }

    @Test
    void failedCommitLeavesTheNotificationUnreadUntilRetry() throws Exception {
        var id = insert("N08");
        var path = "notifications/" + id + "/read";
        jdbc.execute("""
                CREATE FUNCTION fail_read() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    RAISE EXCEPTION 'Deferred read failure' USING ERRCODE='23514';
                END $$;
                CREATE CONSTRAINT TRIGGER fail_read AFTER UPDATE ON notifications
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
                WHEN (NEW.id = '%s') EXECUTE FUNCTION fail_read()
                """.formatted(id));
        try {
            error(request(access, "PUT", path), 503, "DEPENDENCY_UNAVAILABLE", true);
            assertThat(page("?unread=true").required("items").size()).isOne();
        } finally {
            jdbc.execute("DROP TRIGGER fail_read ON notifications; DROP FUNCTION fail_read()");
        }
        assertThat(request(access, "PUT", path).statusCode()).isEqualTo(204);
        assertThat(page("?unread=false").required("items").size()).isOne();
    }

    @Test
    void unreadContinuationSkipsNewerArrivalsAndNewlyReadItemsWithoutLosingOlderOnes() throws Exception {
        for (int i = 0; i < 3; i++) insert("N01");
        var ids = jdbc.queryForList("SELECT id::text FROM notifications WHERE user_id=? ORDER BY id DESC", String.class, owner);
        var cursor = page("?limit=1&unread=true").required("nextCursor").asText();
        var newest = insert("N02");
        jdbc.update("UPDATE notifications SET created_at=created_at+interval '1 microsecond' WHERE id=?", newest);
        assertThat(request(access, "PUT", "notifications/" + ids.get(1) + "/read").statusCode()).isEqualTo(204);
        var rest = page("?unread=true&cursor=" + cursor).required("items");
        assertThat(rest.size()).isOne();
        assertThat(rest.required(0).required("notificationId").asText()).isEqualTo(ids.getLast());
        assertThat(page("?unread=true").required("items").required(0).required("notificationId").asText())
                .isEqualTo(newest.toString());
    }
}
