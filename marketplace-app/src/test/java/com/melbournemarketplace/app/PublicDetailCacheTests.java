package com.melbournemarketplace.app;

import static com.melbournemarketplace.app.ListingCache.Result.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import com.melbournemarketplace.app.ListingCache.AbsenceCheck;
import com.melbournemarketplace.app.ListingCache.Lease;
import com.melbournemarketplace.app.ListingCache.Revision;
import java.net.URI;
import java.net.http.HttpRequest;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "marketplace.listings.cache.fallback-concurrency=1")
class PublicDetailCacheTests extends ListingHttpSupport {
    private static final PostgreSQLContainer<?> database = new PostgreSQLContainer<>("postgres:17");
    private static final GenericContainer<?> redis = new GenericContainer<>("redis:7.4").withExposedPorts(6379);
    @Autowired ListingCache cache;
    @MockitoSpyBean DraftVersions versions;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        database.withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withPublishAllPorts(false)
                .withPortBindings(new PortBinding(Ports.Binding.bindIp("127.0.0.1"), ExposedPort.tcp(5432))));
        database.start();
        properties.add("spring.datasource.hikari.jdbc-url", database::getJdbcUrl);
        properties.add("spring.datasource.hikari.username", database::getUsername);
        properties.add("spring.datasource.hikari.password", database::getPassword);
        redis.withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withPublishAllPorts(false)
                .withPortBindings(new PortBinding(Ports.Binding.bindIp("127.0.0.1"), ExposedPort.tcp(6379))));
        redis.start();
        properties.add("marketplace.listings.cache.redis-address",
                () -> "redis://127.0.0.1:" + redis.getMappedPort(6379));
    }

    @AfterAll
    static void stop() {
        redis.stop();
        database.stop();
    }

    private JsonNode get(UUID id, String token, int status) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/listings/" + id));
        if (token != null) request.header("Authorization", "Bearer " + token);
        var response = api.send(request);
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
        if (status == 429) {
            error(response, 429, "RATE_LIMITED", true);
            return json.readTree(response.body());
        }
        return api.expect(response, status);
    }

    private UUID publish() throws Exception {
        var body = valid().put("brand", "Oak").put("originalPriceCents", 12345)
                .put("functionStatus", "PARTIAL").put("functionNote", "Missing drawer");
        body.putArray("deliveryModes").add("SELLER_DELIVERY").add("PICKUP");
        var id = draft(body);
        api.expect(command(id, "publish", 1, key), 200);
        // No signing configuration here. Exercise changing media readiness independently of content.
        jdbc.update("UPDATE photos SET image_status='DELETING',thumb_status='DELETING' WHERE owner_id=?", owner);
        return id;
    }

    @Test
    void aHitSkipsContentOnlyAndStillChecksMediaAndExpiry() throws Exception {
        var id = publish();
        clearInvocations(versions);
        var cold = get(id, null, 200);
        assertThat(cold.has("model")).isFalse();
        assertThat(cold.get("originalPriceCents").asLong()).isEqualTo(12345);
        assertThat(cold.get("deliveryModes").toString()).isEqualTo("[\"SELLER_DELIVERY\",\"PICKUP\"]");
        assertThat(get(id, null, 200)).isEqualTo(cold);
        verify(versions).content(id, 1);
        var revision = new Revision(id, 1, 2);
        assertThat(cache.read(revision)).isInstanceOf(ListingCache.Content.class);
        clearInvocations(versions);
        jdbc.update("UPDATE photos SET image_status='READY' WHERE owner_id=?", owner);
        get(id, null, 503);
        jdbc.update("UPDATE listings SET expires_at=clock_timestamp() WHERE id=?", id);
        get(id, null, 404);
        verify(versions, never()).content(id, 1);
    }

    @Test
    void onlyMissingRowsGetNegativeEntriesAndSellersBypassPublicContent() throws Exception {
        var id = publish();
        var missing = UUID.randomUUID();
        get(missing, null, 404);
        assertThat(cache.read(new AbsenceCheck(missing))).isEqualTo(ABSENT);
        get(id, access, 200);
        assertThat(cache.read(new Revision(id, 1, 2))).isEqualTo(MISS);
        api.expect(command(id, "unpublish", 2, UUID.randomUUID().toString()), 200);
        get(id, null, 404);
        assertThat(cache.read(new AbsenceCheck(id))).isEqualTo(MISS);
    }

    @Test
    void incompleteOrInvalidAttributesCannotReplaceTheDatabaseRepresentation() throws Exception {
        var id = publish();
        var expected = get(id, null, 200);
        var key = "v1:listing:public:" + id;
        var raw = redis.execInContainer("redis-cli", "--raw", "HGET", key, "payload").getStdout().strip();
        var old = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(raw);
        old.remove("attributes");
        clearInvocations(versions);
        for (var value : java.util.List.of("{", old.toString(), raw.replace("PARTIAL", "INVALID"))) {
            redis.execInContainer("redis-cli", "HSET", key, "payload", value);
            redis.execInContainer("redis-cli", "HPEXPIRE", key, "5000", "FIELDS", "1", "payload");
            assertThat(get(id, null, 200)).isEqualTo(expected);
        }
        verify(versions, org.mockito.Mockito.times(3)).content(id, 1);
    }

    @Test
    void aBusyRebuildLimitsConcurrentFallbackAndReleasesCapacity(@Autowired DataSource source) throws Exception {
        var id = publish();
        var revision = new Revision(id, 1, 2);
        var lease = (Lease) cache.begin(revision);
        try (var pool = Executors.newFixedThreadPool(2); var lock = source.getConnection()) {
            lock.setAutoCommit(false);
            try (var st = lock.prepareStatement("SELECT id FROM listings WHERE id=? FOR UPDATE")) {
                st.setObject(1, id);
                st.execute();
            }
            var waiting = pool.submit(() -> get(id, null, 200));
            try {
                var blocked = """
                        SELECT EXISTS(SELECT FROM pg_stat_activity WHERE wait_event_type='Lock'
                            AND query ILIKE '%FROM listings%FOR SHARE%')
                        """;
                for (int i = 0; i < 100 && !jdbc.queryForObject(blocked, Boolean.class); i++) Thread.sleep(10);
                assertThat(jdbc.queryForObject(blocked, Boolean.class)).isTrue();
                var error = pool.submit(() -> get(id, null, 429)).get(3, TimeUnit.SECONDS);
                assertThat(error.path("code").textValue()).isEqualTo("RATE_LIMITED");
                assertThat(error.path("retryable").asBoolean()).isTrue();
            } finally {
                lock.rollback();
            }
            assertThat(waiting.get(5, TimeUnit.SECONDS).get("title").asText()).isEqualTo("Desk");
        }
        cache.release(lease);
        get(id, null, 200);
    }
}
