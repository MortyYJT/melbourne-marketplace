package com.melbournemarketplace.trade;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.Ids;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.redisson.Redisson;
import org.redisson.config.Config;
import org.testcontainers.containers.GenericContainer;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

@SpringBootTest
class TradeRecoveryTests extends TradeInfrastructureTest {
    @Autowired OfferService offers;
    @Autowired TradeService trades;
    @Autowired TradabilityService authority;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    UUID listing(UUID seller) throws Exception {
        UUID id=Ids.newId();authority.command(id,UUID.randomUUID(),new EligibilityCommand(seller,true,0L));return id;
    }
    Offer offer(UUID listing,UUID buyer,long amount) throws Exception {
        return json.readValue(offers.execute(listing,buyer,UUID.randomUUID(),OfferExecution.Operation.SUBMIT,amount).body(),Offer.class);
    }
    CommandResult accept(Offer offer) throws Exception {
        return offers.execute(offer.id(),offer.sellerId(),UUID.randomUUID(),OfferExecution.Operation.ACCEPT,null);
    }
    @Test void expiredRedisHolderResumesButCannotStealTheDatabaseReservation() throws Exception {
        try(var redis=new GenericContainer<>("redis:7.4").withExposedPorts(6379)) {
            redis.start();var config=new Config();config.useSingleServer().setAddress("redis://"+redis.getHost()+":"+redis.getMappedPort(6379))
                    .setConnectionMinimumIdleSize(1).setConnectionPoolSize(2);
            var client=Redisson.create(config);
            try(var workers=Executors.newFixedThreadPool(2)) {
                UUID seller=Ids.newId(),listing=listing(seller);var old=offer(listing,Ids.newId(),1200);var fresh=offer(listing,Ids.newId(),1500);
                var held=new CountDownLatch(1);var resume=new CountDownLatch(1);String key="test:reservation:"+listing;
                var oldWorker=workers.submit(()-> {
                    client.getLock(key).lock(150,TimeUnit.MILLISECONDS);held.countDown();resume.await(10,TimeUnit.SECONDS);
                    return accept(old);
                });
                assertThat(held.await(15,TimeUnit.SECONDS)).isTrue();
                await().atMost(Duration.ofSeconds(15)).until(()->!client.getLock(key).isLocked());
                var winner=workers.submit(()-> {
                    var lock=client.getLock(key);lock.lock(5,TimeUnit.SECONDS);
                    try{return accept(fresh);}finally{lock.unlock();}
                });
                assertThat(winner.get(10,TimeUnit.SECONDS).status()).isEqualTo(201);
                resume.countDown();assertThat(oldWorker.get(10,TimeUnit.SECONDS).status()).isEqualTo(409);
                assertThat(db.queryForObject("SELECT offer_id FROM trades WHERE listing_id=?",UUID.class,listing)).isEqualTo(fresh.id());
                TradeInvariants.check(db,json,listing,2,"TradeReserved");
            } finally {client.shutdown();}
        }
    }
    @Test void failedTradeInsertAfterReservationRollsBackAndCrashClaimCanRetry() throws Exception {
        UUID seller=Ids.newId(),listing=listing(seller),key=UUID.randomUUID();var offer=offer(listing,Ids.newId(),1200);
        db.execute("ALTER TABLE trades ADD CONSTRAINT reject_race_insert CHECK (listing_id <> '"+listing+"'::uuid) NOT VALID");
        try {
            assertThatThrownBy(()->offers.execute(offer.id(),seller,key,OfferExecution.Operation.ACCEPT,null))
                    .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            TradeInvariants.check(db,json,listing,1);
            assertThat(db.queryForObject("SELECT status FROM offers WHERE id=?",String.class,offer.id())).isEqualTo("OPEN");
            assertThat(db.queryForObject("SELECT status FROM idempotency_keys WHERE request_key=?",String.class,key)).isEqualTo("IN_PROGRESS");
        } finally {db.execute("ALTER TABLE trades DROP CONSTRAINT reject_race_insert");}
        db.update("UPDATE idempotency_keys SET lease_until=clock_timestamp()-interval '1 second' WHERE request_key=?",key);
        var success=offers.execute(offer.id(),seller,key,OfferExecution.Operation.ACCEPT,null);
        assertThat(success.status()).isEqualTo(201);
        var replay=offers.execute(offer.id(),seller,key,OfferExecution.Operation.ACCEPT,null);
        assertThat(replay.status()).isEqualTo(success.status());assertThat(replay.location()).isEqualTo(success.location());
        assertThat(json.readTree(replay.body())).isEqualTo(json.readTree(success.body()));
        TradeInvariants.check(db,json,listing,2,"TradeReserved");
    }
    @Test void soldListingCannotReopenAndMoneyAlwaysComesFromItsOffer() throws Exception {
        UUID seller=Ids.newId(),buyer=Ids.newId(),listing=listing(seller);var accepted=offer(listing,buyer,1733);var other=offer(listing,Ids.newId(),9999);
        var trade=json.readValue(accept(accepted).body(),TradeView.class);
        trades.execute(trade.id(),buyer,UUID.randomUUID(),TradeExecution.Operation.PAY);
        trades.execute(trade.id(),seller,UUID.randomUUID(),TradeExecution.Operation.CONFIRM);
        trades.execute(trade.id(),buyer,UUID.randomUUID(),TradeExecution.Operation.CONFIRM);
        long version=authority.get(listing).version();
        assertThat(accept(other).status()).isEqualTo(409);
        assertThat(authority.command(listing,UUID.randomUUID(),new EligibilityCommand(seller,true,version)).code())
                .isEqualTo(com.melbournemarketplace.common.ErrorCode.LISTING_SOLD);
        assertThat(authority.command(listing,UUID.randomUUID(),new EligibilityCommand(seller,false,version)).code())
                .isEqualTo(com.melbournemarketplace.common.ErrorCode.LISTING_SOLD);
        assertThat(trades.execute(trade.id(),buyer,UUID.randomUUID(),TradeExecution.Operation.CANCEL).status()).isEqualTo(409);
        assertThat(authority.get(listing).version()).isEqualTo(version);
        assertThat(db.queryForObject("SELECT amount_cents FROM simulated_payments WHERE trade_id=?",Long.class,trade.id())).isEqualTo(1733);
        TradeInvariants.check(db,json,listing,3,"TradeReserved","TradePaymentSimulated","TradeHandoverConfirmed","TradeCompleted");
    }
}
