package com.melbournemarketplace.trade;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.springframework.boot.SpringApplication;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

// A separate headless Trade JVM: same beans, database and production publisher, no HTTP workload.
// Fault modes only wrap the production sender; OutboxPublisher's claim/lease/backoff is unchanged.
public class T2PublisherWorker {
    public static void main(String[] args) throws Exception {
        var context=SpringApplication.run(TradeApplication.class,args);
        var directory=Path.of(System.getProperty("t2.worker.dir"));
        String mode=System.getProperty("t2.worker.mode","normal");
        long pollMs=Long.getLong("t2.worker.pollMs",25);
        var producer=new DefaultMQProducer("t2-publisher-"+java.util.UUID.randomUUID());
        producer.setNamesrvAddr("127.0.0.1:39876");producer.setSendMsgTimeout(3000);
        producer.setRetryTimesWhenSendFailed(0);producer.setRetryTimesWhenSendAsyncFailed(0);
        var template=new RocketMQTemplate();template.setProducer(producer);template.afterPropertiesSet();
        Runtime.getRuntime().addShutdownHook(new Thread(template::destroy));
        var json=context.getBean(ObjectMapper.class);
        var sender=new RocketOutboxSender(template,json,context.getBean(com.melbournemarketplace.common.MessageTelemetry.class),context.getBean(io.micrometer.core.instrument.MeterRegistry.class));
        var losses=new AtomicInteger();
        // Round 2: listings whose v1 snapshot must keep failing while the "fail-active" file exists.
        Path selected=directory.resolve("fail-listings.txt"),failActive=directory.resolve("fail-active");
        Set<String> failing=Files.exists(selected)?Set.copyOf(Files.readAllLines(selected)):Set.of();
        var publisher=new OutboxPublisher(context.getBean(JdbcTemplate.class),context.getBean(PlatformTransactionManager.class),event->{
            boolean tradability=event.eventType().equals("ListingTradabilityChanged");
            if(mode.equals("halt-before-send") && tradability) {
                Files.writeString(directory.resolve("crashed-event.txt"),event.eventId().toString());
                // Business transaction committed and the row is leased, but nothing reached the broker.
                Runtime.getRuntime().halt(77);
            }
            if(mode.equals("fail-selected") && tradability && Files.exists(failActive)) {
                var body=json.readTree(event.payload());
                if(body.get("version").asLong()==1 && failing.contains(body.get("listingId").asText())) {
                    Files.writeString(directory.resolve("failed-attempts.txt"),event.eventId()+" "+event.attempts()+"\n",StandardOpenOption.CREATE,StandardOpenOption.APPEND);
                    throw new IllegalStateException("experiment: injected send failure until repair");
                }
            }
            if(mode.equals("delay-v2") && tradability && event.attempts()==1 && json.readTree(event.payload()).get("version").asLong()==2)
                // First attempt fails, so the production backoff (1-2 s) lets v3 overtake v2.
                throw new IllegalStateException("experiment: delay reservation snapshot to force reordering");
            sender.send(event);
            if(mode.equals("restart") && tradability) {
                Files.writeString(directory.resolve("crashed-event.txt"),event.eventId().toString());
                // Kill after the real send and before marking SENT; retain the real 60-second lease.
                Runtime.getRuntime().halt(77);
            }
            if(mode.equals("producer-ack") && tradability && event.attempts()==1 && losses.getAndIncrement()<25) {
                Files.writeString(directory.resolve("ack-lost.txt"),event.eventId()+"\n",StandardOpenOption.CREATE,StandardOpenOption.APPEND);
                throw new IllegalStateException("experiment: real send accepted, producer acknowledgement lost");
            }
        });
        Files.writeString(directory.resolve(System.getProperty("t2.worker.ready","ready")),"ready");
        while(true) {publisher.poll();Thread.sleep(pollMs);}
    }
}
