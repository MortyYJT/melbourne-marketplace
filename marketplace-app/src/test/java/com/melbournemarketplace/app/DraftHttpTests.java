package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class DraftHttpTests extends AppInfrastructure {
    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired DraftCreation creation;
    private AuthHttp api;
    private UUID owner;
    private String access;
    private final String key = UUID.randomUUID().toString();

    @BeforeEach
    void signIn() throws Exception {
        api = new AuthHttp(port, json);
        owner = UUID.fromString(api.register().required("userId").asText());
        access = api.expect(api.login(), 200).required("accessToken").asText();
    }

    private HttpResponse<String> post(String token, String body, String... keys) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/listings"))
                .header("X-User-Id", UUID.randomUUID().toString()).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (token != null) request.header("Authorization", "Bearer " + token);
        for (var header : keys) request.header("Idempotency-Key", header);
        return api.send(request);
    }

    private JsonNode created(String body, String requestKey) throws Exception {
        var response = post(access, body, requestKey);
        var result = api.expect(response, 201);
        assertThat(result.size()).isEqualTo(4);
        assertThat(result.required("status").asText()).isEqualTo("DRAFT");
        assertThat(result.required("readVersion").longValue()).isOne();
        assertThat(result.required("contentVersion").longValue()).isOne();
        UUID.fromString(result.required("listingId").asText());
        return result;
    }

    private void error(HttpResponse<String> response, int status, String code, boolean retryable) throws Exception {
        assertThat(response.statusCode()).isEqualTo(status);
        var body = json.readTree(response.body());
        assertThat(body.size()).isEqualTo(4);
        assertThat(body.required("code").asText()).isEqualTo(code);
        assertThat(body.required("message").asText()).isNotBlank();
        assertThat(body.required("correlationId").asText()).isEqualTo("auth-test");
        assertThat(body.required("retryable").booleanValue()).isEqualTo(retryable);
        assertThat(response.body().contains(key)).isFalse();
    }

    @Test
    void anEmptyDraftHasOneImmutableVersionAndAReplayableReceipt() throws Exception {
        api.expect(post(null, "{}", key), 401);
        var result = created("{}", key);
        assertThat(created("{}", key)).isEqualTo(result);
        var id = UUID.fromString(result.required("listingId").asText());
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM listings l JOIN listing_versions v ON l.id=v.listing_id
                WHERE l.id=? AND l.seller_id=? AND l.status='DRAFT' AND l.content_version=v.version_no
                  AND v.version_no=1 AND l.read_version=1 AND l.published_at IS NULL AND l.expires_at IS NULL
                  AND cardinality(v.delivery_modes)=0 AND v.price_cents IS NULL
                """, Integer.class, id, owner)).isOne();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM idempotency_keys WHERE user_id=? AND request_key=? AND resource_id=?
                    AND status='COMPLETED' AND response_code=201 AND response_body=?::jsonb
                    AND claim_token IS NULL AND lease_until IS NULL AND expires_at-created_at >= interval '24 hours'
                """, Integer.class, owner, key, id, result.toString())).isOne();
        assertThat(countListings()).isOne();
    }

    @Test
    void oneKeyIsRequiredAndOnlyTheSameNormalizedRequestReplays() throws Exception {
        for (String[] keys : List.of(new String[0], new String[]{""}, new String[]{"   "},
                new String[]{"a", "b"}, new String[]{"k".repeat(129)})) {
            error(post(access, "{}", keys), 400, "BAD_REQUEST", false);
        }
        var first = created("{\"title\":\"Desk\",\"priceCents\":100}", key);
        assertThat(created("{\"priceCents\":100, \"title\":\"Desk\"}", key)).isEqualTo(first);
        error(post(access, "{\"title\":\"Other\"}", key), 409, "IDEMPOTENCY_KEY_REUSED", false);
        var other = new AuthHttp(port, json);
        other.register();
        var second = other.expect(other.login(), 200).required("accessToken").asText();
        assertThat(api.expect(post(second, "{}", key), 201).required("listingId"))
                .isNotEqualTo(first.required("listingId"));
        assertThat(countListings()).isOne();
        created("{}", "k".repeat(128));
    }

    @Test
    void malformedOrInvalidFieldsDoNotAllocateReceiptsOrListings() throws Exception {
        for (var body : List.of("[]", "{", "{\"title\":null}", "{\"title\":false}", "{\"priceCents\":1.5}",
                "{\"priceCents\":\"10\"}", "{\"sellerId\":\"mine\"}", "{\"expectedContentVersion\":1}",
                "{\"title\":\"a\",\"title\":\"b\"}", "{\"categoryId\":\"1-2-3-4-5\"}",
                "{\"photoIds\":[null]}", "{\"deliveryModes\":\"PICKUP\"}")) {
            error(post(access, body, key), 400, "BAD_REQUEST", false);
        }
        for (var body : List.of("{\"priceCents\":-1}", "{\"originalPriceCents\":9007199254740992}",
                "{\"priceMode\":\"FREE\",\"priceCents\":1}", "{\"priceMode\":\"NEGOTIABLE\",\"priceCents\":0}",
                "{\"title\":\"\\u00a0\"}", "{\"priceMode\":\"OTHER\"}", "{\"appearance\":\"OLD\"}",
                "{\"functionStatus\":\"NONE\"}", "{\"deliveryModes\":[\"PICKUP\",\"PICKUP\"]}")) {
            error(post(access, body, key), 422, "VALIDATION_FAILED", false);
        }
        assertThat(countListings()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM idempotency_keys WHERE user_id=?",
                Integer.class, owner)).isZero();
    }

    @Test
    void textMustRoundTripThroughPostgresWithoutReplacementCharacters() throws Exception {
        error(post(access, "{\"title\":\"\\ud800\"}", key), 422, "VALIDATION_FAILED", false);
        var title = "A" + " ".repeat(12000) + "\ud83d\ude80";
        var body = json.writeValueAsString(Map.of("title", "\u0085" + title + "\u202f"));
        var id = UUID.fromString(created(body, key).required("listingId").asText());
        assertThat(jdbc.queryForObject("SELECT title FROM listing_versions WHERE listing_id=?", String.class, id))
                .isEqualTo(title);
    }

    private int countListings() {
        return jdbc.queryForObject("SELECT count(*) FROM listings WHERE seller_id=?", Integer.class, owner);
    }

    private UUID photo(UUID actor) {
        var id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO photos(id,owner_id,request_key,request_hash,object_key,thumb_key,image_status,
                    thumb_status,bytes,width,height,ready_at,image_cleanup_at,thumb_cleanup_at)
                VALUES (?, ?, ?, 'fixture', ?, ?, 'READY','READY',100,10,10,clock_timestamp(),
                    now()+interval '1 day',now()+interval '1 day')
                """, id, actor, id.toString(), "large/" + id, "small/" + id);
        return id;
    }

    private UUID category(UUID parent, boolean enabled) {
        var id = UUID.randomUUID();
        jdbc.update("INSERT INTO categories(id,parent_id,code,name_zh,name_en,enabled) VALUES (?,?,?,'T','T',?)",
                id, parent, id.toString(), enabled);
        return id;
    }

    @Test
    void completeDraftPersistsTheTypedFieldsAndAllNinePositionsButOnlyReturnsSafeMetadata() throws Exception {
        var suburb = UUID.randomUUID();
        jdbc.update("INSERT INTO suburbs VALUES (?,?,'Test','0300','1',0,0)", suburb, suburb.toString());
        var leaf = category(category(null, true), true);
        var photos = java.util.stream.IntStream.range(0, 9).mapToObj(i -> photo(owner)).toList();
        var draft = json.createObjectNode().put("title", "  Desk  ").put("description", "Private draft")
                .put("categoryId", leaf.toString()).put("suburbId", suburb.toString())
                .put("priceMode", "FIXED").put("priceCents", 9007199254740991L).put("originalPriceCents", 0)
                .put("appearance", "LIGHT_WEAR").put("functionStatus", "PARTIAL")
                .put("functionNote", "Test note").put("brand", "Example").put("model", "A1");
        draft.putArray("deliveryModes").add("PICKUP").add("PUBLIC_MEETUP");
        draft.set("photoIds", json.valueToTree(photos));
        var first = created(draft.toString(), key);
        var id = UUID.fromString(first.required("listingId").asText());
        assertThat(jdbc.queryForObject("""
                SELECT category_id=? AND suburb_id=? AND title='Desk' AND description='Private draft'
                    AND price_mode='FIXED' AND price_cents=9007199254740991 AND original_price_cents=0
                    AND appearance='LIGHT_WEAR' AND function_status='PARTIAL' AND function_note='Test note'
                    AND brand='Example' AND model='A1' AND delivery_modes=ARRAY['PICKUP','PUBLIC_MEETUP']
                FROM listing_versions WHERE listing_id=? AND version_no=1
                """, Boolean.class, leaf, suburb, id)).isTrue();
        assertThat(jdbc.queryForList("""
                SELECT photo_id FROM listing_version_images WHERE listing_id=? AND version_no=1
                AND superseded_at IS NULL ORDER BY position
                """, UUID.class, id)).containsExactlyElementsOf(photos);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM photos p JOIN listing_version_images i ON p.id=i.photo_id
                WHERE i.listing_id=? AND p.image_cleanup_at IS NULL AND p.thumb_cleanup_at IS NULL
                """, Integer.class, id)).isEqualTo(9);
        assertThat(jdbc.queryForObject("""
                SELECT response_body=?::jsonb AND length(request_hash)=64 FROM idempotency_keys
                    WHERE user_id=? AND request_key=?
                """, Boolean.class, first.toString(), owner, key)).isTrue();
        draft.put("title", "Desk");
        assertThat(created(draft.toString(), key)).isEqualTo(first);
        draft.set("photoIds", json.valueToTree(photos.reversed()));
        error(post(access, draft.toString(), key), 409, "IDEMPOTENCY_KEY_REUSED", false);
        assertThat(countListings()).isOne();
    }

    @Test
    void suppliedReferencesAreCheckedEvenForIncompleteDrafts() throws Exception {
        var parent = category(null, true);
        var disabled = category(parent, false);
        for (var id : List.of(UUID.randomUUID(), parent, disabled, category(category(null, false), true))) {
            var body = json.writeValueAsString(Map.of("categoryId", id));
            error(post(access, body, UUID.randomUUID().toString()), 422, "VALIDATION_FAILED", false);
        }
        error(post(access, json.writeValueAsString(Map.of("suburbId", UUID.randomUUID())), key),
                422, "VALIDATION_FAILED", false);
        var other = UUID.randomUUID();
        jdbc.update("INSERT INTO users(id,email,password_hash,display_name) VALUES (?,?,'test','Other')",
                other, other + "@example.invalid");
        var mine = photo(owner);
        var unavailable = photo(owner);
        var pending = photo(owner);
        jdbc.update("UPDATE photos SET image_status='DELETING' WHERE id=?", unavailable);
        jdbc.update("UPDATE photos SET thumb_status='UPLOADING' WHERE id=?", pending);
        for (var id : List.of(UUID.randomUUID(), photo(other), unavailable, pending)) {
            var body = json.writeValueAsString(Map.of("photoIds", List.of(mine, id)));
            error(post(access, body, UUID.randomUUID().toString()), 422, "VALIDATION_FAILED", false);
        }
        for (var ids : List.of(List.of(mine, mine),
                java.util.stream.Stream.generate(UUID::randomUUID).limit(10).toList())) {
            error(post(access, json.writeValueAsString(Map.of("photoIds", ids)), UUID.randomUUID().toString()),
                    422, "VALIDATION_FAILED", false);
        }
        assertThat(countListings()).isZero();
    }

    @Test
    void aNewHolderFencesTheExpiredTokenAndCompletedReceiptNeverRunsAgain() throws Exception {
        var draft = DraftRequest.parse(json.readTree("{}"));
        var old = creation.claim(owner, key, draft);
        assertThat(jdbc.queryForObject("""
                SELECT lease_until-created_at BETWEEN interval '29 seconds' AND interval '31 seconds'
                    AND response_body IS NULL AND response_code IS NULL AND resource_id IS NULL
                FROM idempotency_keys WHERE user_id=? AND request_key=?
                """, Boolean.class, owner, key)).isTrue();
        error(post(access, "{}", key), 409, "REQUEST_IN_PROGRESS", true);
        error(post(access, "{\"title\":\"Other\"}", key), 409, "IDEMPOTENCY_KEY_REUSED", false);
        expire();
        error(post(access, "{\"title\":\"Other\"}", key), 409, "IDEMPOTENCY_KEY_REUSED", false);
        var fresh = creation.claim(owner, key, draft);
        assertThat(fresh.token().equals(old.token())).isFalse();
        assertThatThrownBy(() -> creation.execute(old)).isInstanceOf(DraftCreation.Conflict.class);
        assertThat(countListings()).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT claim_token=? AND lease_until>clock_timestamp() FROM idempotency_keys
                WHERE user_id=? AND request_key=?
                """, Boolean.class, fresh.token(), owner, key)).isTrue();
        var result = creation.execute(fresh);
        assertThatThrownBy(() -> creation.execute(old)).isInstanceOf(DraftCreation.Conflict.class);
        assertThat(created("{}", key).required("listingId").asText()).isEqualTo(result.listingId().toString());
        assertThat(countListings()).isOne();
    }

    private void expire() {
        jdbc.update("""
                UPDATE idempotency_keys SET lease_until=clock_timestamp()
                WHERE user_id=? AND operation='createListing' AND request_key=?
                """, owner, key);
    }

    @Test
    void expiryAloneStopsAnOldHolderEvenWithoutAReplacement() throws Exception {
        var claim = creation.claim(owner, key, DraftRequest.parse(json.readTree("{}")));
        expire();
        assertThatThrownBy(() -> creation.execute(claim)).isInstanceOf(DraftCreation.Conflict.class);
        assertThat(countListings()).isZero();
        created("{}", key);
        assertThat(countListings()).isOne();
    }

    @Test
    void anExpiredButLockedReceiptReportsBusyWithoutWaitingForTheBusinessTransaction() throws Exception {
        creation.claim(owner, key, DraftRequest.parse(json.readTree("{}")));
        expire();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor();
             var c = jdbc.getDataSource().getConnection();
             var lock = c.prepareStatement("SELECT 1 FROM idempotency_keys WHERE user_id=? FOR UPDATE")) {
            c.setAutoCommit(false);
            lock.setObject(1, owner);
            lock.executeQuery().close();
            var pending = executor.submit(() -> post(access, "{}", key));
            Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> pending.isDone() || waiting("idempotency_keys"));
            assertThat(pending.isDone()).isTrue();
            error(pending.get(), 409, "REQUEST_IN_PROGRESS", true);
            c.commit();
        }
        created("{}", key);
        assertThat(countListings()).isOne();
    }

    private boolean waiting(String table) {
        return jdbc.queryForObject("""
                SELECT EXISTS(SELECT FROM pg_stat_activity WHERE datname=current_database()
                    AND wait_event_type='Lock' AND query LIKE ?)
                """, Boolean.class, "%" + table + "%");
    }

    @Test
    void photoEligibilityIsCheckedAfterACompetingCleanupReleasesItsLock() throws Exception {
        var id = photo(owner);
        var body = json.writeValueAsString(Map.of("photoIds", List.of(id)));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor();
             var c = jdbc.getDataSource().getConnection();
             var update = c.prepareStatement("UPDATE photos SET thumb_status='DELETING' WHERE id=?")) {
            c.setAutoCommit(false);
            update.setObject(1, id);
            assertThat(update.executeUpdate()).isOne();
            var pending = executor.submit(() -> post(access, body, key));
            Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> waiting("photos"));
            error(post(access, body, key), 409, "REQUEST_IN_PROGRESS", true);
            c.commit();
            error(pending.get(), 422, "VALIDATION_FAILED", false);
        }
        assertThat(countListings()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM listing_version_images WHERE photo_id=?",
                Integer.class, id)).isZero();
    }

    @Test
    void deferredFailureRollsBackAllWritesAndTheSameKeyImmediatelyRecovers() throws Exception {
        var id = photo(owner);
        var body = json.writeValueAsString(Map.of("photoIds", List.of(id), "title", "Rollback"));
        jdbc.execute("""
                CREATE FUNCTION reject_draft_commit() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'deferred receipt failure' USING ERRCODE='23514'; END; $$
                """);
        jdbc.execute("""
                CREATE CONSTRAINT TRIGGER reject_draft_commit AFTER UPDATE ON idempotency_keys
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
                WHEN (NEW.operation='createListing' AND NEW.status='COMPLETED')
                EXECUTE FUNCTION reject_draft_commit()
                """);
        try {
            error(post(access, body, key), 503, "DEPENDENCY_UNAVAILABLE", true);
        } finally {
            jdbc.execute("DROP TRIGGER reject_draft_commit ON idempotency_keys");
            jdbc.execute("DROP FUNCTION reject_draft_commit()");
        }
        assertThat(countListings()).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT status='IN_PROGRESS' AND lease_until<=clock_timestamp() AND resource_id IS NULL
                    AND response_code IS NULL AND response_body IS NULL FROM idempotency_keys
                WHERE user_id=? AND request_key=?
                """, Boolean.class, owner, key)).isTrue();
        assertThat(jdbc.queryForObject("""
                SELECT image_cleanup_at IS NOT NULL AND thumb_cleanup_at IS NOT NULL
                  AND NOT EXISTS(SELECT FROM listing_version_images WHERE photo_id=?) FROM photos WHERE id=?
                """, Boolean.class, id, id)).isTrue();
        var result = created(body, key);
        assertThat(created(body, key)).isEqualTo(result);
        assertThat(countListings()).isOne();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM listing_versions v JOIN listing_version_images i USING(listing_id,version_no)
                WHERE i.photo_id=? AND v.version_no=1 AND i.position=1
                """, Integer.class, id)).isOne();
    }

    @Test
    void anInconsistentReceiptCannotLeakDataOrExecuteAgain() throws Exception {
        created("{}", key);
        jdbc.update("UPDATE idempotency_keys SET response_body=NULL WHERE user_id=?", owner);
        error(post(access, "{}", key), 503, "DEPENDENCY_UNAVAILABLE", true);
        assertThat(countListings()).isOne();
    }
}
