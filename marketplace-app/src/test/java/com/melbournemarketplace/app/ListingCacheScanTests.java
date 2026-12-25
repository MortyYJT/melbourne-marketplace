package com.melbournemarketplace.app;

import static com.melbournemarketplace.app.ListingCache.Result.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import com.melbournemarketplace.app.ListingCache.Lease;
import com.melbournemarketplace.app.ListingCache.Revision;
import com.melbournemarketplace.common.Outbox;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.schemas=listing_cache_scan",
        "spring.datasource.hikari.connection-init-sql=SET search_path TO listing_cache_scan",
        "marketplace.listings.cache.scan.enabled=true",
        "marketplace.listings.cache.scan.interval=100ms",
        "marketplace.listings.cache.scan.page-size=1"
})
class ListingCacheScanTests extends ListingHttpSupport {
    private static final GenericContainer<?> listings = new GenericContainer<>("redis:7.4").withExposedPorts(6379);
    @Autowired ListingCache cache;
    @Autowired Outbox outbox;

    @DynamicPropertySource
    static void cacheAddress(DynamicPropertyRegistry properties) {
        listings.withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withPublishAllPorts(false)
                .withPortBindings(new PortBinding(Ports.Binding.bindIp("127.0.0.1"), ExposedPort.tcp(6379))));
        listings.start();
        properties.add("marketplace.listings.cache.redis-address",
                () -> "redis://127.0.0.1:" + listings.getMappedPort(6379));
    }

    @AfterAll
    static void stop() {
        listings.stop();
    }

    @Test
    void publicationRenewalAndSellerWithdrawalFenceOldLoadsWithoutPublishing() throws Exception {
        var id = draft(valid());
        var first = new Revision(id, 1, 1);
        var lease = (Lease) cache.begin(first);
        api.expect(command(id, "publish", 1, key), 200);
        await(id, 2);
        assertThat(cache.release(lease)).isEqualTo(LOST);
        api.expect(command(id, "renew", 2, UUID.randomUUID().toString()), 200);
        await(id, 3);
        api.expect(command(id, "unpublish", 3, UUID.randomUUID().toString()), 200);
        await(id, 4);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM outbox WHERE aggregate_id=? AND deliver_at IS NULL
                AND status='PENDING' AND attempts=0
                """, Integer.class, id)).isEqualTo(3);
    }

    @Test
    void aLateCommitAndMalformedHeadCannotHideExhaustedOrAlreadySentEvents(@Autowired DataSource source)
            throws Exception {
        var late = UUID.randomUUID();
        var last = UUID.randomUUID();
        var bad = UUID.randomUUID();
        try (var connection = source.getConnection(); var insert = connection.prepareStatement("""
                INSERT INTO outbox(event_id,aggregate_id,aggregate_type,aggregate_version,event_type,
                    payload,correlation_id,status,attempts,last_error)
                VALUES (?,?,'LISTING',2,'ListingOfflined',jsonb_build_object('listingId',?::uuid,
                    'contentVersion',1,'readVersion',2,'expiryGeneration',1,'reason','COMPLETION_TIMEOUT'),
                    'scan','FAILED',4,'RETRY_EXHAUSTED')
                """)) {
            connection.setAutoCommit(false);
            insert.setObject(1, new UUID(0, 1));
            insert.setObject(2, late);
            insert.setObject(3, late);
            assertThat(insert.executeUpdate()).isOne();
            jdbc.update("""
                    INSERT INTO outbox(event_id,aggregate_id,aggregate_type,aggregate_version,event_type,
                        payload,correlation_id,status)
                    VALUES (?,?,'LISTING',2,'ListingChanged','{}','scan','PENDING')
                    """, new UUID(0, 2), bad);
            var event = new UUID(0, 3);
            jdbc.update("INSERT INTO inbox(consumer,event_id) VALUES ('immediate-v1',?)", event);
            outbox.listingEvent(event, last, 1, 2, 1, "ListingChanged", "RESERVED", "scan");
            jdbc.update("UPDATE outbox SET status='SENT',sent_at=now() WHERE event_id=?", event);
            await(last, 2);
            assertThat(cache.read(new Revision(late, 1, 1))).isEqualTo(MISS);
            connection.commit();
        }
        await(late, 2);
        assertThat(cache.read(new Revision(bad, 1, 1))).isEqualTo(MISS);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inbox WHERE event_id=?", Integer.class, new UUID(0, 2)))
                .isZero();
    }

    @Test
    void failedInboxCommitLeavesTheFenceAndRetryPreservesNewerContent() throws Exception {
        var id = UUID.randomUUID();
        var event = UUID.randomUUID();
        var old = new Revision(id, 1, 1);
        var newer = new Revision(id, 1, 3);
        var content = new ListingCache.Content(newer, "Desk", "Oak", leaf, suburb, "FIXED", 100);
        jdbc.execute("""
                CREATE SEQUENCE cache_commit_attempt;
                CREATE FUNCTION fail_cache_receipt() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF NEW.event_id='%s' THEN
                        PERFORM nextval('cache_commit_attempt');
                        RAISE EXCEPTION 'deferred test failure' USING ERRCODE='23514';
                    END IF;
                    RETURN NEW;
                END $$;
                CREATE CONSTRAINT TRIGGER fail_cache_receipt AFTER INSERT ON inbox
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION fail_cache_receipt()
                """.formatted(event));
        try {
            outbox.listingEvent(event, id, 1, 2, 2, "ListingChanged", "PUBLISHED", "scan");
            // A sequence increment survives rollback and proves the commit trigger actually fired.
            var called = "SELECT is_called FROM cache_commit_attempt";
            for (int i = 0; i < 80 && !jdbc.queryForObject(called, Boolean.class); i++) Thread.sleep(50);
            assertThat(jdbc.queryForObject(called, Boolean.class)).isTrue();
            assertThat(cache.read(old)).isEqualTo(STALE);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM inbox WHERE event_id=?", Integer.class, event))
                    .isZero();
            assertThat(cache.fill((Lease) cache.begin(newer), content)).isEqualTo(STORED);
        } finally {
            jdbc.execute("DROP TRIGGER fail_cache_receipt ON inbox; DROP FUNCTION fail_cache_receipt();"
                    + " DROP SEQUENCE cache_commit_attempt");
        }
        await(id, 2);
        assertThat(cache.read(newer)).isEqualTo(content);
    }

    private void await(UUID id, long version) throws InterruptedException {
        for (int i = 0; i < 80; i++) {
            if (jdbc.queryForObject("""
                    SELECT count(*) FROM outbox o JOIN inbox i USING(event_id)
                    WHERE i.consumer='listing-cache-v1' AND o.aggregate_id=? AND o.aggregate_version=?
                    """, Integer.class, id, version) == 1) {
                assertThat(cache.read(new Revision(id, 1, version - 1))).isEqualTo(STALE);
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("No committed cache invalidation for version " + version);
    }
}
