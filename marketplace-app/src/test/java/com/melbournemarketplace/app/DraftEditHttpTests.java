package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "marketplace.photos.history-days=61")
class DraftEditHttpTests extends DraftHttpSupport {
    private static final String FIRST = "{\"expectedContentVersion\":1}";
    private static final String EDIT = "{\"expectedContentVersion\":1,\"title\":\"Desk\"}";

    private UUID listing(String body) throws Exception {
        return UUID.fromString(created(body, UUID.randomUUID().toString()).get("listingId").asText());
    }

    private HttpResponse<String> patch(String token, UUID id, String body, String... keys) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/listings/" + id))
                .header("X-User-Id", owner.toString()).header("Content-Type", "application/json")
                .method("PATCH", HttpRequest.BodyPublishers.ofString(body));
        if (token != null) request.header("Authorization", "Bearer " + token);
        for (var header : keys) request.header("Idempotency-Key", header);
        return api.send(request);
    }

    private JsonNode edit(UUID id, String body, String requestKey) throws Exception {
        return api.expect(patch(access, id, body, requestKey), 200);
    }

    private void counts(UUID id, int versions, int events) {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM listing_versions WHERE listing_id=?",
                Integer.class, id)).isEqualTo(versions);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id=?",
                Integer.class, id)).isEqualTo(events);
    }

    @Test
    void sparseEditAdvancesBothPointersOnceAndKeepsTheFirstResultAfterFurtherChanges() throws Exception {
        var id = listing("""
                {"title":"Old","priceMode":"FIXED","priceCents":199,"model":"A1","deliveryModes":["PICKUP"]}
                """);
        var first = edit(id, EDIT, key);
        assertThat(first).isEqualTo(json.readTree("""
                {"listingId":"%s","status":"DRAFT","readVersion":2,"contentVersion":2}
                """.formatted(id)));
        assertThat(jdbc.queryForList("""
                SELECT title FROM listing_versions WHERE listing_id=? AND price_mode='FIXED' AND price_cents=199
                AND model='A1' AND delivery_modes=ARRAY['PICKUP'] ORDER BY version_no
                """, String.class, id)).containsExactly("Old", "Desk");
        error(patch(access, id, EDIT, "stale"), 409, "STALE_VERSION", false);
        edit(id, "{\"expectedContentVersion\":2,\"priceCents\":300}", "price");
        assertThat(edit(id, "{\"title\":\"  Desk  \",\"expectedContentVersion\":1}", key)).isEqualTo(first);
        error(patch(access, id, EDIT.replace(":1", ":2"), key), 409, "IDEMPOTENCY_KEY_REUSED", false);
        error(patch(access, listing("{}"), EDIT, key), 409, "IDEMPOTENCY_KEY_REUSED", false);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM idempotency_keys WHERE operation='editListing' AND user_id=? AND request_key=?
                    AND status='COMPLETED' AND resource_id=? AND response_code=200 AND response_body=?::jsonb
                """, Integer.class, owner, key, id, first.toString())).isOne();
        counts(id, 3, 2);
    }

    @Test
    void aNormalizedNoOpKeepsBothPointersAndDistinguishesEmptyArraysFromOmission() throws Exception {
        var initial = created("{\"title\":\"Desk\"}", key);
        var id = UUID.fromString(initial.get("listingId").asText());
        var before = jdbc.queryForMap("SELECT * FROM listings WHERE id=?", id);
        assertThat(edit(id, EDIT.replace("Desk", " Desk "), key)).isEqualTo(initial);
        assertThat(edit(id, FIRST, "unchanged")).isEqualTo(initial);
        for (var field : List.of("photoIds", "deliveryModes")) {
            var empty = "{\"expectedContentVersion\":1,\"" + field + "\":[]}";
            error(patch(access, id, empty, "unchanged"), 409, "IDEMPOTENCY_KEY_REUSED", false);
            assertThat(edit(id, empty, field)).isEqualTo(initial);
        }
        assertThat(jdbc.queryForMap("SELECT * FROM listings WHERE id=?", id)).isEqualTo(before);
        counts(id, 1, 0);
    }

    @Test
    void onlyTheOwnerCanClaimOrReplayAndStateIsCheckedUnderTheListingLock() throws Exception {
        var id = listing("{}");
        var other = new AuthHttp(port, json);
        other.register();
        var token = other.expect(other.login(), 200).get("accessToken").asText();
        api.expect(patch(null, id, EDIT, key), 401);
        error(patch(token, id, EDIT, key), 404, "NOT_FOUND", false);
        error(patch(access, UUID.randomUUID(), EDIT, key), 404, "NOT_FOUND", false);
        var first = edit(id, EDIT, key);
        error(patch(token, id, EDIT, key), 404, "NOT_FOUND", false);
        jdbc.update("UPDATE listings SET status='SOLD', sale_source='MANUAL' WHERE id=?", id);
        assertThat(edit(id, EDIT, key)).isEqualTo(first);
        error(patch(access, id, "{\"expectedContentVersion\":2}", "sold"), 409, "LISTING_NOT_EDITABLE", false);
        jdbc.update("UPDATE listings SET status='AVAILABLE', sale_source=NULL, published_at=now(), "
                + "expires_at=now()+interval '1 day' WHERE id=?", id);
        error(patch(access, id, "{\"expectedContentVersion\":2}", "live"), 409, "LISTING_NOT_EDITABLE", false);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM idempotency_keys WHERE operation='editListing' "
                + "AND request_key=? AND user_id<>?", Integer.class, key, owner)).isZero();
        counts(id, 2, 1);
    }

    @Test
    void strictFieldsAndPricePairAreCheckedOnTheMergedContent() throws Exception {
        var id = listing("{\"priceMode\":\"FREE\",\"priceCents\":0}");
        error(patch(access, id, EDIT), 400, "BAD_REQUEST", false);
        error(patch(access, id, EDIT, key, key), 400, "BAD_REQUEST", false);
        for (var body : List.of("{}", "[]", "{\"expectedContentVersion\":null}", "{\"expectedContentVersion\":1.0}",
                "{\"expectedContentVersion\":\"1\"}", "{\"expectedContentVersion\":1,\"priceMode\":null}",
                "{\"expectedContentVersion\":1,\"photoIds\":null}", "{\"expectedContentVersion\":1,\"status\":\"DRAFT\"}")) {
            error(patch(access, id, body, key), 400, "BAD_REQUEST", false);
        }
        for (var body : List.of("{\"expectedContentVersion\":0}", "{\"expectedContentVersion\":9223372036854775808}",
                "{\"expectedContentVersion\":1,\"priceCents\":100}", "{\"expectedContentVersion\":1,\"priceMode\":\"FIXED\"}",
                "{\"expectedContentVersion\":1,\"categoryId\":\"" + UUID.randomUUID() + "\"}")) {
            error(patch(access, id, body, UUID.randomUUID().toString()), 422, "VALIDATION_FAILED", false);
        }
        counts(id, 1, 0);
    }

    private String images(long version, List<UUID> ids) throws Exception {
        return json.writeValueAsString(Map.of("expectedContentVersion", version, "photoIds", ids));
    }

    private List<UUID> links(UUID id, long version) {
        return jdbc.queryForList("""
                SELECT photo_id FROM listing_version_images WHERE listing_id=? AND version_no=? ORDER BY position
                """, UUID.class, id, version);
    }

    @Test
    void offlinePriceChangeKeepsLifecycleCopiesImagesAndRecordsTheReadVersionInTheOutbox() throws Exception {
        var photos = List.of(photo(owner), photo(owner));
        var id = listing(json.writeValueAsString(Map.of("photoIds", photos, "priceCents", 100)));
        jdbc.update("""
                UPDATE listings SET status='OFFLINE', offline_reason='EXPIRED', published_at=now(),
                  expiry_generation=5, read_version=9 WHERE id=?
                """, id);
        var before = jdbc.queryForMap("SELECT published_at,offline_reason,expiry_generation FROM listings WHERE id=?", id);
        var body = "{\"priceCents\":200,\"expectedContentVersion\":1}";
        var result = edit(id, body, key);
        assertThat(result).isEqualTo(json.readTree("""
                {"listingId":"%s","status":"OFFLINE","contentVersion":2,"readVersion":10}
                """.formatted(id)));
        assertThat(edit(id, body, key)).isEqualTo(result);
        assertThat(jdbc.queryForMap("""
                SELECT published_at,offline_reason,expiry_generation FROM listings WHERE id=?
                    AND status='OFFLINE' AND content_version=2 AND read_version=10
                """, id)).isEqualTo(before);
        assertThat(links(id, 1)).isEqualTo(photos);
        assertThat(links(id, 2)).isEqualTo(photos);
        assertThat(jdbc.queryForObject("""
                SELECT event_type='ListingChanged' AND aggregate_type='LISTING' AND schema_version=1
                  AND aggregate_version=10 AND status='PENDING' AND attempts=0 AND sent_at IS NULL
                  AND occurred_at<=clock_timestamp() AND correlation_id='auth-test'
                  AND payload=jsonb_build_object('listingId',aggregate_id,'contentVersion',2,'readVersion',10,
                      'expiryGeneration',5,'reason','CONTENT_EDITED')
                FROM outbox WHERE aggregate_id=?
                """, Boolean.class, id)).isTrue();
        counts(id, 2, 1);
    }

    @Test
    void replacementsPreserveHistoricalOrderAndClocksWhileProtectingEveryCurrentUse() throws Exception {
        var a = photo(owner);
        var b = photo(owner);
        var id = listing(json.writeValueAsString(Map.of("photoIds", List.of(a, b))));
        var shared = listing(json.writeValueAsString(Map.of("photoIds", List.of(a))));
        edit(id, images(1, List.of(b, a)), key);
        error(patch(access, id, images(1, List.of(a, b)), key), 409, "IDEMPOTENCY_KEY_REUSED", false);
        var first = jdbc.queryForList("""
                SELECT superseded_at FROM listing_version_images WHERE listing_id=? AND version_no=1 ORDER BY position
                """, java.sql.Timestamp.class, id);
        assertThat(first).hasSize(2).doesNotContainNull();
        edit(id, images(2, List.of()), "clear");
        assertThat(links(id, 1)).containsExactly(a, b);
        assertThat(links(id, 2)).containsExactly(b, a);
        assertThat(links(id, 3)).isEmpty();
        assertThat(links(shared, 1)).containsExactly(a);
        assertThat(jdbc.queryForObject("""
                SELECT image_cleanup_at IS NULL AND thumb_cleanup_at IS NULL FROM photos WHERE id=?
                """, Boolean.class, a)).isTrue();
        assertThat(jdbc.queryForObject("""
                SELECT image_cleanup_at>=superseded_at+interval '61 days'
                    AND thumb_cleanup_at>=superseded_at+interval '61 days'
                FROM photos JOIN listing_version_images ON photo_id=id WHERE listing_id=? AND version_no=2 AND id=?
                """, Boolean.class, id, b)).isTrue();
        edit(id, images(3, List.of(b)), "reuse");
        assertThat(jdbc.queryForList("""
                SELECT superseded_at FROM listing_version_images WHERE listing_id=? AND version_no=1 ORDER BY position
                """, java.sql.Timestamp.class, id)).isEqualTo(first);
        assertThat(jdbc.queryForObject("""
                SELECT image_cleanup_at IS NULL AND thumb_cleanup_at IS NULL AND superseded_at IS NULL
                FROM photos JOIN listing_version_images ON photo_id=id WHERE listing_id=? AND version_no=4 AND id=?
                """, Boolean.class, id, b)).isTrue();
        counts(id, 4, 3);
    }

    @Test
    void deniedImagesNeverSupersedeExistingLinks() throws Exception {
        var good = photo(owner);
        var bad = photo(owner);
        var peer = UUID.fromString(new AuthHttp(port, json).register().get("userId").asText());
        var id = listing(json.writeValueAsString(Map.of("photoIds", List.of(good))));
        jdbc.update("UPDATE photos SET image_status='DELETING' WHERE id=?", bad);
        for (var ids : List.of(List.of(good, good), List.of(bad), List.of(photo(peer)), List.of(UUID.randomUUID()))) {
            error(patch(access, id, images(1, ids), UUID.randomUUID().toString()), 422, "VALIDATION_FAILED", false);
        }
        jdbc.update("UPDATE photos SET thumb_status='DELETING' WHERE id=?", good);
        error(patch(access, id, EDIT, key), 422, "VALIDATION_FAILED", false);
        assertThat(jdbc.queryForObject("SELECT superseded_at IS NULL FROM listing_version_images WHERE listing_id=?",
                Boolean.class, id)).isTrue();
        counts(id, 1, 0);
    }

    @Test
    void anExpiredOrReplacedClaimCannotWriteOrReleaseAnotherHoldersLease() throws Exception {
        var id = listing("{}");
        var patch = DraftRequest.patch(json.readTree(EDIT));
        var target = new ListingCommands.Target(id, 1, "first");
        var old = commands.claim(owner, key, patch.fields(), target);
        error(patch(access, id, EDIT, key), 409, "REQUEST_IN_PROGRESS", true);
        jdbc.update("UPDATE idempotency_keys SET lease_until=clock_timestamp() WHERE claim_token=?", old.token());
        var next = commands.claim(owner, key, patch.fields(), new ListingCommands.Target(id, 1, "second"));
        assertThatThrownBy(() -> commands.execute(old)).isInstanceOf(CommandClaims.Conflict.class);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM idempotency_keys WHERE user_id=? AND operation='editListing'
                    AND request_key=? AND claim_token=? AND lease_until>clock_timestamp()
                """, Integer.class, owner, key, next.token())).isOne();
        counts(id, 1, 0);
        commands.execute(next);
        assertThatThrownBy(() -> commands.execute(old)).isInstanceOf(CommandClaims.Conflict.class);
        assertThat(edit(id, EDIT, key).get("contentVersion").longValue()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT correlation_id FROM outbox WHERE aggregate_id=?",
                String.class, id)).isEqualTo("second");
        counts(id, 2, 1);
    }

    @Test
    void changesOfOwnershipAreCheckedAtExecutionAndBeforeReplay() throws Exception {
        var id = listing("{}");
        var peer = UUID.fromString(new AuthHttp(port, json).register().get("userId").asText());
        var patch = DraftRequest.patch(json.readTree(EDIT));
        var claim = commands.claim(owner, key, patch.fields(), new ListingCommands.Target(id, 1, "first"));
        jdbc.update("UPDATE listings SET seller_id=? WHERE id=?", peer, id);
        assertThatThrownBy(() -> commands.execute(claim))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                .hasMessageContaining("404");
        counts(id, 1, 0);
        jdbc.update("UPDATE listings SET seller_id=? WHERE id=?", owner, id);
        edit(id, EDIT, key);
        jdbc.update("UPDATE listings SET seller_id=? WHERE id=?", peer, id);
        error(patch(access, id, EDIT, key), 404, "NOT_FOUND", false);
        error(patch(access, id, FIRST, key), 404, "NOT_FOUND", false);
        counts(id, 2, 1);
    }

    @Test
    void deferredOutboxFailureRestoresPointersHistoryAndCleanupBeforeRetry() throws Exception {
        var old = photo(owner);
        var next = photo(owner);
        var id = listing(json.writeValueAsString(Map.of("photoIds", List.of(old))));
        var body = images(1, List.of(next));
        var original = jdbc.queryForMap("SELECT * FROM listings WHERE id=?", id);
        var metadata = "SELECT * FROM photos WHERE owner_id=? ORDER BY id";
        var before = jdbc.queryForList(metadata, owner);
        jdbc.execute("""
                CREATE FUNCTION reject_edit() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'deferred event failure' USING ERRCODE='23514'; END; $$
                """);
        jdbc.execute("""
                CREATE CONSTRAINT TRIGGER reject_edit AFTER INSERT ON outbox DEFERRABLE INITIALLY DEFERRED
                FOR EACH ROW WHEN (NEW.event_type='ListingChanged') EXECUTE FUNCTION reject_edit()
                """);
        try {
            error(patch(access, id, body, key), 503, "DEPENDENCY_UNAVAILABLE", true);
        } finally {
            jdbc.execute("DROP TRIGGER reject_edit ON outbox");
            jdbc.execute("DROP FUNCTION reject_edit()");
        }
        counts(id, 1, 0);
        assertThat(jdbc.queryForMap("SELECT * FROM listings WHERE id=?", id)).isEqualTo(original);
        assertThat(jdbc.queryForList(metadata, owner)).isEqualTo(before);
        assertThat(links(id, 1)).containsExactly(old);
        assertThat(links(id, 2)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT superseded_at IS NULL FROM listing_version_images WHERE listing_id=?",
                Boolean.class, id)).isTrue();
        assertThat(jdbc.queryForObject("""
                SELECT status='IN_PROGRESS' AND lease_until<=clock_timestamp() AND resource_id IS NULL
                    AND response_code IS NULL AND response_body IS NULL FROM idempotency_keys
                WHERE user_id=? AND operation='editListing' AND request_key=?
                """, Boolean.class, owner, key)).isTrue();
        var recovered = edit(id, body, key);
        assertThat(edit(id, body, key)).isEqualTo(recovered);
        assertThat(links(id, 2)).containsExactly(next);
        counts(id, 2, 1);
    }
}
