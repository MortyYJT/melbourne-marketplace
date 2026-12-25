package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.Outbox;
import com.melbournemarketplace.common.OutboxSender;
import com.melbournemarketplace.common.ReservationEvents;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.apache.rocketmq.common.message.MessageConst;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.schemas=rocket_test",
        "spring.datasource.hikari.connection-init-sql=SET search_path TO rocket_test"
})
class RocketOutboxTests extends AppInfrastructure {
    @Autowired OutboxSender sender;
    @Autowired Outbox events;
    @Autowired ReservationEvents reservations;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;

    @Test
    void realBrokerAcceptsBeforeDueAndObserverReceivesOriginalEnvelopeAfterDue() throws Exception {
        try (var fixture = new RocketFixture()) {
            fixture.start();
            try (var rocket = new RocketOutbox(sender, fixture.address(), fixture.topic, 120)) {
                rocket.start();
                var listing = UUID.randomUUID();
                var event = UUID.randomUUID();
                events.listingEvent(event, listing, 1, 2, 1, "ListingChanged", "EDITED", "trace");
                assertThat(rocket.dispatch(1).sent()).isOne();
                var fact = fixture.observer.poll(10000).getFirst();
                assertThat(fact.getKeys()).isEqualTo(event.toString());
                assertThat(fact.getTags()).isEqualTo("ListingChanged");
                assertThat(fact.getProperty(MessageConst.PROPERTY_TIMER_DELIVER_MS)).isNull();

                var timer = UUID.randomUUID();
                var now = db.queryForObject("SELECT clock_timestamp()", Timestamp.class).toInstant();
                var due = now.plusSeconds(4).truncatedTo(ChronoUnit.MILLIS).plusNanos(1000);
                reservations.check(timer, UUID.randomUUID(), listing, due, "expiry", now);
                assertThat(rocket.dispatch(1).sent()).isOne();
                assertThat(db.queryForObject("""
                        SELECT status='SENT' AND sent_at < deliver_at AND attempts=1 FROM outbox WHERE event_id=?
                        """, Boolean.class, timer)).isTrue();
                var check = fixture.observer.poll(15000).getFirst();
                assertThat(Instant.now()).isAfterOrEqualTo(due);
                assertThat(check.getKeys()).isEqualTo(timer.toString());
                assertThat(check.getTags()).isEqualTo("ReservationExpiryCheck");
                assertThat(check.getProperty(MessageConst.PROPERTY_TIMER_DELIVER_MS))
                        .isEqualTo(String.valueOf(due.toEpochMilli() + 1));
                var body = json.readTree(check.getBody());
                assertThat(body.get("dueAt")).isEqualTo(body.at("/payload/dueAt"));
                assertThat(Instant.parse(body.get("dueAt").asText())).isEqualTo(due);
                assertThat(body.get("correlationId").asText()).isEqualTo("expiry");
                assertThat(db.queryForObject("SELECT count(*) FROM inbox", Integer.class)).isZero();
            }
        }
    }
}
