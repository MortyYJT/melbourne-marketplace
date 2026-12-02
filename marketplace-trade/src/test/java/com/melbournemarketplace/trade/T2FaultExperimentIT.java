package com.melbournemarketplace.trade;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.Ids;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.*;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.MountableFile;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

@SpringBootTest
class T2FaultExperimentIT extends TradeInfrastructureTest {
    @Autowired JdbcTemplate trade;
    @Autowired ObjectMapper json;
    @Autowired TradabilityService authority;
    @Autowired OfferService offers;
    @Autowired TradeService trades;
    final int size=Integer.getInteger("t2.trades",200);
    final int outageMinutes=Integer.getInteger("t2.broker-minutes",1);
    final Path logs=Path.of("target/t2-round1"),results=Path.of("../docs/experiments/results/t2-round1");
    Process publisher,consumer;
    JdbcTemplate listing;
    PostgreSQLContainer<?> listingPg;
    GenericContainer<?> redis;
    String address="127.0.0.1:39876";

    List<String> javaCommand() {
        return new ArrayList<>(List.of(Path.of(System.getProperty("java.home"),"bin","java").toString(),"-Xmx160m","-XX:MaxDirectMemorySize=32m"));
    }
    Process startPublisher(String mode) throws Exception {
        Files.deleteIfExists(logs.resolve("ready"));
        var command=javaCommand();command.addAll(List.of("-Dt2.worker.dir="+logs,"-Dt2.worker.mode="+mode,"-cp",System.getProperty("java.class.path"),T2PublisherWorker.class.getName(),
                "--spring.main.web-application-type=none","--spring.main.banner-mode=off",
                "--spring.datasource.url="+POSTGRES.getJdbcUrl(),"--spring.datasource.username="+POSTGRES.getUsername(),"--spring.datasource.password="+POSTGRES.getPassword(),
                "--marketplace.mq.enabled=false","--marketplace.trade.expiry-scan.enabled=false"));
        var process=new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(logs.resolve("publisher-"+mode+".log").toFile()).start();
        await().atMost(Duration.ofSeconds(45)).until(()->Files.exists(logs.resolve("ready")) || !process.isAlive());
        assertThat(process.isAlive()).as("publisher startup; inspect %s",logs).isTrue();
        return process;
    }
    Process startConsumer() throws Exception {
        Path jar=Path.of("../marketplace-listing/target/marketplace-listing-"+System.getProperty("listing.version")+".jar");
        assertThat(jar).isRegularFile();Path log=logs.resolve("listing.log");
        var command=javaCommand();command.addAll(List.of("-jar",jar.toString(),"--server.port=0",
                "--spring.datasource.url="+listingPg.getJdbcUrl(),"--spring.datasource.username="+listingPg.getUsername(),"--spring.datasource.password="+listingPg.getPassword(),
                "--marketplace.redis.address=redis://"+redis.getHost()+":"+redis.getMappedPort(6379),
                "--marketplace.mq.enabled=true","--marketplace.mq.name-server="+address));
        var process=new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        await().atMost(Duration.ofSeconds(45)).until(()->Files.readString(log).contains("Started ListingApplication") || !process.isAlive());
        assertThat(process.isAlive()).as("Listing startup; inspect %s",log).isTrue();return process;
    }
    static void stop(Process process) throws Exception {
        if(process!=null && process.isAlive()) {process.destroy();if(!process.waitFor(10,TimeUnit.SECONDS))process.destroyForcibly().waitFor();}
    }
    void seed(List<UUID> ids) throws Exception {
        for(int i=0;i<ids.size();i++) {
            UUID id=ids.get(i),seller=Ids.newId(),buyer=Ids.newId();
            listing.update("INSERT INTO listings VALUES (?,?,'Desk','Desk','furniture','GOOD',9999,ARRAY['image'],'Carlton','DRAFT',1,0,false,clock_timestamp(),clock_timestamp())",id,seller);
            authority.command(id,UUID.randomUUID(),new EligibilityCommand(seller,true,0L));
            var offer=json.readValue(offers.execute(id,buyer,UUID.randomUUID(),OfferExecution.Operation.SUBMIT,1200L+i).body(),Offer.class);
            var reservation=json.readValue(offers.execute(offer.id(),seller,UUID.randomUUID(),OfferExecution.Operation.ACCEPT,null).body(),TradeView.class);
            assertThat(trades.execute(reservation.id(),buyer,UUID.randomUUID(),TradeExecution.Operation.PAY).status()).isEqualTo(200);
            assertThat(trades.execute(reservation.id(),buyer,UUID.randomUUID(),TradeExecution.Operation.CANCEL).status()).isEqualTo(200);
        }
    }
    void auditTables() {
        listing.execute("CREATE TABLE t2_projection_audit(listing_id uuid,version bigint)");
        listing.execute("CREATE FUNCTION t2_track_projection() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF OLD.tradability_version <> NEW.tradability_version THEN INSERT INTO t2_projection_audit VALUES(NEW.id,NEW.tradability_version); END IF; RETURN NEW; END $$");
        listing.execute("CREATE TRIGGER t2_projection AFTER UPDATE ON listings FOR EACH ROW EXECUTE FUNCTION t2_track_projection()");
        listing.execute("CREATE TABLE t2_deliveries(event_id uuid)");
        listing.execute("CREATE FUNCTION t2_track_delivery() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN INSERT INTO t2_deliveries VALUES(NEW.event_id); RETURN NEW; END $$");
        listing.execute("CREATE TRIGGER t2_delivery BEFORE INSERT ON inbox FOR EACH ROW EXECUTE FUNCTION t2_track_delivery()");
    }
    @Test void roundOne() throws Exception {
        Files.createDirectories(logs);Files.createDirectories(results);
        Files.writeString(results.resolve("measurements.csv"),"phase,trades,outbox_events,projection_events,pre_recovery_seconds,peak_unprocessed,peak_unsent,recovery_seconds,unprocessed,unsent,duplicate_effects,retries,p50_ms,p95_ms,p99_ms,max_ms\n");
        try(var network=Network.newNetwork();
            var namesrv=new FixedHostPortGenericContainer<>("apache/rocketmq:5.3.2").withFixedExposedPort(39876,9876).withNetwork(network).withNetworkAliases("namesrv")
                    .withEnv("JAVA_OPT_EXT","-Xms32m -Xmx48m -Xmn16m -XX:-UseConcMarkSweepGC -XX:+UseSerialGC -XX:MaxDirectMemorySize=16m -XX:ActiveProcessorCount=2")
                    .withCommand("sh","mqnamesrv").waitingFor(Wait.forLogMessage(".*Name Server boot success.*\\n",1));
            var broker=new FixedHostPortGenericContainer<>("apache/rocketmq:5.3.2").withFixedExposedPort(33911,33911).withFixedExposedPort(33909,33909).withNetwork(network)
                    .withEnv("NAMESRV_ADDR","namesrv:9876").withEnv("JAVA_OPT_EXT","-Xms96m -Xmx128m -Xmn32m -XX:-UseG1GC -XX:+UseSerialGC -XX:MaxDirectMemorySize=64m -XX:ActiveProcessorCount=2")
                    .withCopyFileToContainer(MountableFile.forHostPath(Path.of("../deploy/rocketmq-broker.conf")),"/tmp/source.conf")
                    .withCommand("sh","-c","cat /tmp/source.conf >/tmp/broker.conf; printf '\\nlistenPort=33911\\nbrokerIP1=127.0.0.1\\n' >>/tmp/broker.conf; exec sh mqbroker -c /tmp/broker.conf")
                    .waitingFor(Wait.forLogMessage(".*The broker.*boot success.*\\n",1)).withStartupTimeout(Duration.ofMinutes(2));
            var pg=new PostgreSQLContainer<>("postgres:17").withCommand("postgres","-c","track_commit_timestamp=on");
            var cache=new GenericContainer<>("redis:7.4").withExposedPorts(6379)) {
            namesrv.start();broker.start();pg.start();cache.start();listingPg=pg;redis=cache;
            listing=new JdbcTemplate(new DriverManagerDataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword()));
            Flyway.configure().dataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword()).locations("filesystem:../marketplace-listing/src/main/resources/db/migration").load().migrate();
            auditTables();
            for(String topic:List.of("trade_listing_tradability_v1","trade_lifecycle_v1","trade_expiration_v1")) {
                var created=broker.execInContainer("env","JAVA_OPT_EXT=-Xms32m -Xmx64m","sh","mqadmin","updateTopic","-n","namesrv:9876","-b","127.0.0.1:33911","-t",topic,"-r","1","-w","1");
                assertThat(created.getExitCode()).as(created.getStderr()).isZero();
            }
            var docker=DockerClientFactory.instance().client();
            Files.writeString(results.resolve("environment.txt"),"java="+System.getProperty("java.runtime.version")+"\nos="+System.getProperty("os.name")+" "+System.getProperty("os.version")+"\narch="+System.getProperty("os.arch")+"\njvm_available_processors="+Runtime.getRuntime().availableProcessors()+"\ndocker="+docker.versionCmd().exec().getVersion()+"\ndocker_vm_bytes="+docker.infoCmd().exec().getMemTotal()+"\npostgres="+trade.queryForObject("SELECT version()",String.class)+"\nrocketmq=apache/rocketmq:5.3.2\nredis=redis:7.4\ntrades_per_phase="+size+"\nbroker_outage_minutes="+outageMinutes+"\n");
            var duplicateSender=new RocketMQTemplate();var producer=new DefaultMQProducer("t2-duplicate-"+Ids.newId());producer.setNamesrvAddr(address);duplicateSender.setProducer(producer);duplicateSender.afterPropertiesSet();
            try {
                consumer=startConsumer();
                for(String phase:List.of("broker-down","consumer-down","duplicate","producer-ack","consumer-ack","trade-restart")) {
                    System.out.println("T2 START "+phase);
                    var ids=new ArrayList<UUID>();for(int i=0;i<size;i++)ids.add(Ids.newId());
                    Files.deleteIfExists(logs.resolve("ack-lost.txt"));Files.deleteIfExists(logs.resolve("crashed-event.txt"));
                    publisher=startPublisher(phase.equals("trade-restart")?"restart":phase.equals("producer-ack")?"producer-ack":"normal");
                    if(phase.equals("broker-down"))broker.getDockerClient().stopContainerCmd(broker.getContainerId()).exec();
                    if(phase.equals("consumer-down")) {stop(consumer);consumer=null;}
                    long faultStart=System.nanoTime();
                    try(var measurement=new T2Measurements(trade,listing,ids)) {
                        seed(ids);
                        if(phase.equals("broker-down")) {
                            await().atMost(Duration.ofMinutes(outageMinutes+1)).pollInterval(Duration.ofSeconds(1))
                                    .until(()->System.nanoTime()-faultStart>=Duration.ofMinutes(outageMinutes).toNanos());
                        }
                        if(phase.equals("consumer-down"))await().atMost(Duration.ofSeconds(120)).until(()->measurement.unsent()==0);
                        if(phase.equals("trade-restart")) {
                            await().atMost(Duration.ofSeconds(45)).until(()->!publisher.isAlive());
                            assertThat(publisher.exitValue()).isEqualTo(77);
                            UUID crashed=UUID.fromString(Files.readString(logs.resolve("crashed-event.txt")));
                            assertThat(trade.queryForObject("SELECT status FROM outbox WHERE event_id=?",String.class,crashed)).isEqualTo("SENDING");
                        }
                        measurement.sample();
                        double preRecoverySeconds=(System.nanoTime()-faultStart)/1e9;
                        long recoveryStart=System.nanoTime();
                        if(phase.equals("broker-down"))broker.getDockerClient().startContainerCmd(broker.getContainerId()).exec();
                        if(phase.equals("consumer-down"))consumer=startConsumer();
                        if(phase.equals("trade-restart"))publisher=startPublisher("normal");
                        await().atMost(Duration.ofSeconds(180)).pollInterval(Duration.ofMillis(100))
                                .until(()->measurement.unsent()==0 && measurement.unprocessed()==0);
                        List<UUID> replay=List.of();
                        if(phase.equals("duplicate") || phase.equals("consumer-ack")) {
                            replay=measurement.events().stream().map(T2Measurements.Receipt::id).limit(phase.equals("duplicate")?Long.MAX_VALUE:25).toList();
                            recoveryStart=System.nanoTime();
                            for(UUID id:replay) {
                                String payload=trade.queryForObject("SELECT payload::text FROM outbox WHERE event_id=?",String.class,id);
                                new RocketOutboxSender(duplicateSender,json).send(new OutboxEvent(id,"ListingTradabilityChanged",payload,1));
                            }
                        }
                        if(phase.equals("producer-ack"))replay=Files.readAllLines(logs.resolve("ack-lost.txt")).stream().map(UUID::fromString).toList();
                        var replayed=replay;
                        await().atMost(Duration.ofSeconds(60)).until(()->replayed.stream().allMatch(id->measurement.deliveries(id)>=2));
                        double recoverySeconds=(System.nanoTime()-recoveryStart)/1e9;
                        assertThat(measurement.events()).hasSize(size*3);assertThat(measurement.unprocessed()).isZero();assertThat(measurement.unsent()).isZero();
                        assertThat(measurement.duplicateEffects()).isZero();
                        for(UUID id:ids) {
                            TradeInvariants.check(trade,json,id,3,"TradeReserved","TradePaymentSimulated","TradeCancelled");
                            assertThat(listing.queryForObject("SELECT status FROM listings WHERE id=?",String.class,id)).isEqualTo("AVAILABLE");
                            assertThat(listing.queryForObject("SELECT tradability_version FROM listings WHERE id=?",Long.class,id)).isEqualTo(3);
                        }
                        long retries=trade.queryForObject("SELECT sum(attempts-1) FROM outbox WHERE aggregate_id IN ("+measurement.scope()+") OR aggregate_id IN (SELECT id FROM trades WHERE listing_id IN ("+measurement.scope()+"))",Long.class);
                        var latency=measurement.latencies();
                        String row=String.format(Locale.ROOT,"%s,%d,%d,%d,%.3f,%d,%d,%.3f,0,0,0,%d,%.3f,%.3f,%.3f,%.3f%n",phase,size,size*7,size*3,preRecoverySeconds,measurement.peakUnprocessed,measurement.peakOutbox,recoverySeconds,retries,T2Measurements.percentile(latency,.5),T2Measurements.percentile(latency,.95),T2Measurements.percentile(latency,.99),latency.getLast());
                        Files.writeString(results.resolve("measurements.csv"),row,StandardOpenOption.APPEND);System.out.println("T2 RESULT "+row.trim());
                    }
                    stop(publisher);publisher=null;
                }
            } finally {stop(publisher);stop(consumer);duplicateSender.destroy();}
        }
    }
}
