package com.melbournemarketplace.trade;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.melbournemarketplace.common.Ids;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.common.message.MessageExt;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

@SpringBootTest
class ExpiryInboxTests extends TradeInfrastructureTest {
    @Autowired ExpiryInbox inbox;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired OfferService offers;
    @Autowired TradeService trades;
    @Autowired ExpiryMapper expiry;
    record Reservation(UUID id,UUID listing,UUID buyer) {}
    Reservation reserve() throws Exception {
        UUID listing=Ids.newId(),seller=Ids.newId(),buyer=Ids.newId();
        jdbc.update("INSERT INTO tradable_listings VALUES (?,?,'ELIGIBLE',NULL,1,clock_timestamp())",listing,seller);
        var offer=json.readValue(offers.execute(listing,buyer,UUID.randomUUID(),OfferExecution.Operation.SUBMIT,1200L).body(),Offer.class);
        var trade=json.readValue(offers.execute(offer.id(),seller,UUID.randomUUID(),OfferExecution.Operation.ACCEPT,null).body(),TradeView.class);
        return new Reservation(trade.id(),listing,buyer);
    }
    ObjectNode event(Reservation trade,boolean due) {
        jdbc.update("UPDATE trades SET payment_due_at=clock_timestamp()+CAST(? AS interval) WHERE id=?",due?"-1 second":"2 seconds",trade.id());
        var trigger=expiry.trigger(trade.id());
        return json.createObjectNode().put("eventId",Ids.newId().toString()).put("eventType","TradeExpirationCheckRequested")
                .put("schemaVersion",1).put("aggregateType","Trade").put("tradeId",trade.id().toString())
                .put("version",trigger.version()).put("dueAt",trigger.dueAt().toString()).put("occurredAt",expiry.now().toString())
                .put("correlationId","expiry-inbox-test");
    }
    ConsumeConcurrentlyStatus deliver(String payload) {
        var message=new MessageExt();message.setBody(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return new ExpiryListener(inbox,json,new com.melbournemarketplace.common.MessageTelemetry(io.micrometer.tracing.Tracer.NOOP,io.micrometer.tracing.propagation.Propagator.NOOP)).consumeMessage(List.of(message),null);
    }
    int markers(ObjectNode event) {
        return jdbc.queryForObject("SELECT count(*) FROM inbox WHERE event_id=?",Integer.class,UUID.fromString(event.get("eventId").asText()));
    }
    @Test void validExpiryAndDuplicateCommitOnce() throws Exception {
        var trade=reserve();var event=event(trade,true);
        assertThat(deliver(event.toString())).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
        assertThat(deliver(event.toString())).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
        assertThat(markers(event)).isEqualTo(1);
        assertThat(trades.get(trade.id(),trade.buyer()).cancellationReason()).isEqualTo("PAYMENT_TIMEOUT");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id=? AND event_type='TradeCancelled'",Integer.class,trade.id())).isEqualTo(1);
    }
    @Test void earlyDeliveryRollsBackItsMarkerAndSamePayloadExpiresOnRetry() throws Exception {
        var trade=reserve();var event=event(trade,false);
        assertThat(deliver(event.toString())).isEqualTo(ConsumeConcurrentlyStatus.RECONSUME_LATER);
        assertThat(markers(event)).isZero();
        await().atMost(Duration.ofSeconds(15)).until(()->expiry.now().isAfter(expiry.trigger(trade.id()).dueAt()));
        assertThat(deliver(event.toString())).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
        assertThat(markers(event)).isEqualTo(1);
        assertThat(trades.get(trade.id(),trade.buyer()).status()).isEqualTo("CANCELLED");
    }
    @Test void busyAuthorityRollsBackMarkerAndCanRetry() throws Exception {
        var trade=reserve();var event=event(trade,true);
        try(var connection=jdbc.getDataSource().getConnection()) {
            connection.setAutoCommit(false);
            try(var lock=connection.prepareStatement("SELECT listing_id FROM tradable_listings WHERE listing_id=? FOR UPDATE")) {
                lock.setObject(1,trade.listing());lock.executeQuery().close();
            }
            assertThat(deliver(event.toString())).isEqualTo(ConsumeConcurrentlyStatus.RECONSUME_LATER);
            assertThat(markers(event)).isZero();connection.commit();
        }
        assertThat(deliver(event.toString())).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
        assertThat(markers(event)).isEqualTo(1);
    }
    @Test void staleOrPaidTriggerCommitsUnchangedAndToleratesAdditiveFields() throws Exception {
        var trade=reserve();var event=event(trade,true).put("version",2).put("futureField","ignored");
        assertThat(deliver(event.toString())).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
        assertThat(markers(event)).isEqualTo(1);
        assertThat(trades.get(trade.id(),trade.buyer()).status()).isEqualTo("RESERVED");
        var paid=reserve();var paidEvent=event(paid,false);
        trades.execute(paid.id(),paid.buyer(),UUID.randomUUID(),TradeExecution.Operation.PAY);
        assertThat(deliver(paidEvent.toString())).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
        assertThat(markers(paidEvent)).isEqualTo(1);
        assertThat(trades.get(paid.id(),paid.buyer()).status()).isEqualTo("PAID_SIMULATED");
    }
    @Test void schemaAndMalformedPayloadsRetryWithoutAnInboxMarker() throws Exception {
        var trade=reserve();var valid=event(trade,true);
        for(String field:List.of("eventId","eventType","schemaVersion","aggregateType","tradeId","version","dueAt","occurredAt","correlationId")) {
            var invalid=valid.deepCopy();invalid.remove(field);
            assertThat(deliver(invalid.toString())).isEqualTo(ConsumeConcurrentlyStatus.RECONSUME_LATER);
        }
        List<ObjectNode> invalid=List.of(valid.deepCopy().put("eventId",UUID.randomUUID().toString()),
                valid.deepCopy().put("tradeId",UUID.randomUUID().toString()),valid.deepCopy().put("schemaVersion",2),
                valid.deepCopy().put("aggregateType","Listing"),valid.deepCopy().put("eventType","Other"),
                valid.deepCopy().put("version",0),valid.deepCopy().put("version",9007199254740992L),
                valid.deepCopy().put("version",1.5),valid.deepCopy().put("version","1"),
                valid.deepCopy().put("dueAt","2026-12-02T10:00:00+00:00"),
                valid.deepCopy().put("occurredAt","2026-99-99T99:99:99Z"),valid.deepCopy().put("correlationId","bad value"));
        for(var payload:invalid) assertThat(deliver(payload.toString())).isEqualTo(ConsumeConcurrentlyStatus.RECONSUME_LATER);
        for(String payload:List.of("not-json","null","[]"))
            assertThat(deliver(payload)).isEqualTo(ConsumeConcurrentlyStatus.RECONSUME_LATER);
        assertThat(markers(valid)).isZero();
        assertThat(trades.get(trade.id(),trade.buyer()).status()).isEqualTo("RESERVED");
    }
    @Test void unknownTradeAndFailedOutboxRollBackTheMarkerAndBusinessState() throws Exception {
        var trade=reserve();var valid=event(trade,true);
        assertThat(deliver(valid.deepCopy().put("tradeId",Ids.newId().toString()).toString()))
                .isEqualTo(ConsumeConcurrentlyStatus.RECONSUME_LATER);
        assertThat(markers(valid)).isZero();
        jdbc.execute("ALTER TABLE outbox ADD CONSTRAINT reject_inbox_expiry CHECK (aggregate_id <> '"+trade.id()+"'::uuid) NOT VALID");
        try {
            assertThat(deliver(valid.toString())).isEqualTo(ConsumeConcurrentlyStatus.RECONSUME_LATER);
            assertThat(markers(valid)).isZero();
            assertThat(trades.get(trade.id(),trade.buyer()).status()).isEqualTo("RESERVED");
            assertThat(jdbc.queryForObject("SELECT status FROM tradable_listings WHERE listing_id=?",String.class,trade.listing())).isEqualTo("RESERVED");
        } finally {jdbc.execute("ALTER TABLE outbox DROP CONSTRAINT reject_inbox_expiry");}
        assertThat(deliver(valid.toString())).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
        assertThat(markers(valid)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT correlation_id FROM outbox WHERE aggregate_id=? AND event_type='TradeCancelled'",String.class,trade.id()))
                .isEqualTo(valid.get("correlationId").asText());
    }
    @Test void concurrentDuplicateDeliveriesCommitOneExpiry() throws Exception {
        var trade=reserve();String payload=event(trade,true).toString();var barrier=new java.util.concurrent.CyclicBarrier(2);
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var a=pool.submit(()->{barrier.await();return deliver(payload);});
            var b=pool.submit(()->{barrier.await();return deliver(payload);});
            assertThat(a.get(15,java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
            assertThat(b.get(15,java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id=? AND event_type='TradeCancelled'",Integer.class,trade.id())).isEqualTo(1);
        TradeInvariants.check(jdbc,json,trade.listing(),2,"TradeReserved","TradeCancelled");
    }

    @Test void expectedRetriesAreInfoAndRealFailuresAreErrors() throws Exception {
        var log=(ch.qos.logback.classic.Logger)org.slf4j.LoggerFactory.getLogger(ExpiryListener.class);
        var captured=new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        captured.start();log.addAppender(captured);
        try {
            assertThat(deliver(event(reserve(),false).toString())).isEqualTo(ConsumeConcurrentlyStatus.RECONSUME_LATER);
            assertThat(captured.list.getLast().getLevel()).isEqualTo(ch.qos.logback.classic.Level.INFO);
            assertThat(deliver("not-json")).isEqualTo(ConsumeConcurrentlyStatus.RECONSUME_LATER);
            assertThat(captured.list.getLast().getLevel()).isEqualTo(ch.qos.logback.classic.Level.ERROR);
        } finally {log.detachAppender(captured);captured.stop();}
    }

}
