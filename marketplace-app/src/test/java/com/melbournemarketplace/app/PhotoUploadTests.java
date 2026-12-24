package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import software.amazon.awssdk.services.s3.S3Client;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PhotoUploadTests extends PhotoHttpSupport {
    private static final String BUCKET = "mp-fixture-" + UUID.randomUUID();
    private static final String ACCESS = randomHex(10);
    private static final String SECRET = randomHex(24);
    @Autowired S3Client storage;
    @MockitoSpyBean PhotoStore store;

    @Container
    static final GenericContainer<?> STORE = new GenericContainer<>("chrislusf/seaweedfs:4.59")
            .withEnv("AWS_ACCESS_KEY_ID", ACCESS).withEnv("AWS_SECRET_ACCESS_KEY", SECRET)
            .withEnv("S3_BUCKET", BUCKET).withEnv("WEED_ADMIN_PASSWORD", randomHex(20))
            .withExposedPorts(8333)
            .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withPublishAllPorts(false)
                    .withPortBindings(new PortBinding(Ports.Binding.bindIp("127.0.0.1"), ExposedPort.tcp(8333))));

    private static String randomHex(int length) {
        var bytes = new byte[length];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private static String endpoint() {
        return "http://127.0.0.1:" + STORE.getMappedPort(8333);
    }

    @DynamicPropertySource
    static void storage(DynamicPropertyRegistry registry) {
        registry.add("marketplace.storage.endpoint", PhotoUploadTests::endpoint);
        registry.add("marketplace.storage.bucket", () -> BUCKET);
        registry.add("marketplace.storage.access-key", () -> ACCESS);
        registry.add("marketplace.storage.secret-key", () -> SECRET);
    }

    @Test
    void storesTwoPrivateSanitizedJpegsAtTheLimitsAndBindsOnlyForTheOwner() throws Exception {
        var marker = UUID.randomUUID().toString();
        var image = padded(jpeg(2000, 2000), 512 * 1024, marker);
        var thumb = padded(jpeg(512, 512), 64 * 1024, marker);
        var result = api.expect(upload(access, image, thumb, key), 201);
        assertThat(result.size()).isEqualTo(2);
        assertThat(result.required("status").asText()).isEqualTo("READY");
        var id = UUID.fromString(result.required("photoId").asText());
        var row = jdbc.queryForMap("""
                SELECT p.object_key, p.thumb_key, p.bytes FROM photos p JOIN idempotency_keys k
                  ON p.owner_id=k.user_id AND p.request_key=k.request_key AND p.request_hash=k.request_hash
                WHERE p.id=? AND p.owner_id=? AND p.request_key=? AND p.image_status='READY' AND p.thumb_status='READY'
                  AND p.width=2000 AND p.height=2000 AND p.ready_at<=clock_timestamp()
                  AND p.image_cleanup_at=p.ready_at+interval '24 hours' AND p.thumb_cleanup_at=p.image_cleanup_at
                  AND k.operation='uploadPhoto' AND k.resource_id=p.id AND k.status='COMPLETED'
                  AND k.response_code=201 AND k.response_body=?::jsonb AND length(k.request_hash)=64
                """, id, owner, key, result.toString());
        var mainKey = row.get("object_key").toString();
        var thumbKey = row.get("thumb_key").toString();
        assertThat(mainKey.equals(thumbKey)).isFalse();
        assertThat((long) checkObject(mainKey, 2000, marker)).isEqualTo(row.get("bytes"));
        checkObject(thumbKey, 512, marker);

        var swapped = multipart(access, List.of(new FilePart("thumb", thumb), new FilePart("image", image)), key);
        assertThat(api.expect(swapped, 201)).isEqualTo(result);
        error(upload(access, image, jpeg(10, 10), key), 409, "IDEMPOTENCY_KEY_REUSED", false);
        error(upload(access, jpeg(10, 10), thumb, key), 409, "IDEMPOTENCY_KEY_REUSED", false);

        var peer = new AuthHttp(port, json);
        peer.register();
        var token = peer.expect(peer.login(), 200).get("accessToken").asText();
        String body = json.writeValueAsString(Map.of("photoIds", List.of(id)));
        error(post(token, body, key), 422, "VALIDATION_FAILED", false);
        created(body, key);
        assertThat(jdbc.queryForObject("""
                SELECT image_cleanup_at IS NULL AND thumb_cleanup_at IS NULL FROM photos WHERE id=?
                """, Boolean.class, id)).isTrue();
        assertThat(api.expect(upload(token, image, thumb, key), 201).get("photoId")).isNotEqualTo(result.get("photoId"));
    }

    private int checkObject(String object, int side, String marker) throws Exception {
        assertThat(object.contains("untrusted") || object.contains(key)).isFalse();
        var response = storage.getObjectAsBytes(b -> b.bucket(BUCKET).key(object));
        assertThat(response.response().contentType()).isEqualTo("image/jpeg");
        var bytes = response.asByteArray();
        assertThat(new String(bytes, StandardCharsets.ISO_8859_1).contains(marker)).isFalse();
        var decoded = ImageIO.read(new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes)));
        assertThat(decoded.getWidth()).isEqualTo(side);
        assertThat(decoded.getHeight()).isEqualTo(side);
        var request = HttpRequest.newBuilder(URI.create(endpoint() + "/" + BUCKET + "/" + object)).GET().build();
        try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build()) {
            assertThat(client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(403);
        }
        return bytes.length;
    }

    @Test
    void aPartialWriteCannotBindAndRetryRecoversTheSameRegistration() throws Exception {
        var file = jpeg(2048, 12);
        var thumb = jpeg(12, 12);
        var failed = new java.util.concurrent.atomic.AtomicBoolean();
        doAnswer(call -> {
            String object = call.getArgument(0);
            if (object.startsWith("thumbs/") && failed.compareAndSet(false, true)) throw PhotoStore.unavailable();
            return call.callRealMethod();
        }).when(store).put(anyString(), any(byte[].class));

        error(upload(access, file, thumb, key), 503, "DEPENDENCY_UNAVAILABLE", true);
        var row = jdbc.queryForMap("""
                SELECT p.id, p.object_key, p.thumb_key FROM photos p JOIN idempotency_keys k
                  ON p.owner_id=k.user_id AND p.request_key=k.request_key
                WHERE p.owner_id=? AND p.request_key=? AND p.image_status='UPLOADING' AND p.thumb_status='UPLOADING'
                  AND p.ready_at IS NULL AND k.operation='uploadPhoto' AND k.status='IN_PROGRESS'
                  AND k.lease_until<=clock_timestamp() AND k.resource_id IS NULL AND k.response_body IS NULL
                """, owner, key);
        var id = row.get("id").toString();
        String body = json.writeValueAsString(Map.of("photoIds", List.of(id)));
        error(post(access, body, key), 422, "VALIDATION_FAILED", false);
        var objects = storage.listObjectsV2(b -> b.bucket(BUCKET)).contents();
        assertThat(objects.stream().anyMatch(o -> o.key().equals(row.get("object_key")))).isTrue();
        assertThat(objects.stream().anyMatch(o -> o.key().equals(row.get("thumb_key")))).isFalse();
        error(upload(access, file, jpeg(10, 10), key), 409, "IDEMPOTENCY_KEY_REUSED", false);
        var result = api.expect(upload(access, file, thumb, key), 201);
        assertThat(result.required("photoId").asText()).isEqualTo(id);
        assertThat(api.expect(upload(access, file, thumb, key), 201)).isEqualTo(result);
        created(body, key);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM photos WHERE owner_id=?", Integer.class, owner)).isOne();
    }

    @Test
    void aLateCommitFailureLeavesBothObjectsPrivateAndThePhotoUnbindableUntilRetry() throws Exception {
        var file = jpeg(17, 21);
        jdbc.execute("""
                CREATE FUNCTION reject_photo() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'deferred photo failure' USING ERRCODE='23514'; END; $$
                """);
        jdbc.execute("""
                CREATE CONSTRAINT TRIGGER reject_photo AFTER UPDATE ON idempotency_keys
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
                WHEN (NEW.operation='uploadPhoto' AND NEW.status='COMPLETED') EXECUTE FUNCTION reject_photo()
                """);
        try {
            error(upload(access, file, file, key), 503, "DEPENDENCY_UNAVAILABLE", true);
        } finally {
            jdbc.execute("DROP TRIGGER reject_photo ON idempotency_keys");
            jdbc.execute("DROP FUNCTION reject_photo()");
        }
        var id = jdbc.queryForObject("""
                SELECT id FROM photos WHERE owner_id=? AND request_key=? AND ready_at IS NULL
                    AND image_status='UPLOADING' AND thumb_status='UPLOADING'
                """, UUID.class, owner, key);
        String body = json.writeValueAsString(Map.of("photoIds", List.of(id)));
        error(post(access, body, key), 422, "VALIDATION_FAILED", false);
        assertThat(api.expect(upload(access, file, file, key), 201).get("photoId").asText()).isEqualTo(id.toString());
        created(body, key);
    }

    @Test
    void aLateWriterCannotOverwriteAnExistingPrivateObject() throws Exception {
        var object = "images/" + UUID.randomUUID();
        var original = jpeg(100, 80);
        store.put(object, original);
        assertThatThrownBy(() -> store.put(object, jpeg(90, 60)))
                .isInstanceOf(org.springframework.dao.DataAccessResourceFailureException.class);
        var actual = storage.getObjectAsBytes(b -> b.bucket(BUCKET).key(object));
        assertThat(java.util.Arrays.equals(actual.asByteArray(), original)).isTrue();
    }

    @Test
    void aReceiptCannotPretendThatAnIncompleteRegistrationIsReady() throws Exception {
        var file = jpeg(22, 21);
        var result = api.expect(upload(access, file, file, key), 201);
        var id = UUID.fromString(result.get("photoId").asText());
        jdbc.update("UPDATE photos SET ready_at=NULL WHERE id=?", id);
        error(upload(access, file, file, key), 503, "DEPENDENCY_UNAVAILABLE", true);
        var body = json.writeValueAsString(Map.of("photoIds", List.of(id)));
        error(post(access, body, key), 422, "VALIDATION_FAILED", false);
    }

    @Test
    void stripsExifFromBothVariantsAndHashesTheOriginalBytes() throws Exception {
        var marker = UUID.randomUUID().toString();
        var plain = jpeg(32, 32);
        var exif = ("Exif\0\0II*\0\b\0\0\0\0\0\0\0\0\0" + marker).getBytes(StandardCharsets.US_ASCII);
        var stream = new java.io.ByteArrayOutputStream();
        int start = 4 + ((plain[4] & 255) << 8) + (plain[5] & 255);
        stream.write(plain, 0, start);
        stream.write(new byte[]{(byte) 255, (byte) 225, 0, (byte) (exif.length + 2)});
        stream.write(exif);
        stream.write(plain, start, plain.length - start);
        var tagged = stream.toByteArray();
        api.expect(upload(access, tagged, tagged, key), 201);
        error(upload(access, tagged, plain, key), 409, "IDEMPOTENCY_KEY_REUSED", false);
        var row = jdbc.queryForMap("SELECT object_key,thumb_key FROM photos WHERE owner_id=?", owner);
        checkObject(row.get("object_key").toString(), 32, marker);
        checkObject(row.get("thumb_key").toString(), 32, marker);
    }

    @Test
    void signsOnlyReadyVariantsOfCurrentPhotosInDisplayOrder() throws Exception {
        var first = uploadPair(90, 45);
        var second = uploadPair(120, 60);
        var draft = created(json.writeValueAsString(Map.of("photoIds", List.of(second, first))), key);
        var listing = draft.get("listingId").asText();
        var detail = detail(listing);
        assertThat(detail.get("images").size()).isEqualTo(2);
        checkSigned(detail.get("cover"), second, 60);
        checkSigned(detail.get("images").get(0), second, 120);
        checkSigned(detail.get("images").get(1), first, 90);
        jdbc.update("UPDATE photos SET image_status='DELETING' WHERE id=?", second);
        var thumbOnly = detail(listing);
        checkSigned(thumbOnly.get("cover"), second, 60);
        assertThat(thumbOnly.get("images").size()).isOne();
        checkSigned(thumbOnly.get("images").get(0), first, 90);
        jdbc.update("UPDATE photos SET image_status='READY',thumb_status='DELETING' WHERE id=?", second);
        var noCover = detail(listing);
        assertThat(noCover.has("cover")).isFalse();
        checkSigned(noCover.get("images").get(0), second, 120);
        jdbc.update("UPDATE listing_version_images SET superseded_at=now() WHERE photo_id=?", first);
        assertThat(detail(listing).get("images").size()).isOne();
    }

    private UUID uploadPair(int width, int thumb) throws Exception {
        var response = upload(access, jpeg(width, width), jpeg(thumb, thumb), UUID.randomUUID().toString());
        return UUID.fromString(api.expect(response, 201).get("photoId").asText());
    }

    private JsonNode detail(String listing) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/listings/" + listing))
                .header("Authorization", "Bearer " + access);
        var response = api.send(request);
        var body = api.expect(response, 200);
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
        assertThat(response.body().contains(SECRET)).isFalse();
        return body;
    }

    private void checkSigned(JsonNode image, UUID id, int width) throws Exception {
        assertThat(image.size()).isEqualTo(3);
        assertThat(image.get("photoId").asText()).isEqualTo(id.toString());
        var url = URI.create(image.get("url").asText());
        assertThat(url.toString().startsWith(endpoint() + "/")).isTrue();
        assertThat(url.getRawQuery().contains("X-Amz-Expires=300")).isTrue();
        var stamp = java.util.Arrays.stream(url.getRawQuery().split("&"))
                .filter(q -> q.startsWith("X-Amz-Date=")).findFirst().orElseThrow().substring(11);
        var signed = java.time.OffsetDateTime.parse(stamp,
                java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmssX")).toInstant();
        assertThat(java.time.Instant.parse(image.get("expiresAt").asText())).isEqualTo(signed.plusSeconds(300));
        try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build()) {
            var response = client.send(HttpRequest.newBuilder(url).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            assertThat(response.statusCode()).isEqualTo(200);
            var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(response.body()));
            assertThat(ImageIO.read(stream).getWidth()).isEqualTo(width);
        }
    }

    @Test
    void aPhotoLockCanCarryTheGuestPastTheListingDeadline() throws Exception {
        var photo = uploadPair(90, 45);
        var draft = created(json.writeValueAsString(Map.of("photoIds", List.of(photo))), key);
        var listing = UUID.fromString(draft.get("listingId").asText());
        try (var pool = Executors.newVirtualThreadPerTaskExecutor();
             var connection = jdbc.getDataSource().getConnection();
             var lock = connection.prepareStatement("SELECT id FROM photos WHERE id=? FOR UPDATE")) {
            connection.setAutoCommit(false);
            lock.setObject(1, photo);
            lock.executeQuery().close();
            jdbc.update("""
                    UPDATE listings SET status='AVAILABLE',published_at=now()-interval '1 day',
                        expires_at=clock_timestamp()+interval '1 second' WHERE id=?
                    """, listing);
            var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/listings/" + listing));
            var response = pool.submit(() -> api.send(request));
            Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> jdbc.queryForObject("""
                    SELECT EXISTS(SELECT FROM pg_stat_activity WHERE datname=current_database()
                        AND wait_event_type='Lock' AND query LIKE '%JOIN photos%FOR SHARE%')
                    """, Boolean.class));
            Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> jdbc.queryForObject(
                    "SELECT clock_timestamp()>=expires_at FROM listings WHERE id=?", Boolean.class, listing));
            connection.commit();
            error(response.get(), 404, "NOT_FOUND", false);
        }
    }

    @Test
    void pagesSignOnlyTheFirstThumbnailAndDiscardAccessAfterWaitingAcrossExpiry() throws Exception {
        var first = uploadPair(90, 45);
        var second = uploadPair(120, 60);
        var draft = created(json.writeValueAsString(Map.of("photoIds", List.of(second, first))), key);
        var id = UUID.fromString(draft.get("listingId").asText());
        var thumb = jdbc.queryForObject("SELECT thumb_key FROM photos WHERE id=?", String.class, second);
        var calls = new AtomicInteger();
        doAnswer(invocation -> {
            assertThat(second.equals(invocation.getArgument(0)) && thumb.equals(invocation.getArgument(1))).isTrue();
            calls.incrementAndGet();
            return invocation.callRealMethod();
        }).when(store).sign(any(), anyString());

        checkSigned(firstCard("listings/mine").get("cover"), second, 60);
        assertThat(calls.get()).isOne();
        jdbc.update("""
                UPDATE listings SET status='AVAILABLE',published_at=now()-interval '1 day',
                    expires_at=now()+interval '1 day' WHERE id=?
                """, id);
        jdbc.update("INSERT INTO favorites(user_id,listing_id) VALUES (?,?)", owner, id);
        jdbc.update("UPDATE photos SET image_status='DELETING' WHERE id=?", second);
        checkSigned(firstCard("favorites").get("cover"), second, 60);
        assertThat(calls.get()).isEqualTo(2);
        jdbc.update("UPDATE photos SET thumb_status='DELETING' WHERE id=?", second);
        assertThat(firstCard("favorites").has("cover")).isFalse();
        assertThat(calls.get()).isEqualTo(2);
        jdbc.update("UPDATE photos SET thumb_status='READY' WHERE id=?", second);

        try (var pool = Executors.newVirtualThreadPerTaskExecutor();
             var connection = jdbc.getDataSource().getConnection();
             var lock = connection.prepareStatement("SELECT id FROM photos WHERE id=? FOR UPDATE")) {
            connection.setAutoCommit(false);
            lock.setObject(1, second);
            lock.executeQuery().close();
            jdbc.update("UPDATE listings SET expires_at=clock_timestamp()+interval '1 second' WHERE id=?", id);
            var response = pool.submit(() -> firstCard("favorites"));
            Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> jdbc.queryForObject("""
                    SELECT EXISTS(SELECT FROM pg_stat_activity WHERE datname=current_database()
                        AND wait_event_type='Lock' AND query LIKE '%JOIN photos%FOR SHARE%')
                    """, Boolean.class));
            Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> jdbc.queryForObject(
                    "SELECT clock_timestamp()>=expires_at FROM listings WHERE id=?", Boolean.class, id));
            connection.commit();
            var restricted = response.get();
            assertThat(restricted.size()).isEqualTo(2);
            assertThat(restricted.get("status").asText()).isEqualTo("OFFLINE");
            assertThat(calls.get()).isEqualTo(2);
        }
    }

    private JsonNode firstCard(String route) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/" + route))
                .header("Authorization", "Bearer " + access);
        var response = api.send(request);
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
        return api.expect(response, 200).get("items").get(0);
    }
}
