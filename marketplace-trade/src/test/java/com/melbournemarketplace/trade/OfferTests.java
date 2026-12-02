package com.melbournemarketplace.trade;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.Ids;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties="marketplace.internal-token=offers-test-only")
@AutoConfigureMockMvc
class OfferTests extends TradeInfrastructureTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired Claims claims;
    @Autowired OfferExecution execution;
    UUID authority(UUID seller) {
        UUID id=Ids.newId();
        jdbc.update("INSERT INTO tradable_listings VALUES (?,?,'ELIGIBLE',NULL,1,clock_timestamp())",id,seller);
        return id;
    }
    ResultActions submit(UUID id, UUID buyer, UUID key, long amount) throws Exception {
        return postAs("/api/v1/listings/"+id+"/offers",buyer,key,"{\"amountCents\":"+amount+"}");
    }
    ResultActions postAs(String path,UUID user,UUID key,String body) throws Exception {
        return mvc.perform(post(path).with(jwt().jwt(j->j.subject(user.toString())))
                .header("Idempotency-Key",key).contentType(MediaType.APPLICATION_JSON).content(body));
    }
    UUID offer(UUID listing,UUID buyer) throws Exception {
        return UUID.fromString(json.readTree(submit(listing,buyer,UUID.randomUUID(),1200).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).get("id").asText());
    }
    @Test void submitAcceptAndReplayFreezeMoneyAndWriteThreeEvents() throws Exception {
        UUID seller=Ids.newId(),buyer=Ids.newId(),listing=authority(seller),key=UUID.randomUUID();
        String offer=submit(listing,buyer,key,1200).andExpect(status().isCreated()).andExpect(header().string("Cache-Control","no-store"))
                .andReturn().getResponse().getContentAsString();
        submit(listing,buyer,key,1200).andExpect(status().isCreated()).andExpect(content().json(offer));
        String path="/api/v1/offers/"+json.readTree(offer).get("id").asText()+"/accept";
        UUID acceptKey=UUID.randomUUID();
        String trade=postAs(path,seller,acceptKey,"{}").andExpect(status().isCreated())
                .andExpect(jsonPath("$.amountCents").value(1200)).andExpect(jsonPath("$.status").value("RESERVED"))
                .andReturn().getResponse().getContentAsString();
        var snapshot=json.readTree(trade);
        assertThat(java.time.Duration.between(java.time.Instant.parse(snapshot.get("createdAt").asText()),
                java.time.Instant.parse(snapshot.get("paymentDueAt").asText()))).isEqualTo(java.time.Duration.ofMinutes(30));
        var rows=jdbc.queryForList("SELECT payload::text FROM outbox WHERE aggregate_id=?",String.class,
                UUID.fromString(snapshot.get("id").asText()));
        assertThat(rows).hasSize(2);
        for(String row:rows) {
            var event=json.readTree(row);
            assertThat(UUID.fromString(event.get("eventId").asText()).version()).isEqualTo(7);
            assertThat(event.get("tradeId").asText()).isEqualTo(snapshot.get("id").asText());
            assertThat(event.get("version").asLong()).isEqualTo(1);
            if(event.get("eventType").asText().equals("TradeReserved")) {
                assertThat(event.get("amountCents").asLong()).isEqualTo(1200);
                assertThat(event.get("paymentSimulation").isNull()).isTrue();
            } else {
                assertThat(event.get("eventType").asText()).isEqualTo("TradeExpirationCheckRequested");
                assertThat(event.get("dueAt")).isEqualTo(snapshot.get("paymentDueAt"));
            }
        }
        postAs(path,seller,acceptKey,"{}").andExpect(status().isCreated()).andExpect(content().json(trade))
                .andExpect(header().string("Location","/api/v1/trades/"+json.readTree(trade).get("id").asText()));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM trades WHERE listing_id=?",Integer.class,listing)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id IN (?,?)",Integer.class,listing,
                UUID.fromString(json.readTree(trade).get("id").asText()))).isEqualTo(3);
    }
    @Test void competingAcceptsCreateExactlyOneTrade() throws Exception {
        for(boolean firstWins:new boolean[]{true,false}) {
            UUID seller=Ids.newId(),listing=authority(seller),a=offer(listing,Ids.newId()),b=offer(listing,Ids.newId());
            var results=OrderedRace.run(jdbc,listing,firstWins,
                    ()->postAs("/api/v1/offers/"+a+"/accept",seller,UUID.randomUUID(),"{}").andReturn().getResponse().getStatus(),
                    ()->postAs("/api/v1/offers/"+b+"/accept",seller,UUID.randomUUID(),"{}").andReturn().getResponse().getStatus());
            assertThat(results).containsExactly(firstWins?201:409,firstWins?409:201);
            assertThat(jdbc.queryForObject("SELECT offer_id FROM trades WHERE listing_id=?",UUID.class,listing)).isEqualTo(firstWins?a:b);
            TradeInvariants.check(jdbc,json,listing,1,"TradeReserved");
        }
    }

    @Test void validationAuthenticationAndParticipantErrors() throws Exception {
        UUID seller=Ids.newId(),buyer=Ids.newId(),listing=authority(seller),key=UUID.randomUUID();
        String submitPath="/api/v1/listings/"+listing+"/offers";
        mvc.perform(post(submitPath).contentType(MediaType.APPLICATION_JSON).content("{\"amountCents\":10}"))
                .andExpect(status().isUnauthorized());
        for(String body:List.of("{}","{\"amountCents\":-1}","{\"amountCents\":1.5}","{\"amountCents\":9007199254740992}",
                "{\"amountCents\":10,\"buyerId\":\""+buyer+"\"}"))
            postAs(submitPath,buyer,key,body).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        mvc.perform(post(submitPath).with(jwt()).contentType(MediaType.APPLICATION_JSON).content("{\"amountCents\":10}"))
                .andExpect(status().isBadRequest());
        submit(listing,seller,key,100).andExpect(status().isForbidden());
        submit(Ids.newId(),buyer,key,100).andExpect(status().isNotFound());
        UUID id=offer(listing,buyer);
        for(String op:List.of("accept","reject","withdraw")) {
            String path="/api/v1/offers/"+id+"/"+op;
            postAs(path,Ids.newId(),key,"{}").andExpect(status().isNotFound());
            postAs(path,op.equals("withdraw")?seller:buyer,key,"{}").andExpect(status().isForbidden());
            postAs(path,op.equals("withdraw")?buyer:seller,key,"{\"amountCents\":10}").andExpect(status().isBadRequest());
            postAs(path,op.equals("withdraw")?buyer:seller,key,"null").andExpect(status().isBadRequest());
        }
    }
    @Test void rejectWithdrawAndStoredBusinessConflicts() throws Exception {
        UUID seller=Ids.newId(),buyer=Ids.newId(),listing=authority(seller),submitKey=UUID.randomUUID();
        submit(listing,buyer,submitKey,100).andExpect(status().isCreated());
        submit(listing,buyer,submitKey,101).andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
        submit(authority(seller),buyer,submitKey,100).andExpect(status().isUnprocessableEntity());
        UUID duplicate=UUID.randomUUID();
        submit(listing,buyer,duplicate,200).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("OFFER_ALREADY_OPEN"));
        UUID id=jdbc.queryForObject("SELECT id FROM offers WHERE listing_id=?",UUID.class,listing);
        UUID rejectKey=UUID.randomUUID();
        String reject="/api/v1/offers/"+id+"/reject",withdraw="/api/v1/offers/"+id+"/withdraw";
        String rejected=postAs(reject,seller,rejectKey,"{}").andExpect(status().isOk()).andExpect(jsonPath("$.version").value(2))
                .andReturn().getResponse().getContentAsString();
        postAs(reject,seller,rejectKey,"{}").andExpect(content().json(rejected));
        postAs(reject,seller,UUID.randomUUID(),"{}").andExpect(content().json(rejected));
        postAs(withdraw,buyer,UUID.randomUUID(),"{}").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("STATE_CONFLICT"));
        submit(listing,buyer,duplicate,200).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("OFFER_ALREADY_OPEN"));
        UUID next=offer(listing,buyer); String nextPath="/api/v1/offers/"+next+"/withdraw";
        String withdrawn=postAs(nextPath,buyer,UUID.randomUUID(),"{}").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("WITHDRAWN")).andReturn().getResponse().getContentAsString();
        postAs(nextPath,buyer,UUID.randomUUID(),"{}").andExpect(content().json(withdrawn));
        postAs("/api/v1/offers/"+next+"/accept",seller,UUID.randomUUID(),"{}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("STATE_CONFLICT"));
    }
    @Test void listingEligibilityErrorsAndAcceptedNoReopening() throws Exception {
        UUID seller=Ids.newId(),buyer=Ids.newId();
        for(String state:List.of("INELIGIBLE","SOLD")) {
            UUID listing=authority(seller),id=offer(listing,buyer);
            jdbc.update("UPDATE tradable_listings SET status=? WHERE listing_id=?",state,listing);
            String code=state.equals("SOLD")?"LISTING_SOLD":"LISTING_LOCKED";
            submit(listing,Ids.newId(),UUID.randomUUID(),0).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value(code));
            postAs("/api/v1/offers/"+id+"/accept",seller,UUID.randomUUID(),"{}").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value(code));
        }
        UUID listing=authority(seller),id=offer(listing,buyer);
        postAs("/api/v1/offers/"+id+"/accept",seller,UUID.randomUUID(),"{}").andExpect(status().isCreated());
        submit(listing,Ids.newId(),UUID.randomUUID(),0).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("LISTING_LOCKED"));
        postAs("/api/v1/offers/"+id+"/reject",seller,UUID.randomUUID(),"{}").andExpect(status().isConflict());
        postAs("/api/v1/offers/"+id+"/withdraw",buyer,UUID.randomUUID(),"{}").andExpect(status().isConflict());
    }
    @Test void mineUsesParticipantAndFiltersWithDeterministicPagination() throws Exception {
        UUID seller=Ids.newId(),buyer=Ids.newId(),listing=authority(seller);
        UUID a=offer(listing,buyer),b=offer(authority(seller),buyer);
        jdbc.update("UPDATE offers SET created_at='2026-12-02T10:00:00Z' WHERE id IN (?,?)",a,b);
        UUID high=a.compareTo(b)>0?a:b,low=high.equals(a)?b:a;
        for(String role:List.of("BUYER","SELLER")) {
            UUID caller=role.equals("BUYER")?buyer:seller;
            mvc.perform(get("/api/v1/offers/mine?role="+role+"&size=1").with(jwt().jwt(j->j.subject(caller.toString()))))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(2)).andExpect(jsonPath("$.items[0].id").value(high.toString()));
            mvc.perform(get("/api/v1/offers/mine?role="+role+"&size=1&page=1").with(jwt().jwt(j->j.subject(caller.toString()))))
                    .andExpect(jsonPath("$.items[0].id").value(low.toString()));
        }
        mvc.perform(get("/api/v1/offers/mine?listingId="+listing+"&status=OPEN").with(jwt().jwt(j->j.subject(buyer.toString()))))
                .andExpect(jsonPath("$.totalElements").value(1)).andExpect(header().string("Cache-Control","no-store"));
        mvc.perform(get("/api/v1/offers/mine").with(jwt().jwt(j->j.subject(Ids.newId().toString())))).andExpect(jsonPath("$.totalElements").value(0));
        for(String query:List.of("size=101","page=10001","page=-1","role=OTHER","status=OTHER","listingId=bad"))
            mvc.perform(get("/api/v1/offers/mine?"+query).with(jwt())).andExpect(status().isBadRequest());
    }
    @Test void duplicateSubmissionsAndReplayAreConcurrentDatabaseTransactions() throws Exception {
        UUID seller=Ids.newId(),buyer=Ids.newId();
        for(boolean sameKey:new boolean[]{true,false}) {
            UUID listing=authority(seller),key=UUID.randomUUID();var barrier=new CyclicBarrier(2);
            try(var pool=Executors.newFixedThreadPool(2)) {
                var a=pool.submit(()->{barrier.await();return submit(listing,buyer,key,100).andReturn().getResponse().getStatus();});
                var b=pool.submit(()->{barrier.await();return submit(listing,buyer,sameKey?key:UUID.randomUUID(),100).andReturn().getResponse().getStatus();});
                var results=List.of(a.get(),b.get());
                if(sameKey) assertThat(results).contains(201).allMatch(code->code==201||code==409);
                else assertThat(results).containsExactlyInAnyOrder(201,409);
            }
            assertThat(jdbc.queryForObject("SELECT count(*) FROM offers WHERE listing_id=?",Integer.class,listing)).isEqualTo(1);
            if(sameKey) submit(listing,buyer,key,100).andExpect(status().isCreated());
            TradeInvariants.check(jdbc,json,listing,0);
        }
    }

    @Test void leasesFenceOldExecutionsAndCompletedReceiptsExpireAfter24Hours() throws Exception {
        UUID seller=Ids.newId(),buyer=Ids.newId(),listing=authority(seller),key=UUID.randomUUID();
        String route="POST /api/v1/listings/{id}/offers";
        String hash=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(json.writeValueAsBytes(new OfferService.Input(listing,100L))));
        var old=claims.claim(buyer,route,key,hash);
        submit(listing,buyer,key,100).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("REQUEST_IN_PROGRESS"));
        jdbc.update("UPDATE idempotency_keys SET lease_until=clock_timestamp()-interval '1 second' WHERE request_key=?",key);
        var fresh=claims.claim(buyer,route,key,hash);
        assertThat(fresh.claimToken()).isNotEqualTo(old.claimToken());
        org.assertj.core.api.Assertions.assertThatThrownBy(()->execution.execute(old,OfferExecution.Operation.SUBMIT,listing,100L))
                .isInstanceOf(com.melbournemarketplace.common.BusinessException.class)
                .extracting("errorCode").isEqualTo(com.melbournemarketplace.common.ErrorCode.REQUEST_IN_PROGRESS);
        assertThat(execution.execute(fresh,OfferExecution.Operation.SUBMIT,listing,100L).status()).isEqualTo(201);
        UUID offer=jdbc.queryForObject("SELECT id FROM offers WHERE listing_id=?",UUID.class,listing);
        postAs("/api/v1/offers/"+offer+"/withdraw",buyer,UUID.randomUUID(),"{}").andExpect(status().isOk());
        submit(listing,buyer,key,100).andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("OPEN"));
        jdbc.update("UPDATE idempotency_keys SET completed_at=clock_timestamp()-interval '25 hours' WHERE request_key=?",key);
        submit(listing,buyer,key,200).andExpect(status().isCreated()).andExpect(jsonPath("$.amountCents").value(200));
    }
    @Test void outboxFailureRollsBackTheWholeAcceptanceAndSameKeyCanRecover() throws Exception {
        UUID seller=Ids.newId(),listing=authority(seller),id=offer(listing,Ids.newId()),key=UUID.randomUUID();
        jdbc.execute("ALTER TABLE outbox ADD CONSTRAINT reject_accept_test CHECK (aggregate_id <> '"+listing+"'::uuid) NOT VALID");
        try {
            postAs("/api/v1/offers/"+id+"/accept",seller,key,"{}").andExpect(status().isInternalServerError());
            assertThat(jdbc.queryForObject("SELECT status FROM tradable_listings WHERE listing_id=?",String.class,listing)).isEqualTo("ELIGIBLE");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM trades WHERE listing_id=?",Integer.class,listing)).isZero();
            assertThat(jdbc.queryForObject("SELECT status FROM offers WHERE id=?",String.class,id)).isEqualTo("OPEN");
            assertThat(jdbc.queryForObject("SELECT status FROM idempotency_keys WHERE request_key=?",String.class,key)).isEqualTo("IN_PROGRESS");
        } finally { jdbc.execute("ALTER TABLE outbox DROP CONSTRAINT reject_accept_test"); }
        jdbc.update("UPDATE idempotency_keys SET lease_until=clock_timestamp()-interval '1 second' WHERE request_key=?",key);
        postAs("/api/v1/offers/"+id+"/accept",seller,key,"{}").andExpect(status().isCreated());
        TradeInvariants.check(jdbc,json,listing,1,"TradeReserved");
    }

}
