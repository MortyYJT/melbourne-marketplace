package com.melbournemarketplace.poc;

import static org.junit.jupiter.api.Assertions.*;
import static org.awaitility.Awaitility.await;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import org.elasticsearch.client.ResponseException;
import co.elastic.clients.elasticsearch._types.VersionType;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.debezium.engine.ChangeEvent;
import io.debezium.engine.DebeziumEngine;
import io.debezium.engine.format.Json;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.http.HttpHost;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;

class CdcSearchTest {
    @TempDir Path storage;

    @Test
    void committedListingSnapshotsReachEsBeforeOffsetsAreAcknowledged() throws Exception {
        try (var pg = new PostgreSQLContainer<>("postgres:17").withCommand("postgres", "-c", "wal_level=logical");
             var es = new GenericContainer<>("docker.elastic.co/elasticsearch/elasticsearch:8.17.4")
                     .withExposedPorts(9200).withEnv("discovery.type", "single-node")
                     .withEnv("xpack.security.enabled", "false") // Disposable local PoC only.
                     .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m -XX:ActiveProcessorCount=2")
                     .withCreateContainerCmdModifier(c -> c.getHostConfig().withMemory(1280L * 1024 * 1024))
                     .waitingFor(Wait.forHttp("/").forPort(9200)).withStartupTimeout(Duration.ofMinutes(2))) {
            pg.start();
            es.start();
            try (Connection db = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
                 var transport = new RestClientTransport(RestClient.builder(new HttpHost(es.getHost(), es.getMappedPort(9200))).build(),
                         new JacksonJsonpMapper())) {
                var elastic = new ElasticsearchClient(transport);
                elastic.indices().create(i -> i.index("listing-poc"));
                String id = UUID.randomUUID().toString();
                // Incompressible text forces TOAST; a projection-only change must retain it.
                String description = java.util.stream.IntStream.range(0, 120).mapToObj(i -> UUID.randomUUID().toString()).reduce("", String::concat);
                try (var sql = db.createStatement()) {
                    sql.execute("CREATE TABLE listings (id uuid PRIMARY KEY, title text NOT NULL, description text NOT NULL, status text NOT NULL, archived boolean NOT NULL DEFAULT false, read_version bigint NOT NULL DEFAULT 1)");
                    sql.execute("ALTER TABLE listings REPLICA IDENTITY FULL");
                    sql.execute("CREATE FUNCTION bump_revision() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN NEW.read_version := OLD.read_version+1; RETURN NEW; END $$");
                    sql.execute("CREATE TRIGGER listing_revision BEFORE UPDATE ON listings FOR EACH ROW EXECUTE FUNCTION bump_revision()");
                    sql.execute("CREATE PUBLICATION m4_listing_poc FOR TABLE listings");
                }
                try (var insert = db.prepareStatement("INSERT INTO listings(id,title,description,status) VALUES (?::uuid,'Bicycle',?,'AVAILABLE')")) {
                    insert.setString(1, id); insert.setString(2, description); insert.executeUpdate();
                }
                var delivered = new LinkedBlockingQueue<JsonNode>();
                var failure = new AtomicReference<Throwable>();
                var heartbeats = new AtomicInteger();
                ObjectMapper json = new ObjectMapper();
                Properties config = new Properties();
                config.setProperty("name", "m4-poc");
                config.setProperty("connector.class", "io.debezium.connector.postgresql.PostgresConnector");
                config.setProperty("database.hostname", pg.getHost());
                config.setProperty("database.port", pg.getMappedPort(5432).toString());
                config.setProperty("database.user", pg.getUsername());
                config.setProperty("database.password", pg.getPassword());
                config.setProperty("database.dbname", pg.getDatabaseName());
                config.setProperty("topic.prefix", "m4");
                config.setProperty("plugin.name", "pgoutput");
                config.setProperty("slot.name", "m4_listing_poc");
                config.setProperty("publication.name", "m4_listing_poc");
                config.setProperty("publication.autocreate.mode", "disabled");
                config.setProperty("table.include.list", "public.listings");
                config.setProperty("snapshot.mode", "initial");
                config.setProperty("offset.storage", "org.apache.kafka.connect.storage.FileOffsetBackingStore");
                config.setProperty("offset.storage.file.filename", storage.resolve("offsets.dat").toString());
                config.setProperty("offset.flush.interval.ms", "100");
                config.setProperty("status.update.interval.ms", "100");
                config.setProperty("heartbeat.interval.ms", "100");
                config.setProperty("converter.schemas.enable", "false");
                config.setProperty("record.processing.threads", "1");
                config.setProperty("record.processing.order", "ORDERED");
                long v4Lsn;
                try (var executor = Executors.newSingleThreadExecutor();
                     var engine = DebeziumEngine.create(Json.class).using(config)
                        .using((success, message, error) -> { if (!success) failure.set(error == null ? new IllegalStateException(message) : error); })
                        .notifying((java.util.List<ChangeEvent<String, String>> batch, DebeziumEngine.RecordCommitter<ChangeEvent<String, String>> committer) -> {
                            for (var event : batch) {
                                try {
                                    if (event.destination().equals("__debezium-heartbeat.m4")) {
                                        committer.markProcessed(event);
                                        heartbeats.incrementAndGet();
                                        continue;
                                    }
                                    JsonNode envelope = json.readTree(event.value());
                                    JsonNode after = envelope.path("after");
                                    elastic.index(i -> i.index("listing-poc").id(after.path("id").asText())
                                            .version(after.path("read_version").asLong()).versionType(VersionType.External)
                                            .document(json.convertValue(after, java.util.Map.class)));
                                    committer.markProcessed(event); // Only after a successful ES response.
                                    delivered.add(envelope);
                                } catch (Exception exception) { throw new IllegalStateException(exception); }
                            }
                            committer.markBatchFinished();
                        }).build()) {
                    executor.submit(engine);
                    check(delivered, failure, 1, "r", description);
                    try (var sql = db.createStatement()) { sql.execute("UPDATE listings SET title='Updated bicycle' WHERE id='" + id + "'"); }
                    check(delivered, failure, 2, "u", description);
                    try (var sql = db.createStatement()) { sql.execute("UPDATE listings SET status='RESERVED' WHERE id='" + id + "'"); }
                    check(delivered, failure, 3, "u", description);
                    try (var sql = db.createStatement()) { sql.execute("UPDATE listings SET archived=true WHERE id='" + id + "'"); }
                    v4Lsn = check(delivered, failure, 4, "u", description);
                    var old = assertThrows(ResponseException.class, () -> elastic.index(i -> i.index("listing-poc").id(id)
                            .version(2L).versionType(VersionType.External).document(java.util.Map.of("title", "old"))));
                    assertEquals(409, old.getResponse().getStatusLine().getStatusCode());
                    var stored = elastic.get(g -> g.index("listing-poc").id(id), java.util.Map.class);
                    assertEquals(4L, stored.version());
                    assertEquals(true, stored.source().get("archived"));
                    assertNull(failure.get());
                    long targetLsn = v4Lsn;
                    await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> confirmedLsn(db, targetLsn));
                }
                assertTrue(Files.size(storage.resolve("offsets.dat")) > 0);
                String confirmed = confirmedLsn(db, v4Lsn);
                assertTrue(heartbeats.get() > 0);
                System.out.println("POC PASS PostgreSQL " + db.getMetaData().getDatabaseProductVersion() + " / Debezium 3.2.4.Final: snapshot r:v1, updates u:v2,v3,v4, unchanged TOAST retained, pgoutput confirmed_flush_lsn=" + confirmed + " >= v4 source.lsn=" + v4Lsn + " after engine close, offset file persisted, heartbeats ACKed without ES writes");
                System.out.println("POC PASS Elasticsearch " + elastic.info().version().number() + " / Java client 8.17.4: CDC writes acknowledged, v2 rejected after v4 (409), archived v4 retained");
            }
        }
    }
    private String confirmedLsn(Connection db, long targetLsn) throws Exception {
        try (var sql = db.prepareStatement("SELECT plugin, confirmed_flush_lsn::text, pg_wal_lsn_diff(confirmed_flush_lsn,'0/0') >= ? FROM pg_replication_slots WHERE slot_name='m4_listing_poc'")) {
            sql.setLong(1, targetLsn);
            try (var result = sql.executeQuery()) {
                assertTrue(result.next()); assertEquals("pgoutput", result.getString(1));
                assertTrue(result.getBoolean(3), "confirmed LSN " + result.getString(2) + " must cover v4 source LSN " + targetLsn);
                return result.getString(2);
            }
        }
    }
    private long check(LinkedBlockingQueue<JsonNode> queue, AtomicReference<Throwable> failure, int version, String op, String description) throws Exception {
        JsonNode event = queue.poll(40, TimeUnit.SECONDS);
        assertNull(failure.get(), () -> "Engine failure: " + failure.get());
        assertNotNull(event, "CDC event did not arrive");
        assertEquals(op, event.path("op").asText());
        assertEquals(version, event.path("after").path("read_version").asLong());
        assertEquals(description, event.path("after").path("description").asText());
        long lsn = event.path("source").path("lsn").asLong();
        assertTrue(lsn > 0);
        return lsn;
    }
}
