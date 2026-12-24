package com.melbournemarketplace.trade;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.Ids;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Testcontainers
@DirtiesContext
@SpringBootTest(properties={"marketplace.mq.enabled=false","marketplace.trade.expiry-scan.interval=100ms",
        "marketplace.trade.reservation-ttl=2m"})
class ExpirySchedulingTests {
    @Container static final PostgreSQLContainer<?> POSTGRES=new PostgreSQLContainer<>("postgres:17");
    @DynamicPropertySource static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url",POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username",POSTGRES::getUsername);
        properties.add("spring.datasource.password",POSTGRES::getPassword);
    }
    @Autowired JdbcTemplate jdbc;
    @Autowired OfferService offers;
    @Autowired ObjectMapper json;

    @Test void schedulerReleasesAnOverdueReservationWithMqOff() throws Exception {
        UUID listing=Ids.newId(),seller=Ids.newId(),buyer=Ids.newId();
        jdbc.update("INSERT INTO tradable_listings VALUES (?,?,'ELIGIBLE',NULL,1,clock_timestamp())",listing,seller);
        var offer=json.readValue(offers.execute(listing,buyer,UUID.randomUUID(),OfferExecution.Operation.SUBMIT,1200L).body(),Offer.class);
        var trade=json.readValue(offers.execute(offer.id(),seller,UUID.randomUUID(),OfferExecution.Operation.ACCEPT,null).body(),TradeView.class);
        jdbc.update("UPDATE trades SET payment_due_at=clock_timestamp()-interval '1 second' WHERE id=?",trade.id());
        await().atMost(Duration.ofSeconds(10)).untilAsserted(()-> {
            assertThat(jdbc.queryForObject("SELECT cancellation_reason FROM trades WHERE id=?",String.class,trade.id())).isEqualTo("PAYMENT_TIMEOUT");
            assertThat(jdbc.queryForObject("SELECT status FROM tradable_listings WHERE listing_id=?",String.class,listing)).isEqualTo("ELIGIBLE");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id=? AND event_type='TradeCancelled'",Integer.class,trade.id())).isEqualTo(1);
        });
    }
}
