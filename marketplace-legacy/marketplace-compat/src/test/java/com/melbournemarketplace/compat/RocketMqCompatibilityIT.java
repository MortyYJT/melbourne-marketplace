package com.melbournemarketplace.compat;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.spring.autoconfigure.RocketMQAutoConfiguration;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.testcontainers.containers.ComposeContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Testcontainers(disabledWithoutDocker = true)
class RocketMqCompatibilityIT {
    // Remoting advertises the broker's own address. Reuse the proven dev topology's loopback
    // ports in an isolated Testcontainers Compose project; stop dev core before running verify.
    @Container
    static final ComposeContainer ROCKETMQ = new ComposeContainer(new File("../../infrastructure/compose.yaml"))
            .withLocalCompose(true)
            .withPull(false)
            .withServices("rocketmq-namesrv", "rocketmq-broker")
            .withEnv(Map.of("COMPOSE_PROFILES", "core", "ROCKETMQ_BROKER_IP", "127.0.0.1",
                    "POSTGRES_PASSWORD", "compat-only", "USER_DB_PASSWORD", "compat-only",
                    "LISTING_DB_PASSWORD", "compat-only", "TRADE_DB_PASSWORD", "compat-only",
                    "GRAFANA_ADMIN_USER", "compat", "GRAFANA_ADMIN_PASSWORD", "compat-only"))
            .waitingFor("rocketmq-broker", Wait.forLogMessage(".*The broker.*boot success.*\\n", 1))
            .withStartupTimeout(Duration.ofMinutes(2));

    record Delivery(String body, long receivedAt) { }

    @Test
    void springStarterSendsNormalAndTimestampTimerMessagesToBroker532() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String topic = "Compat" + suffix;
        var created = ROCKETMQ.getContainerByServiceName("rocketmq-broker-1").orElseThrow()
                .execInContainer("env", "JAVA_OPT_EXT=-Xms64m -Xmx128m", "sh", "mqadmin", "updateTopic",
                        "-n", "rocketmq-namesrv:9876", "-b", "127.0.0.1:10911", "-t", topic,
                        "-r", "1", "-w", "1");
        assertThat(created.getExitCode()).as(created.getStdout() + created.getStderr()).isZero();
        var received = new LinkedBlockingQueue<Delivery>();
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(RocketMQAutoConfiguration.class))
                .withPropertyValues("rocketmq.name-server=127.0.0.1:9876",
                        "rocketmq.producer.group=producer" + suffix)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    RocketMQTemplate template = context.getBean(RocketMQTemplate.class);
                    // NameServer route publication follows the broker's registration cycle.
                    await().atMost(Duration.ofSeconds(45)).pollInterval(Duration.ofSeconds(1))
                            .ignoreException(MQClientException.class)
                            .untilAsserted(() -> assertThat(template.getProducer().fetchPublishMessageQueues(topic)).isNotEmpty());
                    DefaultMQPushConsumer consumer = new DefaultMQPushConsumer("consumer" + suffix);
                    consumer.setNamesrvAddr("127.0.0.1:9876");
                    consumer.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
                    consumer.setConsumeThreadMin(1);
                    consumer.setConsumeThreadMax(1);
                    consumer.subscribe(topic, "*");
                    consumer.registerMessageListener((MessageListenerConcurrently) (messages, consumeContext) -> {
                        for (var message : messages) {
                            received.add(new Delivery(new String(message.getBody(), StandardCharsets.UTF_8),
                                    System.currentTimeMillis()));
                        }
                        return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
                    });
                    consumer.start();
                    try {
                        assertThat(template.syncSend(topic, "normal").getSendStatus()).isEqualTo(SendStatus.SEND_OK);
                        Delivery normal = received.poll(30, TimeUnit.SECONDS);
                        assertThat(normal).isNotNull();
                        assertThat(normal.body()).isEqualTo("normal");
                        long deliverAt = System.currentTimeMillis() + 5_000;
                        assertThat(template.syncSendDeliverTimeMills(topic, "timer", deliverAt).getSendStatus())
                                .isEqualTo(SendStatus.SEND_OK);
                        assertThat(received.poll(2, TimeUnit.SECONDS)).as("timer must not arrive immediately").isNull();
                        Delivery timer = received.poll(30, TimeUnit.SECONDS);
                        assertThat(timer).isNotNull();
                        assertThat(timer.body()).isEqualTo("timer");
                        // The timer wheel has one-second granularity; it must not behave like an ordinary send.
                        assertThat(timer.receivedAt()).isGreaterThanOrEqualTo(deliverAt - 1_000);
                        System.out.printf("COMPAT PASS: RocketMQ starter 2.3.6 / broker 5.3.2 normal + timer; due=%d received=%d lagMs=%d%n",
                                deliverAt, timer.receivedAt(), timer.receivedAt() - deliverAt);
                    } finally {
                        consumer.shutdown();
                    }
                });
    }
}
