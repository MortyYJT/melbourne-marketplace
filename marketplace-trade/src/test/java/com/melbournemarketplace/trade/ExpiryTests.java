package com.melbournemarketplace.trade;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.Ids;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties="marketplace.trade.reservation-ttl=2m")
class ExpiryTests extends TradeInfrastructureTest {
    @Autowired ExpiryService expiry;
    @Autowired ExpiryMapper expiryMapper;
    @Autowired OfferService offers;
    @Autowired TradeService trades;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;
    record Reservation(UUID id,UUID listing,UUID buyer,UUID seller) {}
    @BeforeEach void isolateScanCandidates() {
        jdbc.execute("TRUNCATE tradable_listings,outbox,idempotency_keys,tradability_commands CASCADE");
    }
    Reservation reserve() throws Exception {
        UUID listing=Ids.newId(),seller=Ids.newId(),buyer=Ids.newId();
        jdbc.update("INSERT INTO tradable_listings VALUES (?,?,'ELIGIBLE',NULL,1,clock_timestamp())",listing,seller);
        return accept(listing,seller,buyer);
    }
    Reservation accept(UUID listing,UUID seller,UUID buyer) throws Exception {
        var offer=json.readValue(offers.execute(listing,buyer,UUID.randomUUID(),OfferExecution.Operation.SUBMIT,1200L).body(),Offer.class);
        var trade=json.readValue(offers.execute(offer.id(),seller,UUID.randomUUID(),OfferExecution.Operation.ACCEPT,null).body(),TradeView.class);
        return new Reservation(trade.id(),listing,buyer,seller);
    }
    ExpiryService.Trigger trigger(Reservation trade) { return expiryMapper.trigger(trade.id()); }
    ExpiryService.Trigger overdue(Reservation trade) {
        jdbc.update("UPDATE trades SET payment_due_at=clock_timestamp()-interval '1 second' WHERE id=?",trade.id());
        return trigger(trade);
    }
    TradeView view(Reservation trade) throws Exception {return trades.get(trade.id(),trade.buyer());}
    CommandResult command(Reservation trade,TradeExecution.Operation op) throws Exception {
        return trades.execute(trade.id(),trade.buyer(),UUID.randomUUID(),op);
    }
    @Test void overdueExpiryIsAtomicRepeatableAndAllowsTheNextAcceptance() throws Exception {
        var trade=reserve();
        assertThat(Duration.between(view(trade).createdAt(),view(trade).paymentDueAt())).isEqualTo(Duration.ofMinutes(2));
        var signal=overdue(trade);
        assertThat(expiry.expire(signal)).isEqualTo(ExpiryService.Outcome.EXPIRED);
        var cancelled=view(trade);
        assertThat(cancelled.status()).isEqualTo("CANCELLED");
        assertThat(cancelled.cancellationReason()).isEqualTo("PAYMENT_TIMEOUT");
        assertThat(cancelled.version()).isEqualTo(2);
        assertThat(cancelled.paymentSimulation()).isNull();
        assertThat(cancelled.refundSimulation()).isNull();
        assertThat(expiry.expire(signal)).isEqualTo(ExpiryService.Outcome.UNCHANGED);
        assertThat(jdbc.queryForObject("SELECT status FROM tradable_listings WHERE listing_id=?",String.class,trade.listing())).isEqualTo("ELIGIBLE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id=? AND event_type='TradeCancelled'",Integer.class,trade.id())).isEqualTo(1);
        var event=json.readTree(jdbc.queryForObject("SELECT payload::text FROM outbox WHERE aggregate_id=? AND event_type='TradeCancelled'",String.class,trade.id()));
        assertThat(event.get("cancellationReason").asText()).isEqualTo("PAYMENT_TIMEOUT");
        assertThat(event.get("version").asLong()).isEqualTo(2);
        assertThat(event.get("refundSimulation").isNull()).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id=?",Integer.class,trade.listing())).isEqualTo(2);
        var next=accept(trade.listing(),trade.seller(),Ids.newId());
        assertThat(expiry.expire(signal)).isEqualTo(ExpiryService.Outcome.UNCHANGED);
        assertThat(jdbc.queryForObject("SELECT active_trade_id FROM tradable_listings WHERE listing_id=?",UUID.class,trade.listing())).isEqualTo(next.id());
        TradeInvariants.check(jdbc,json,trade.listing(),3,"TradeReserved","TradeCancelled","TradeReserved");
    }
    @Test void earlyPaidCancelledAndStaleSignalsNeverChangeState() throws Exception {
        var early=reserve();
        assertThat(expiry.expire(trigger(early))).isEqualTo(ExpiryService.Outcome.NOT_DUE);
        var paid=reserve();var paidSignal=trigger(paid);command(paid,TradeExecution.Operation.PAY);
        assertThat(expiry.expire(paidSignal)).isEqualTo(ExpiryService.Outcome.UNCHANGED);
        var cancelled=reserve();command(cancelled,TradeExecution.Operation.CANCEL);
        assertThat(expiry.expire(trigger(cancelled))).isEqualTo(ExpiryService.Outcome.UNCHANGED);
        var stale=reserve();var signal=overdue(stale);
        assertThat(expiry.expire(new ExpiryService.Trigger(signal.tradeId(),signal.version()+1,signal.dueAt()))).isEqualTo(ExpiryService.Outcome.UNCHANGED);
        assertThat(expiry.expire(new ExpiryService.Trigger(signal.tradeId(),signal.version(),signal.dueAt().minusSeconds(1)))).isEqualTo(ExpiryService.Outcome.UNCHANGED);
        assertThat(view(stale).status()).isEqualTo("RESERVED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE event_type='TradeCancelled'",Integer.class)).isEqualTo(1);
    }
    @Test void scanFindsOnlyOverdueReservedTradesAndCanRunOnTwoInstances() throws Exception {
        var due=reserve();overdue(due);var future=reserve();var paid=reserve();command(paid,TradeExecution.Operation.PAY);overdue(paid);
        var cancelled=reserve();command(cancelled,TradeExecution.Operation.CANCEL);overdue(cancelled);
        assertThat(expiryMapper.candidates(expiryMapper.now())).extracting(ExpiryService.Trigger::tradeId).containsExactly(due.id());
        var scan=new ExpiryScan(expiryMapper,expiry,new io.micrometer.core.instrument.simple.SimpleMeterRegistry());var barrier=new CyclicBarrier(2);
        try(var pool=Executors.newFixedThreadPool(2)) {
            var a=pool.submit(()->{barrier.await();return scan.scan();});
            var b=pool.submit(()->{barrier.await();return scan.scan();});
            assertThat(a.get(15,TimeUnit.SECONDS)+b.get(15,TimeUnit.SECONDS)).isEqualTo(1);
        }
        assertThat(view(future).status()).isEqualTo("RESERVED");
        assertThat(view(paid).status()).isEqualTo("PAID_SIMULATED");
        assertThat(view(due).cancellationReason()).isEqualTo("PAYMENT_TIMEOUT");
        TradeInvariants.check(jdbc,json,due.listing(),2,"TradeReserved","TradeCancelled");
        TradeInvariants.check(jdbc,json,future.listing(),1,"TradeReserved");
        TradeInvariants.check(jdbc,json,paid.listing(),1,"TradeReserved","TradePaymentSimulated");
        TradeInvariants.check(jdbc,json,cancelled.listing(),2,"TradeReserved","TradeCancelled");
    }
    @Test void expiryAndPaymentArbitrateOnBothSidesOfTheDbDeadline() throws Exception {
        for(boolean past:new boolean[]{false,true}) for(int i=0;i<4;i++) {
            var trade=reserve();var signal=past?overdue(trade):trigger(trade);
            var barrier=new CyclicBarrier(2);
            try(var pool=Executors.newFixedThreadPool(2)) {
                var expiration=pool.submit(()->{barrier.await();return expiry.expire(signal);});
                var payment=pool.submit(()->{barrier.await();return command(trade,TradeExecution.Operation.PAY);});
                var outcome=expiration.get(15,TimeUnit.SECONDS);var paid=payment.get(15,TimeUnit.SECONDS);
                if(past) {
                    assertThat(paid.status()).isEqualTo(409);
                    assertThat(json.readTree(paid.body()).get("code").asText()).isIn("PAYMENT_DEADLINE_PASSED","STATE_CONFLICT");
                    assertThat(outcome).isIn(ExpiryService.Outcome.EXPIRED,ExpiryService.Outcome.BUSY);
                    // BUSY is retryable by the next scan/redelivery, after the competing TX commits.
                    expiry.expire(signal);
                    assertThat(view(trade).status()).isEqualTo("CANCELLED");
                    TradeInvariants.check(jdbc,json,trade.listing(),2,"TradeReserved","TradeCancelled");
                    assertThat(jdbc.queryForObject("SELECT count(*) FROM simulated_payments WHERE trade_id=?",Integer.class,trade.id())).isZero();
                    assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id=? AND event_type='TradeCancelled'",Integer.class,trade.id())).isEqualTo(1);
                } else {
                    assertThat(paid.status()).isEqualTo(200);
                    assertThat(outcome).isIn(ExpiryService.Outcome.NOT_DUE,ExpiryService.Outcome.UNCHANGED,ExpiryService.Outcome.BUSY);
                    assertThat(view(trade).status()).isEqualTo("PAID_SIMULATED");
                    TradeInvariants.check(jdbc,json,trade.listing(),1,"TradeReserved","TradePaymentSimulated");
                    assertThat(jdbc.queryForObject("SELECT count(*) FROM simulated_payments WHERE trade_id=?",Integer.class,trade.id())).isEqualTo(1);
                }
            }
        }
    }
    @Test void expiryAndOwnerCancellationProduceOneCancellationAndOneRelease() throws Exception {
        for(boolean expiryFirst:new boolean[]{true,false}) {
            var trade=reserve();var signal=overdue(trade);
            if(expiryFirst) {
                var applied=new java.util.concurrent.CountDownLatch(1);var commit=new java.util.concurrent.CountDownLatch(1);
                try(var pool=Executors.newFixedThreadPool(2)) {
                    var expiration=pool.submit(()->new org.springframework.transaction.support.TransactionTemplate(transactions).execute(status -> {
                        try {
                            var outcome=expiry.expire(signal);applied.countDown();
                            if(!commit.await(10,TimeUnit.SECONDS))throw new IllegalStateException("test commit gate timed out");
                            return outcome;
                        } catch(Exception failure){throw new IllegalStateException(failure);}
                    }));
                    try {
                        assertThat(applied.await(15,TimeUnit.SECONDS)).isTrue();
                        var cancel=pool.submit(()->command(trade,TradeExecution.Operation.CANCEL));
                        OrderedRace.queued(jdbc,1);commit.countDown();
                        assertThat(expiration.get(15,TimeUnit.SECONDS)).isEqualTo(ExpiryService.Outcome.EXPIRED);
                        assertThat(cancel.get(15,TimeUnit.SECONDS).status()).isEqualTo(200);
                    } finally {commit.countDown();}
                }
            } else {
                try(var pool=Executors.newSingleThreadExecutor();var connection=jdbc.getDataSource().getConnection()) {
                    connection.setAutoCommit(false);
                    try(var lock=connection.prepareStatement("SELECT listing_id FROM tradable_listings WHERE listing_id=? FOR UPDATE")) {
                        lock.setObject(1,trade.listing());lock.executeQuery().close();
                    }
                    var cancel=pool.submit(()->command(trade,TradeExecution.Operation.CANCEL));
                    OrderedRace.queued(jdbc,1);
                    assertThat(expiry.expire(signal)).isEqualTo(ExpiryService.Outcome.BUSY);
                    connection.commit();assertThat(cancel.get(15,TimeUnit.SECONDS).status()).isEqualTo(200);
                }
                assertThat(expiry.expire(signal)).isEqualTo(ExpiryService.Outcome.UNCHANGED);
            }
            assertThat(view(trade).cancellationReason()).isEqualTo(expiryFirst?"PAYMENT_TIMEOUT":"BUYER_CANCELLED");
            TradeInvariants.check(jdbc,json,trade.listing(),2,"TradeReserved","TradeCancelled");
            assertThat(view(trade).status()).isEqualTo("CANCELLED");
            assertThat(view(trade).version()).isEqualTo(2);
            assertThat(jdbc.queryForObject("SELECT version FROM tradable_listings WHERE listing_id=?",Long.class,trade.listing())).isEqualTo(3);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id=? AND event_type='TradeCancelled'",Integer.class,trade.id())).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM simulated_refunds WHERE trade_id=?",Integer.class,trade.id())).isZero();
        }
    }
    @Test void scanSkipsLockedAuthorityWithoutLockingTradeFirst() throws Exception {
        var locked=reserve();overdue(locked);var free=reserve();overdue(free);
        try(var connection=jdbc.getDataSource().getConnection()) {
            connection.setAutoCommit(false);
            try(var statement=connection.prepareStatement("SELECT listing_id FROM tradable_listings WHERE listing_id=? FOR UPDATE")) {
                statement.setObject(1,locked.listing());statement.executeQuery().close();
            }
            assertThat(expiry.expire(trigger(locked))).isEqualTo(ExpiryService.Outcome.BUSY);
            assertThat(new ExpiryScan(expiryMapper,expiry,new io.micrometer.core.instrument.simple.SimpleMeterRegistry()).scan()).isEqualTo(1);
            assertThat(view(locked).status()).isEqualTo("RESERVED");
            assertThat(view(free).status()).isEqualTo("CANCELLED");
            connection.commit();
        }
        assertThat(new ExpiryScan(expiryMapper,expiry,new io.micrometer.core.instrument.simple.SimpleMeterRegistry()).scan()).isEqualTo(1);
        assertThat(view(locked).status()).isEqualTo("CANCELLED");
    }
    @Test void failedOutboxRollsBackTheExpiryButDoesNotStarveOtherScanCandidates() throws Exception {
        var failed=reserve();var signal=overdue(failed);var good=reserve();overdue(good);
        jdbc.execute("ALTER TABLE outbox ADD CONSTRAINT reject_expiry_test CHECK (aggregate_id <> '"+failed.id()+"'::uuid) NOT VALID");
        try {
            assertThatThrownBy(()->expiry.expire(signal)).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            assertThat(view(failed).status()).isEqualTo("RESERVED");
            assertThat(view(failed).version()).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT status FROM tradable_listings WHERE listing_id=?",String.class,failed.listing())).isEqualTo("RESERVED");
            assertThat(new ExpiryScan(expiryMapper,expiry,new io.micrometer.core.instrument.simple.SimpleMeterRegistry()).scan()).isEqualTo(1);
            assertThat(view(good).status()).isEqualTo("CANCELLED");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id=?",Integer.class,failed.listing())).isEqualTo(1);
        } finally {jdbc.execute("ALTER TABLE outbox DROP CONSTRAINT reject_expiry_test");}
        assertThat(new ExpiryScan(expiryMapper,expiry,new io.micrometer.core.instrument.simple.SimpleMeterRegistry()).scan()).isEqualTo(1);
    }

}
