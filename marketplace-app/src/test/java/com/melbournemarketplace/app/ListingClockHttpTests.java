package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ListingClockHttpTests extends DraftHttpSupport {
    private final UUID root = UUID.randomUUID();
    private final UUID leaf = UUID.randomUUID();
    private final UUID suburb = UUID.randomUUID();

    @BeforeEach
    void catalog() {
        jdbc.update("INSERT INTO suburbs VALUES (?,?,'Test','0300','1',0,0)", suburb, suburb.toString());
        var sql = "INSERT INTO categories(id,parent_id,code,name_en,name_zh) VALUES (?,?,?,'T','T')";
        jdbc.update(sql, root, null, root.toString());
        jdbc.update(sql, leaf, root, leaf.toString());
    }

    private ObjectNode valid() {
        var draft = json.createObjectNode().put("title", "Desk").put("description", "Oak")
                .put("categoryId", leaf.toString()).put("suburbId", suburb.toString())
                .put("priceMode", "FIXED").put("priceCents", 100)
                .put("appearance", "LIKE_NEW").put("functionStatus", "WORKING");
        draft.putArray("deliveryModes").add("PICKUP");
        draft.putArray("photoIds").add(photo(owner).toString());
        return draft;
    }

    private UUID draft(ObjectNode body) throws Exception {
        return UUID.fromString(created(body.toString(), UUID.randomUUID().toString()).get("listingId").asText());
    }

    private HttpResponse<String> send(String token, UUID id, String action, String body, String... keys) throws Exception {
        var uri = URI.create("http://localhost:" + port + "/api/v1/listings/" + id + "/" + action);
        var request = HttpRequest.newBuilder(uri).header("X-User-Id", owner.toString())
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        if (token != null) request.header("Authorization", "Bearer " + token);
        for (var header : keys) request.header("Idempotency-Key", header);
        return api.send(request);
    }

    private HttpResponse<String> command(UUID id, String action, long version, String requestKey) throws Exception {
        return send(access, id, action, "{\"expectedReadVersion\":" + version + "}", requestKey);
    }

    private JsonNode success(UUID id, String action, long version, String requestKey) throws Exception {
        var result = api.expect(command(id, action, version, requestKey), 200);
        assertThat(result.size()).isEqualTo(5);
        assertThat(result.required("listingId").asText()).isEqualTo(id.toString());
        assertThat(result.required("status").asText()).isEqualTo("AVAILABLE");
        assertThat(result.required("readVersion").asLong()).isEqualTo(version + 1);
        assertThat(result.required("contentVersion").asLong()).isOne();
        Instant.parse(result.required("expiresAt").asText());
        return result;
    }

    private void counts(UUID id, int transitions) {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM listing_versions WHERE listing_id=?", Integer.class, id)).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id=?", Integer.class, id))
                .isEqualTo(2 * transitions);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reminder_jobs WHERE subject_id=?", Integer.class, id))
                .isEqualTo(transitions);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM idempotency_keys WHERE resource_id=? AND operation IN ('publish','renew')
                    AND response_code=200 AND status='COMPLETED'
                """, Integer.class, id)).isEqualTo(transitions);
    }

    @Test
    void publishAndRenewKeepContentAndPublicationTimeAndReplayOriginalResults() throws Exception {
        var id = draft(valid());
        var first = success(id, "publish", 1, key);
        var published = jdbc.queryForObject("SELECT published_at FROM listings WHERE id=?", Timestamp.class, id);
        assertThat(Instant.parse(first.get("expiresAt").asText())).isEqualTo(published.toInstant().plus(Duration.ofDays(30)));
        var second = success(id, "renew", 2, key);
        assertThat(Instant.parse(second.get("expiresAt").asText())).isAfter(Instant.parse(first.get("expiresAt").asText()));
        assertThat(success(id, "publish", 1, key)).isEqualTo(first);
        assertThat(success(id, "renew", 2, key)).isEqualTo(second);
        assertThat(jdbc.queryForObject("""
                SELECT published_at=? AND content_version=1 AND read_version=3 AND expiry_generation=3
                    AND expires_at=updated_at+interval '720 hours' AND expires_at=? AND offline_reason IS NULL
                FROM listings WHERE id=?
                """, Boolean.class, published, Timestamp.from(Instant.parse(second.get("expiresAt").asText())), id)).isTrue();
        assertThat(jdbc.queryForList("SELECT status FROM reminder_jobs WHERE subject_id=? ORDER BY generation",
                String.class, id)).containsExactly("SKIPPED", "PENDING");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM reminder_jobs j JOIN outbox o ON o.aggregate_id=j.subject_id
                  AND o.aggregate_version=j.generation AND o.event_type='ReminderDue'
                WHERE j.subject_id=? AND j.subject_type='LISTING' AND j.node='LISTING_LAST_3D'
                  AND j.due_at=j.valid_until-interval '72 hours' AND j.due_at=o.deliver_at
                  AND j.due_at=o.next_attempt_at AND o.status='PENDING' AND o.correlation_id='auth-test'
                  AND o.payload=jsonb_build_object('subjectId',j.subject_id,'subjectType','LISTING',
                      'node',j.node,'generation',j.generation,'dueAt',j.due_at,'validUntil',j.valid_until)
                """, Integer.class, id)).isEqualTo(2);
        assertThat(jdbc.queryForList("""
                SELECT event_type FROM outbox WHERE aggregate_id=? AND deliver_at IS NULL
                AND (payload->>'readVersion')::bigint=aggregate_version ORDER BY aggregate_version
                """, String.class, id)).containsExactly("ListingChanged", "ListingRenewed");
        counts(id, 2);
    }

    @Test
    void validateTheLockedCurrentVersionAndAllThreePriceModes() throws Exception {
        for (var name : List.of("title", "description", "categoryId", "suburbId", "appearance", "functionStatus",
                "deliveryModes", "photoIds", "priceCents", "priceMode")) {
            var body = valid();
            body.remove(name);
            invalid(draft(body));
        }
        for (var status : List.of("PARTIAL", "NOT_WORKING")) {
            var body = valid().put("functionStatus", status);
            invalid(draft(body));
            success(draft(body.put("functionNote", "Needs repair")), "publish", 1, status);
        }
        var free = valid().put("priceMode", "FREE").put("priceCents", 0);
        for (int n = 1; n < 9; n++) free.withArray("photoIds").add(photo(owner).toString());
        success(draft(free), "publish", 1, "free");
        success(draft(valid().put("priceMode", "NEGOTIABLE")), "publish", 1, "negotiable");
    }

    private void invalid(UUID id) throws Exception {
        error(command(id, "publish", 1, UUID.randomUUID().toString()), 422, "VALIDATION_FAILED", false);
        counts(id, 0);
    }

    @Test
    void disabledCatalogAndDamagedOrSupersededImagesBlockPublication() throws Exception {
        var id = draft(valid());
        for (var category : List.of(root, leaf)) {
            jdbc.update("UPDATE categories SET enabled=false WHERE id=?", category);
            invalid(id);
            jdbc.update("UPDATE categories SET enabled=true WHERE id=?", category);
        }
        var photo = jdbc.queryForObject("SELECT photo_id FROM listing_version_images WHERE listing_id=?", UUID.class, id);
        jdbc.update("UPDATE photos SET image_status='DELETING' WHERE id=?", photo);
        invalid(id);
        jdbc.update("UPDATE photos SET image_status='READY',thumb_status='UPLOADING' WHERE id=?", photo);
        invalid(id);
        var other = UUID.fromString(new AuthHttp(port, json).register().get("userId").asText());
        jdbc.update("UPDATE photos SET thumb_status='READY',owner_id=? WHERE id=?", other, photo);
        invalid(id);
        jdbc.update("UPDATE photos SET owner_id=? WHERE id=?", owner, photo);
        jdbc.update("UPDATE listing_version_images SET position=2 WHERE listing_id=?", id);
        invalid(id);
        jdbc.update("UPDATE listing_version_images SET position=1, superseded_at=now() WHERE listing_id=?", id);
        invalid(id);
    }

    @Test
    void commandsRequireExactBodyAndOwnerAndConflictByKeyOrReadVersion() throws Exception {
        var id = draft(valid());
        var other = new AuthHttp(port, json);
        other.register();
        var token = other.expect(other.login(), 200).get("accessToken").asText();
        var body = "{\"expectedReadVersion\":1}";
        for (var action : List.of("publish", "renew")) {
            api.expect(send(null, id, action, body, key), 401);
            error(send(token, id, action, body, key), 404, "NOT_FOUND", false);
            error(send(access, UUID.randomUUID(), action, body, key), 404, "NOT_FOUND", false);
            error(send(access, id, action, body), 400, "BAD_REQUEST", false);
            error(send(access, id, action, body, key, key), 400, "BAD_REQUEST", false);
            for (var bad : List.of("{}", "[]", "{\"expectedReadVersion\":null}", "{\"expectedReadVersion\":1.5}",
                    "{\"expectedReadVersion\":1,\"extra\":true}", "{\"expectedContentVersion\":1}")) {
                error(send(access, id, action, bad, key), 400, "BAD_REQUEST", false);
            }
            error(command(id, action, 0, key), 422, "VALIDATION_FAILED", false);
            error(command(id, action, 9, "stale-" + action), 409, "STALE_VERSION", false);
        }
        error(command(id, "renew", 1, "early"), 409, "LISTING_NOT_RENEWABLE", false);
        success(id, "publish", 1, key);
        error(command(id, "publish", 2, key), 409, "IDEMPOTENCY_KEY_REUSED", false);
        error(command(draft(valid()), "publish", 1, key), 409, "IDEMPOTENCY_KEY_REUSED", false);
        error(command(id, "publish", 2, "again"), 409, "LISTING_NOT_PUBLISHABLE", false);
        error(command(id, "renew", 1, "old"), 409, "STALE_VERSION", false);
        counts(id, 1);
    }
}
