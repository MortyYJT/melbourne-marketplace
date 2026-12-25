package com.melbournemarketplace.app;

import static org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
import static org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus.RECONSUME_LATER;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import com.melbournemarketplace.app.ListingCache.Revision;
import java.util.List;
import java.util.UUID;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyContext;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.common.message.MessageQueue;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.schemas=cache_listener",
        "spring.datasource.hikari.connection-init-sql=SET search_path TO cache_listener"
})
class ListingCacheListenerTests extends ListingHttpSupport {
    private static final PostgreSQLContainer<?> database = new PostgreSQLContainer<>("postgres:17");
    private static final GenericContainer<?> redis = new GenericContainer<>("redis:7.4").withExposedPorts(6379);
    @Autowired ApplicationContext app;
    @Autowired ListingCache cache;
    @Autowired ListingCacheListener listener;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        // Use a separate pool target so this extra Spring context cannot exhaust the shared test server.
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

    private ObjectNode published(UUID listing) throws Exception {
        api.expect(command(listing, "publish", 1, key), 200);
        return (ObjectNode) json.readTree(jdbc.queryForObject("""
                SELECT jsonb_build_object('eventId',event_id,'aggregateId',aggregate_id,'aggregateType',aggregate_type,
                    'eventType',event_type,'aggregateVersion',aggregate_version,'schemaVersion',schema_version,
                    'occurredAt',occurred_at,'correlationId',correlation_id,'payload',payload)::text
                FROM outbox WHERE aggregate_id=? AND event_type='ListingChanged'
                """, String.class, listing));
    }

    private void receive(String tag, String key, ObjectNode body, ConsumeConcurrentlyStatus status, int delay)
            throws Exception {
        var context = new ConsumeConcurrentlyContext(new MessageQueue());
        var message = new MessageExt();
        message.setKeys(key);
        message.setTags(tag);
        message.setBody(json.writeValueAsBytes(body));
        assertThat(listener.consumeMessage(List.of(message), context)).isEqualTo(status);
        assertThat(context.getDelayLevelWhenNextConsume()).isEqualTo(delay);
    }

    private int receipts(String event) {
        return jdbc.queryForObject("SELECT count(*) FROM inbox WHERE consumer='listing-cache-v1' AND event_id=?::uuid",
                Integer.class, event);
    }

    @Test
    void onlyAnExactCommittedFactCanAdvanceOrReplay() throws Exception {
        assertThat(app.getBeansOfType(DefaultMQPushConsumer.class)).isEmpty();
        assertThat(app.containsBean("listingCacheScan")).isFalse();
        var id = draft(valid());
        var fact = published(id);
        var key = fact.get("eventId").asText();
        var other = UUID.randomUUID();
        String tag = "ListingChanged";
        receive("ReservationCreated", key, fact, RECONSUME_LATER, -1);
        receive("ListingRenewed", key, fact, RECONSUME_LATER, -1);
        receive(tag, other.toString(), fact, RECONSUME_LATER, -1);
        receive(tag, key, fact.deepCopy().put("schemaVersion", 2), RECONSUME_LATER, -1);
        var redirect = fact.deepCopy().put("aggregateId", other.toString());
        redirect.withObject("/payload").put("listingId", other.toString());
        receive(tag, key, redirect, RECONSUME_LATER, -1);
        var higher = fact.deepCopy().put("aggregateVersion", 99);
        higher.withObject("/payload").put("readVersion", 99);
        receive(tag, key, higher, RECONSUME_LATER, -1);
        var modified = fact.deepCopy();
        modified.withObject("/payload").put("contentVersion", 2);
        receive(tag, key, modified, RECONSUME_LATER, -1);
        receive(tag, key, fact.deepCopy().put("correlationId", "other"), RECONSUME_LATER, -1);
        assertThat(receipts(key)).isZero();
        assertThat(cache.read(new Revision(other, 1, 1))).isEqualTo(ListingCache.Result.MISS);
        var old = new Revision(id, 1, 1);
        assertThat(cache.read(old)).isEqualTo(ListingCache.Result.MISS);
        receive(tag, key, fact, CONSUME_SUCCESS, 0);
        receive(tag, key, fact, CONSUME_SUCCESS, 0);
        receive(tag, key, redirect, RECONSUME_LATER, -1);
        assertThat(receipts(key)).isOne();
        assertThat(cache.read(old)).isEqualTo(ListingCache.Result.STALE);
        assertThat(cache.read(new Revision(id, 1, 2))).isEqualTo(ListingCache.Result.MISS);
    }

    @Test
    void missingSourceAndFailedReceiptCannotAcknowledgeUnprovenWork() throws Exception {
        var id = draft(valid());
        var fact = published(id);
        String tag = "ListingChanged";
        var missing = UUID.randomUUID().toString();
        receive(tag, missing, fact.deepCopy().put("eventId", missing), RECONSUME_LATER, -1);
        assertThat(receipts(missing)).isZero();
        var key = fact.get("eventId").asText();
        jdbc.execute("""
                CREATE FUNCTION reject_receipt() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'deferred test failure' USING ERRCODE='23514'; END $$;
                CREATE CONSTRAINT TRIGGER reject_receipt AFTER INSERT ON inbox
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION reject_receipt()
                """);
        try {
            receive(tag, key, fact, RECONSUME_LATER, 0);
            assertThat(receipts(key)).isZero();
            assertThat(cache.read(new Revision(id, 1, 1))).isEqualTo(ListingCache.Result.STALE);
        } finally {
            jdbc.execute("DROP TRIGGER reject_receipt ON inbox; DROP FUNCTION reject_receipt()");
        }
        receive(tag, key, fact, CONSUME_SUCCESS, 0);
        assertThat(receipts(key)).isOne();
    }
}
