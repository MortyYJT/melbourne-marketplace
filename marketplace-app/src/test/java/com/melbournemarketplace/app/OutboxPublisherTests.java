package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.melbournemarketplace.common.Outbox;
import com.melbournemarketplace.common.OutboxSender;
import com.melbournemarketplace.common.OutboxSender.Batch;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.rocketmq.common.message.MessageConst;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.schemas=sender_test",
        "spring.datasource.hikari.connection-init-sql=SET search_path TO sender_test"
})
class OutboxPublisherTests extends AppInfrastructure {
    @Autowired OutboxSender sender;
    @Autowired Outbox events;
    @Autowired JdbcTemplate db;
    @Autowired TransactionTemplate transactions;

    @BeforeEach
    void isolate() {
        assertThat(db.queryForObject("SELECT current_schema()", String.class)).isEqualTo("sender_test");
        db.execute("TRUNCATE sender_test.outbox");
    }

    private UUID enqueue() {
        var id = UUID.randomUUID();
        events.listingEvent(id, UUID.randomUUID(), 1, 2, 1, "ListingChanged", "EDITED", "trace");
        return id;
    }

    private ApplicationContextRunner enabled() {
        return new ApplicationContextRunner().withUserConfiguration(OutboxPublisher.class)
                .withInitializer(ctx -> ctx.getBeanFactory().setConversionService(ApplicationConversionService.getSharedInstance()))
                .withPropertyValues("marketplace.outbox.publisher.enabled=true");
    }

    private ApplicationContextRunner withProducer(RocketOutbox rocket) {
        return enabled().withPropertyValues("marketplace.mq.enabled=true")
                .withBean(RocketOutbox.class, () -> rocket);
    }

    private void ready(ConfigurableApplicationContext context) {
        context.publishEvent(new ApplicationReadyEvent(new SpringApplication(), new String[0], context, Duration.ZERO));
    }

    @Test
    void manualSenderWorksWithoutAnyWorker(@Autowired ApplicationContext app) {
        assertThat(app.getBeansOfType(OutboxPublisher.class)).isEmpty();
        assertThat(app.getBeansOfType(RocketOutbox.class)).isEmpty();
        enqueue();
        assertThat(sender.dispatch(1, body -> true).sent()).isOne();
    }

    @Test
    void missingTransportOrAnUnsafeClockFailsStartup() {
        enabled().run(ctx -> assertThat(ctx).hasFailed());
        for (var setting : new String[] {"marketplace.outbox.lease-seconds=1",
                "marketplace.outbox.publisher.idle=0ms"}) {
            withProducer(mock(RocketOutbox.class)).withPropertyValues(setting)
                    .run(ctx -> assertThat(ctx.getStartupFailure()).hasRootCauseInstanceOf(IllegalArgumentException.class));
        }
    }

    @Test
    void onlyVerifiedTransportExhaustionCanBeReplayed() {
        var invalid = enqueue();
        db.update("UPDATE outbox SET payload='{}' WHERE event_id=?", invalid);
        assertThat(sender.dispatch(1, body -> true).failed()).isOne();
        assertThat(sender.replay(invalid)).isFalse();
        var unrelated = enqueue();
        db.update("UPDATE outbox SET status='FAILED',last_error='OTHER',attempts=4 WHERE event_id=?", unrelated);
        assertThat(sender.replay(unrelated)).isFalse();
        db.update("UPDATE outbox SET last_error='RETRY_EXHAUSTED',attempts=3 WHERE event_id=?", unrelated);
        assertThat(sender.replay(unrelated)).isFalse();
        assertThat(db.queryForObject("SELECT count(*) FROM outbox WHERE status='FAILED'", Integer.class)).isEqualTo(2);
    }

    @Test
    void oneAtATimeDrainsImmediatelyButEmptyStaleAndFailedPassesWait() {
        var calls = new AtomicInteger();
        var times = new long[28];
        var done = new CountDownLatch(1);
        var rocket = mock(RocketOutbox.class);
        when(rocket.dispatch(1)).thenAnswer(call -> {
            int i = calls.getAndIncrement();
            times[i] = System.nanoTime();
            if (i == 0) throw new IllegalStateException("simulated database failure");
            if (i == 1) return new Batch(1, 0, 0, 0, 1);
            if (i == 2) return new Batch(1, 0, 1, 0, 0);
            if (i == 3 || i == 27) {
                if (i == 27) done.countDown();
                return new Batch(0, 0, 0, 0, 0);
            }
            return new Batch(1, 1, 0, 0, 0);
        });
        withProducer(rocket).run(ctx -> {
            assertThat(calls.get()).isZero();
            ready(ctx.getSourceApplicationContext());
            assertThat(done.await(13, TimeUnit.SECONDS)).isTrue();
            for (int i = 1; i <= 4; i++) {
                assertThat(times[i] - times[i - 1]).isGreaterThanOrEqualTo(Duration.ofMillis(200).toNanos());
            }
            assertThat(times[27] - times[4]).isLessThan(Duration.ofSeconds(2).toNanos());
        });
        assertThat(calls.get()).isEqualTo(28);
    }

    @Test
    void automaticTransportOnlySeesCommittedEvents() throws Exception {
        try (var fixture = new RocketFixture()) {
            fixture.start();
            var rocket = new RocketOutbox(sender, fixture.address(), fixture.topic, 120);
            withProducer(rocket).run(ctx -> {
                ready(ctx.getSourceApplicationContext());
                transactions.executeWithoutResult(tx -> {
                    enqueue();
                    tx.setRollbackOnly();
                });
                var event = enqueue();
                var received = fixture.observer.poll(10000);
                assertThat(received).hasSize(1);
                var message = received.getFirst();
                assertThat(message.getKeys()).isEqualTo(event.toString());
                assertThat(message.getTags()).isEqualTo("ListingChanged");
                assertThat(message.getProperty(MessageConst.PROPERTY_TIMER_DELIVER_MS)).isNull();
                for (int round = 0; round < 100 && !sent(event); round++) Thread.sleep(20);
                assertThat(sent(event)).isTrue();
                assertThat(db.queryForObject("SELECT count(*) FROM outbox", Integer.class)).isOne();
            });
        }
    }

    private boolean sent(UUID event) {
        return db.queryForObject("""
                SELECT status='SENT' AND attempts=1 AND lease_owner IS NULL AND sent_at IS NOT NULL
                FROM outbox WHERE event_id=?
                """, Boolean.class, event);
    }
}
