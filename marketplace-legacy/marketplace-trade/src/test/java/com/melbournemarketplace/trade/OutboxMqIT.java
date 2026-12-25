package com.melbournemarketplace.trade;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.Ids;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.containers.*;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.MountableFile;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

@org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability
@SpringBootTest(properties={"marketplace.trade.reservation-ttl=${concurrency.mq.ttl:15s}","management.tracing.enabled=true","management.tracing.sampling.probability=1","management.otlp.tracing.export.enabled=false"})
class OutboxMqIT extends TradeInfrastructureTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ObjectMapper json;
    @Autowired com.melbournemarketplace.common.MessageTelemetry telemetry;
    @Autowired io.micrometer.tracing.Tracer tracer;
    @Autowired io.micrometer.core.instrument.MeterRegistry meters;
    @Autowired ExpiryInbox expiryInbox;
    @Autowired OfferService offers;
    @Autowired TradeService trades;

    @Test void realOutboxReachesListingThroughRocketMqAndRetriesAfterBrokerFailure() throws Exception {
        jdbc.update("DELETE FROM outbox");
        try(var network=Network.newNetwork();
            var namesrv=new FixedHostPortGenericContainer<>("apache/rocketmq:5.3.2")
                    .withFixedExposedPort(19876,9876).withNetwork(network).withNetworkAliases("namesrv")
                    .withEnv("JAVA_OPT_EXT","-Xms32m -Xmx48m -Xmn16m -XX:-UseConcMarkSweepGC -XX:+UseSerialGC -XX:MaxDirectMemorySize=16m -XX:ActiveProcessorCount=2")
                    .withCommand("sh","mqnamesrv").waitingFor(Wait.forLogMessage(".*Name Server boot success.*\\n",1));
            var broker=new FixedHostPortGenericContainer<>("apache/rocketmq:5.3.2")
                    .withFixedExposedPort(11911,11911).withFixedExposedPort(11909,11909).withNetwork(network).withEnv("NAMESRV_ADDR","namesrv:9876")
                    .withEnv("JAVA_OPT_EXT","-Xms96m -Xmx128m -Xmn32m -XX:-UseG1GC -XX:+UseSerialGC -XX:MaxDirectMemorySize=64m -XX:ActiveProcessorCount=2")
                    .withCopyFileToContainer(MountableFile.forHostPath(Path.of("../../deploy/rocketmq-broker.conf")),"/tmp/source.conf")
                    .withCommand("sh","-c","cat /tmp/source.conf > /tmp/broker.conf; printf '\\nlistenPort=11911\\nbrokerIP1=127.0.0.1\\n' >> /tmp/broker.conf; exec sh mqbroker -c /tmp/broker.conf")
                    .waitingFor(Wait.forLogMessage(".*The broker.*boot success.*\\n",1)).withStartupTimeout(Duration.ofMinutes(2));
            var pg=new PostgreSQLContainer<>("postgres:17");
            var redis=new GenericContainer<>("redis:7.4").withExposedPorts(6379)) {
            namesrv.start();broker.start();pg.start();redis.start();
            var created=broker.execInContainer("env","JAVA_OPT_EXT=-Xms32m -Xmx64m","sh","mqadmin","updateTopic","-n","namesrv:9876","-b","127.0.0.1:11911","-t","trade_listing_tradability_v1","-r","1","-w","1");
            assertThat(created.getExitCode()).as(created.getStderr()).isZero();
            var listing=new JdbcTemplate(new DriverManagerDataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword()));
            Path log=Path.of("target/outbox-listing.log");
            var process=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),"-Xmx128m","-jar","../marketplace-listing/target/marketplace-listing-0.1.0-SNAPSHOT.jar",
                    "--management.tracing.enabled=true","--management.tracing.sampling.probability=1","--management.otlp.tracing.export.enabled=false",
                    "--server.port=0","--spring.datasource.url="+pg.getJdbcUrl(),"--spring.datasource.username="+pg.getUsername(),"--spring.datasource.password="+pg.getPassword(),
                    "--marketplace.redis.address=redis://"+redis.getHost()+":"+redis.getMappedPort(6379),
                    "--marketplace.mq.enabled=true","--marketplace.mq.name-server=127.0.0.1:19876")
                    .redirectErrorStream(true).redirectOutput(log.toFile()).start();
            var template=new RocketMQTemplate();
            try {
                await().atMost(Duration.ofSeconds(60)).until(() -> java.nio.file.Files.readString(log).contains("Started ListingApplication"));
                var producer=new DefaultMQProducer("outbox-it-"+Ids.newId());producer.setNamesrvAddr("127.0.0.1:19876");producer.setRetryTimesWhenSendFailed(0);producer.setSendMsgTimeout(1000);
                template.setProducer(producer);template.afterPropertiesSet();
                await().atMost(Duration.ofSeconds(45)).ignoreExceptions().until(() -> !producer.fetchPublishMessageQueues("trade_listing_tradability_v1").isEmpty());
                var id=Ids.newId();var seller=Ids.newId();var event=Ids.newId();
                listing.update("INSERT INTO listings VALUES (?,?,'Desk','Desk','furniture','GOOD',100,ARRAY['image'],'Carlton','AVAILABLE',1,1,false,clock_timestamp(),clock_timestamp())",id,seller);
                String payload=json.createObjectNode().put("eventId",event.toString()).put("eventType","ListingTradabilityChanged")
                        .put("schemaVersion",1).put("aggregateType","TradableListing").put("listingId",id.toString())
                        .put("sellerId",seller.toString()).put("status","RESERVED").put("activeTradeId",Ids.newId().toString())
                        .put("version",2).put("occurredAt",Instant.now().toString()).put("correlationId","mq-it").toString();
                var root=tracer.nextSpan().name("originating-request").start();
                String savedContext;
                try(var scope=tracer.withSpan(root)) { savedContext=json.writeValueAsString(telemetry.capture()); }
                finally { root.end(); }
                jdbc.update("INSERT INTO outbox(event_id,aggregate_type,aggregate_id,aggregate_version,event_type,schema_version,payload,occurred_at,correlation_id,trace_context) VALUES (?,'TradableListing',?,2,'ListingTradabilityChanged',1,?::jsonb,clock_timestamp(),'mq-it',?::jsonb)",event,id,payload,savedContext);
                var publisher=new OutboxPublisher(jdbc,transactions,new RocketOutboxSender(template,json,telemetry,meters));
                // Stop/start the same broker process: durable store and routes remain intact.
                broker.getDockerClient().stopContainerCmd(broker.getContainerId()).exec();
                publisher.poll();
                assertThat(jdbc.queryForObject("SELECT status FROM outbox WHERE event_id=?",String.class,event)).isEqualTo("PENDING");
                broker.getDockerClient().startContainerCmd(broker.getContainerId()).exec();
                await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(2)).ignoreExceptions().until(() -> {
                    try(var socket=new java.net.Socket("127.0.0.1",11911)) {
                        return producer.getDefaultMQProducerImpl().getmQClientFactory()
                                .updateTopicRouteInfoFromNameServer("trade_listing_tradability_v1");
                    }
                });
                await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(2)).ignoreExceptions().untilAsserted(() -> {
                    jdbc.update("UPDATE outbox SET next_attempt_at=clock_timestamp() WHERE event_id=?",event);
                    publisher.poll();
                    assertThat(jdbc.queryForObject("SELECT status FROM outbox WHERE event_id=?",String.class,event)).isEqualTo("SENT");
                });
                await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> assertThat(listing.queryForObject("SELECT status FROM listings WHERE id=?",String.class,id)).isEqualTo("RESERVED"));
                assertThat(listing.queryForObject("SELECT count(*) FROM inbox WHERE event_id=?",Integer.class,event)).isEqualTo(1);
                await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
                    String line=java.nio.file.Files.readAllLines(log).stream().filter(text->text.contains("Inbox processed") && text.contains(event.toString())).findFirst().orElseThrow();
                    assertThat(line).contains(root.context().traceId()).contains("mq-it");
                });
                System.out.println("TRACE MQ PASS: originating traceId="+root.context().traceId()+" persisted -> producer properties -> Listing consumer MDC");
                System.out.println("MQ E2E PASS: broker failure -> retry -> SENT -> Listing RESERVED/inbox commit");
                for(String topic:java.util.List.of("trade_expiration_v1","trade_lifecycle_v1")) {
                    var topicResult=broker.execInContainer("env","JAVA_OPT_EXT=-Xms32m -Xmx64m","sh","mqadmin","updateTopic",
                            "-n","namesrv:9876","-b","127.0.0.1:11911","-t",topic,"-r","1","-w","1");
                    assertThat(topicResult.getExitCode()).as(topicResult.getStderr()).isZero();
                    await().atMost(Duration.ofSeconds(30)).ignoreExceptions()
                            .until(()->!producer.fetchPublishMessageQueues(topic).isEmpty());
                }
                var consumer=new ExpiryInboxConfiguration().expiryConsumer("127.0.0.1:19876",expiryInbox,json,telemetry);
                assertThat(consumer.getMaxReconsumeTimes()).isEqualTo(16);
                consumer.start();
                try {
                    UUID listingId=Ids.newId(),owner=Ids.newId(),buyer=Ids.newId();
                    jdbc.update("INSERT INTO tradable_listings VALUES (?,?,'ELIGIBLE',NULL,1,clock_timestamp())",listingId,owner);
                    listing.update("INSERT INTO listings VALUES (?,?,'Chair','Chair','furniture','GOOD',1200,ARRAY['image'],'Carlton','AVAILABLE',1,1,false,clock_timestamp(),clock_timestamp())",listingId,owner);
                    var offer=json.readValue(offers.execute(listingId,buyer,UUID.randomUUID(),OfferExecution.Operation.SUBMIT,1200L).body(),Offer.class);
                    var trade=json.readValue(offers.execute(offer.id(),owner,UUID.randomUUID(),OfferExecution.Operation.ACCEPT,null).body(),TradeView.class);
                    UUID expiryEvent=jdbc.queryForObject("SELECT event_id FROM outbox WHERE aggregate_id=? AND event_type='TradeExpirationCheckRequested'",UUID.class,trade.id());
                    boolean recovery=Boolean.getBoolean("concurrency.mq");
                    UUID reservationEvent=jdbc.queryForObject("SELECT event_id FROM outbox WHERE aggregate_id=?",UUID.class,listingId);
                    if(recovery) {
                        // Projection cannot apply yet; the Trade reservation must remain committed and recoverable.
                        listing.update("DELETE FROM listings WHERE id=?",listingId);
                        var lostAck=new java.util.concurrent.atomic.AtomicBoolean(true);
                        var sender=new RocketOutboxSender(template,json,telemetry,meters);
                        new OutboxPublisher(jdbc,transactions,message->{
                            sender.send(message);
                            if(message.eventId().equals(reservationEvent) && lostAck.getAndSet(false))
                                throw new IllegalStateException("test: broker accepted send, acknowledgement lost");
                        }).poll();
                        await().atMost(Duration.ofSeconds(10)).until(()->java.nio.file.Files.readString(log).contains("Unknown listing or mismatched seller"));
                        assertThat(jdbc.queryForObject("SELECT status FROM outbox WHERE event_id=?",String.class,reservationEvent)).isEqualTo("PENDING");
                        assertThat(listing.queryForObject("SELECT count(*) FROM inbox WHERE event_id=?",Integer.class,reservationEvent)).isZero();
                        TradeInvariants.check(jdbc,json,listingId,1,"TradeReserved");
                        listing.update("INSERT INTO listings VALUES (?,?,'Chair','Chair','furniture','GOOD',9999,ARRAY['image'],'Carlton','AVAILABLE',1,1,false,clock_timestamp(),clock_timestamp())",listingId,owner);
                        jdbc.update("UPDATE outbox SET next_attempt_at=clock_timestamp() WHERE event_id=?",reservationEvent);
                        publisher.poll();
                        assertThat(jdbc.queryForObject("SELECT status FROM outbox WHERE event_id=?",String.class,reservationEvent)).isEqualTo("SENT");
                        assertThat(jdbc.queryForObject("SELECT status FROM outbox WHERE event_id=?",String.class,expiryEvent)).isEqualTo("SENT");
                    } else {publisher.poll();}
                    assertThat(trades.get(trade.id(),buyer).status()).isEqualTo("RESERVED");
                    assertThat(jdbc.queryForObject("SELECT count(*) FROM inbox WHERE event_id=?",Integer.class,expiryEvent)).isZero();
                    await().atMost(Duration.ofSeconds(60)).untilAsserted(()-> {
                        var cancelled=trades.get(trade.id(),buyer);
                        assertThat(cancelled.cancellationReason()).isEqualTo("PAYMENT_TIMEOUT");
                        assertThat(cancelled.cancelledAt()).isAfterOrEqualTo(trade.paymentDueAt());
                        assertThat(jdbc.queryForObject("SELECT count(*) FROM inbox WHERE event_id=?",Integer.class,expiryEvent)).isEqualTo(1);
                        assertThat(jdbc.queryForObject("SELECT status FROM tradable_listings WHERE listing_id=?",String.class,listingId)).isEqualTo("ELIGIBLE");
                    });
                    publisher.poll();
                    await().atMost(Duration.ofSeconds(30)).untilAsserted(()-> {
                        assertThat(listing.queryForObject("SELECT status FROM listings WHERE id=?",String.class,listingId)).isEqualTo("AVAILABLE");
                        assertThat(listing.queryForObject("SELECT tradability_version FROM listings WHERE id=?",Long.class,listingId)).isEqualTo(3);
                    });
                    assertThat(listing.queryForObject("SELECT count(*) FROM inbox WHERE event_id=?",Integer.class,reservationEvent)).isEqualTo(1);
                    // Redelivery after a lost consumer ACK uses the same event ID and creates no second release.
                    if(recovery) expiryInbox.accept(json.readValue(jdbc.queryForObject("SELECT payload::text FROM outbox WHERE event_id=?",String.class,expiryEvent),ExpiryEvent.class));
                    TradeInvariants.check(jdbc,json,listingId,2,"TradeReserved","TradeCancelled");
                    if(recovery) System.out.println("MQ RECOVERY PASS: committed reservation survives projection failure and lost send/consumer ACKs");
                    System.out.println("MQ EXPIRY PASS: accept -> exact dueAt timer -> Trade CANCELLED/PAYMENT_TIMEOUT + inbox -> Listing AVAILABLE v3");
                } finally {consumer.shutdown();}
            } finally {template.destroy();process.destroy();if(!process.waitFor(10,TimeUnit.SECONDS))process.destroyForcibly();}
        }
    }
}
