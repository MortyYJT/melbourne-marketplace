package com.melbournemarketplace.trade;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.Ids;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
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

@SpringBootTest
class OutboxMqIT extends TradeInfrastructureTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ObjectMapper json;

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
                    .withCopyFileToContainer(MountableFile.forHostPath(Path.of("../deploy/rocketmq-broker.conf")),"/tmp/source.conf")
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
                jdbc.update("INSERT INTO outbox(event_id,aggregate_type,aggregate_id,aggregate_version,event_type,schema_version,payload,occurred_at,correlation_id) VALUES (?,'TradableListing',?,2,'ListingTradabilityChanged',1,?::jsonb,clock_timestamp(),'mq-it')",event,id,payload);
                var publisher=new OutboxPublisher(jdbc,transactions,new RocketOutboxSender(template,json));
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
                System.out.println("MQ E2E PASS: broker failure -> retry -> SENT -> Listing RESERVED/inbox commit");
            } finally {template.destroy();process.destroy();if(!process.waitFor(10,TimeUnit.SECONDS))process.destroyForcibly();}
        }
    }
}
