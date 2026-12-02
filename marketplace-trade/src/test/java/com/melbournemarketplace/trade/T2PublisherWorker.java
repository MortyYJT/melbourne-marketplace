package com.melbournemarketplace.trade;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.springframework.boot.SpringApplication;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

// A separate headless Trade JVM: same beans, database and production publisher, no HTTP workload.
public class T2PublisherWorker {
    public static void main(String[] args) throws Exception {
        var context=SpringApplication.run(TradeApplication.class,args);
        var directory=Path.of(System.getProperty("t2.worker.dir"));
        String mode=System.getProperty("t2.worker.mode","normal");
        var producer=new DefaultMQProducer("t2-publisher-"+java.util.UUID.randomUUID());
        producer.setNamesrvAddr("127.0.0.1:39876");producer.setSendMsgTimeout(3000);
        producer.setRetryTimesWhenSendFailed(0);producer.setRetryTimesWhenSendAsyncFailed(0);
        var template=new RocketMQTemplate();template.setProducer(producer);template.afterPropertiesSet();
        Runtime.getRuntime().addShutdownHook(new Thread(template::destroy));
        var sender=new RocketOutboxSender(template,context.getBean(ObjectMapper.class),context.getBean(com.melbournemarketplace.common.MessageTelemetry.class),context.getBean(io.micrometer.core.instrument.MeterRegistry.class));
        var losses=new AtomicInteger();
        var publisher=new OutboxPublisher(context.getBean(JdbcTemplate.class),context.getBean(PlatformTransactionManager.class),event->{
            sender.send(event);
            if(mode.equals("restart") && event.eventType().equals("ListingTradabilityChanged")) {
                Files.writeString(directory.resolve("crashed-event.txt"),event.eventId().toString());
                // Kill after the real send and before marking SENT; retain the real 60-second lease.
                Runtime.getRuntime().halt(77);
            }
            if(mode.equals("producer-ack") && event.eventType().equals("ListingTradabilityChanged") && event.attempts()==1 && losses.getAndIncrement()<25) {
                Files.writeString(directory.resolve("ack-lost.txt"),event.eventId()+"\n",StandardOpenOption.CREATE,StandardOpenOption.APPEND);
                throw new IllegalStateException("experiment: real send accepted, producer acknowledgement lost");
            }
        });
        Files.writeString(directory.resolve("ready"),"ready");
        while(true) {publisher.poll();Thread.sleep(25);}
    }
}
