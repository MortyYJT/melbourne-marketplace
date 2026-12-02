package com.melbournemarketplace.trade;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.Ids;
import java.util.UUID;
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

@SpringBootTest
@AutoConfigureMockMvc
class TradeFlowTests extends TradeInfrastructureTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired Claims claims;
    @Autowired TradeExecution execution;
    record Reservation(UUID id, UUID listing, UUID buyer, UUID seller) {}
    ResultActions command(UUID id, UUID user, String action, UUID key) throws Exception {
        return mvc.perform(post("/api/v1/trades/"+id+"/"+action)
                .with(jwt().jwt(j->j.subject(user.toString()))).header("Idempotency-Key",key)
                .contentType(MediaType.APPLICATION_JSON).content("{}"));
    }
    ResultActions command(Reservation trade, UUID user, String action) throws Exception {
        return command(trade.id(),user,action,UUID.randomUUID());
    }
    Reservation reserve() throws Exception {
        UUID listing=Ids.newId(),buyer=Ids.newId(),seller=Ids.newId();
        jdbc.update("INSERT INTO tradable_listings VALUES (?,?,'ELIGIBLE',NULL,1,clock_timestamp())",listing,seller);
        String offer=mvc.perform(post("/api/v1/listings/"+listing+"/offers").with(jwt().jwt(j->j.subject(buyer.toString())))
                .header("Idempotency-Key",UUID.randomUUID()).contentType(MediaType.APPLICATION_JSON).content("{\"amountCents\":1200}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String trade=mvc.perform(post("/api/v1/offers/"+json.readTree(offer).get("id").asText()+"/accept")
                .with(jwt().jwt(j->j.subject(seller.toString()))).header("Idempotency-Key",UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return new Reservation(UUID.fromString(json.readTree(trade).get("id").asText()),listing,buyer,seller);
    }
    @Test void paymentAndBothConfirmationsCompleteAndExpireOtherOpenOffers() throws Exception {
        var trade=reserve();UUID other=Ids.newId();
        jdbc.update("INSERT INTO offers(id,listing_id,buyer_id,seller_id,amount_cents,status,version,created_at,updated_at) VALUES (?,?,?,?,1100,'OPEN',1,clock_timestamp(),clock_timestamp())",
                other,trade.listing(),Ids.newId(),trade.seller());
        command(trade,trade.buyer(),"payment-simulation").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAID_SIMULATED")).andExpect(jsonPath("$.paymentSimulation.amountCents").value(1200));
        command(trade,trade.seller(),"confirm-handover").andExpect(status().isOk()).andExpect(jsonPath("$.version").value(3))
                .andExpect(jsonPath("$.sellerConfirmedAt").isNotEmpty()).andExpect(jsonPath("$.buyerConfirmedAt").isEmpty());
        command(trade,trade.buyer(),"confirm-handover").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.version").value(4));
        assertThat(jdbc.queryForObject("SELECT status FROM tradable_listings WHERE listing_id=?",String.class,trade.listing())).isEqualTo("SOLD");
        assertThat(jdbc.queryForObject("SELECT status FROM offers WHERE id=?",String.class,other)).isEqualTo("EXPIRED");
        assertThat(jdbc.queryForList("SELECT event_type FROM outbox WHERE aggregate_id=? ORDER BY aggregate_version,event_type",String.class,trade.id()))
                .containsExactly("TradeExpirationCheckRequested","TradeReserved","TradePaymentSimulated","TradeHandoverConfirmed","TradeCompleted");
    }
    @Test void paidCancellationAfterOneConfirmationRefundsOnceAndReleases() throws Exception {
        var trade=reserve();
        command(trade,trade.buyer(),"payment-simulation").andExpect(status().isOk());
        command(trade,trade.buyer(),"confirm-handover").andExpect(status().isOk());
        String cancelled=command(trade,trade.seller(),"cancel").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED")).andExpect(jsonPath("$.refundSimulation.amountCents").value(1200))
                .andExpect(jsonPath("$.cancellationReason").value("SELLER_CANCELLED"))
                .andReturn().getResponse().getContentAsString();
        command(trade,trade.buyer(),"cancel").andExpect(status().isOk()).andExpect(content().json(cancelled));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM simulated_refunds WHERE trade_id=?",Integer.class,trade.id())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM tradable_listings WHERE listing_id=?",String.class,trade.listing())).isEqualTo("ELIGIBLE");
    }
    JsonNode view(Reservation trade,UUID user) throws Exception {
        return json.readTree(mvc.perform(get("/api/v1/trades/"+trade.id()).with(jwt().jwt(j->j.subject(user.toString()))))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
                .andReturn().getResponse().getContentAsString());
    }
    @Test void repeatsAndKeyedReplayDoNotAddAuditEventsOrVersions() throws Exception {
        var trade=reserve();UUID key=UUID.randomUUID();
        String paid=command(trade.id(),trade.buyer(),"payment-simulation",key).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        jdbc.update("UPDATE trades SET payment_due_at=clock_timestamp()-interval '1 second' WHERE id=?",trade.id());
        command(trade,trade.buyer(),"payment-simulation").andExpect(status().isOk()).andExpect(jsonPath("$.version").value(2));
        command(trade,trade.buyer(),"confirm-handover").andExpect(status().isOk());
        String first=view(trade,trade.buyer()).toString();
        command(trade,trade.buyer(),"confirm-handover").andExpect(status().isOk()).andExpect(content().json(first));
        command(trade,trade.seller(),"confirm-handover").andExpect(status().isOk());
        String completed=view(trade,trade.seller()).toString();
        for(UUID actor:java.util.List.of(trade.buyer(),trade.seller()))
            command(trade,actor,"confirm-handover").andExpect(status().isOk()).andExpect(content().json(completed));
        command(trade.id(),trade.buyer(),"payment-simulation",key).andExpect(status().isOk()).andExpect(content().json(paid));
        command(trade,trade.buyer(),"payment-simulation").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("STATE_CONFLICT"));
        command(trade,trade.buyer(),"cancel").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("STATE_CONFLICT"));
        assertThat(view(trade,trade.buyer()).get("version").asLong()).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM simulated_payments WHERE trade_id=?",Integer.class,trade.id())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id=?",Integer.class,trade.id())).isEqualTo(5);
    }
    @Test void latePaymentIsFinalConflictAndUnpaidCancellationHasNoRefund() throws Exception {
        var trade=reserve();UUID key=UUID.randomUUID();
        command(trade,trade.buyer(),"confirm-handover").andExpect(status().isConflict());
        jdbc.update("UPDATE trades SET payment_due_at=clock_timestamp()-interval '1 second' WHERE id=?",trade.id());
        command(trade.id(),trade.buyer(),"payment-simulation",key).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAYMENT_DEADLINE_PASSED"));
        assertThat(view(trade,trade.buyer()).get("status").asText()).isEqualTo("RESERVED");
        command(trade,trade.buyer(),"cancel").andExpect(status().isOk())
                .andExpect(jsonPath("$.cancellationReason").value("BUYER_CANCELLED"))
                .andExpect(jsonPath("$.paymentSimulation").isEmpty()).andExpect(jsonPath("$.refundSimulation").isEmpty());
        command(trade.id(),trade.buyer(),"payment-simulation",key).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAYMENT_DEADLINE_PASSED"));
        command(trade,trade.buyer(),"payment-simulation").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("STATE_CONFLICT"));
        command(trade,trade.seller(),"confirm-handover").andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM simulated_refunds WHERE trade_id=?",Integer.class,trade.id())).isZero();
    }
    @Test void authenticationOwnershipInputAndKeyErrors() throws Exception {
        var trade=reserve();var other=reserve();UUID key=UUID.randomUUID(),stranger=Ids.newId();
        mvc.perform(get("/api/v1/trades/"+trade.id())).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/trades/"+trade.id()).with(jwt().jwt(j->j.subject(stranger.toString())))).andExpect(status().isNotFound());
        for(String op:java.util.List.of("payment-simulation","confirm-handover","cancel")) {
            String path="/api/v1/trades/"+trade.id()+"/"+op;
            mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isUnauthorized());
            command(trade.id(),stranger,op,key).andExpect(status().isNotFound());
            command(Ids.newId(),trade.buyer(),op,key).andExpect(status().isNotFound());
            for(String body:java.util.List.of("null","[]","{\"amountCents\":1}","{\"buyerConfirmedAt\":\"2026-12-02T10:00:00Z\"}","{\"reason\":\"anything\"}"))
                mvc.perform(post(path).with(jwt().jwt(j->j.subject(trade.buyer().toString()))).header("Idempotency-Key",key)
                        .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isBadRequest());
            mvc.perform(post(path).with(jwt()).contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isBadRequest());
        }
        command(trade,trade.seller(),"payment-simulation").andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
        command(trade.id(),trade.seller(),"cancel",key).andExpect(status().isOk());
        // Same user/route/key with another authorized target is a mismatched intent.
        jdbc.update("UPDATE trades SET seller_id=? WHERE id=?",trade.seller(),other.id());
        command(other.id(),trade.seller(),"cancel",key).andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM idempotency_keys WHERE user_id=? AND route LIKE '%payment-simulation'",Integer.class,trade.seller())).isZero();
    }
    @Test void historyScopesBothRolesFiltersAndPaginationWithoutExposingOtherTrades() throws Exception {
        var a=reserve();var b=reserve();
        jdbc.update("UPDATE trades SET buyer_id=?,seller_id=?,created_at='2026-12-02T10:00:00Z' WHERE id=?",a.buyer(),a.seller(),b.id());
        jdbc.update("UPDATE trades SET created_at='2026-12-02T10:00:00Z' WHERE id=?",a.id());
        UUID high=a.id().compareTo(b.id())>0?a.id():b.id();
        for(String role:java.util.List.of("BUYER","SELLER")) {
            UUID user=role.equals("BUYER")?a.buyer():a.seller();
            mvc.perform(get("/api/v1/trades/mine?role="+role+"&size=1").with(jwt().jwt(j->j.subject(user.toString()))))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(2)).andExpect(jsonPath("$.items[0].id").value(high.toString()));
            mvc.perform(get("/api/v1/trades/mine?role="+role+"&listingId="+a.listing()+"&status=RESERVED").with(jwt().jwt(j->j.subject(user.toString()))))
                    .andExpect(jsonPath("$.totalElements").value(1));
            mvc.perform(get("/api/v1/trades/mine?role="+role+"&listingId="+a.listing()+"&status=COMPLETED").with(jwt().jwt(j->j.subject(user.toString()))))
                    .andExpect(jsonPath("$.items").isEmpty());
        }
        mvc.perform(get("/api/v1/trades/mine").with(jwt().jwt(j->j.subject(Ids.newId().toString()))))
                .andExpect(jsonPath("$.totalElements").value(0));
        for(String query:java.util.List.of("page=-1","page=10001","size=101","role=OTHER","status=OTHER","listingId=bad"))
            mvc.perform(get("/api/v1/trades/mine?"+query).with(jwt().jwt(j->j.subject(a.buyer().toString())))).andExpect(status().isBadRequest());
    }

    java.util.List<org.springframework.mock.web.MockHttpServletResponse> race(Reservation trade,String first,UUID a,String second,UUID b) throws Exception {
        return race(trade,first,a,second,b,true);
    }
    java.util.List<org.springframework.mock.web.MockHttpServletResponse> race(Reservation trade,String first,UUID a,String second,UUID b,boolean firstWins) throws Exception {
        var results=OrderedRace.run(jdbc,trade.listing(),firstWins,
                ()->command(trade,a,first).andReturn().getResponse(),()->command(trade,b,second).andReturn().getResponse());
        return java.util.List.of((org.springframework.mock.web.MockHttpServletResponse)results.get(0),
                (org.springframework.mock.web.MockHttpServletResponse)results.get(1));
    }

    int count(String table,UUID trade) {
        return jdbc.queryForObject("SELECT count(*) FROM "+table+" WHERE trade_id=?",Integer.class,trade);
    }
    @Test void concurrentPayAndCancelAlwaysEndCancelledWithAtMostOneMatchingRefund() throws Exception {
        for(int i=0;i<6;i++) {
            var trade=reserve();
            var results=race(trade,"payment-simulation",trade.buyer(),"cancel",trade.seller(),i%2==0);
            assertThat(results.get(0).getStatus()).isIn(200,409);
            assertThat(results.get(1).getStatus()).isEqualTo(200);
            assertThat(view(trade,trade.buyer()).get("status").asText()).isEqualTo("CANCELLED");
            int payments=count("simulated_payments",trade.id());
            assertThat(payments).isEqualTo(i%2==0?1:0);
            if(payments==1)TradeInvariants.check(jdbc,json,trade.listing(),2,"TradeReserved","TradePaymentSimulated","TradeCancelled");
            else TradeInvariants.check(jdbc,json,trade.listing(),2,"TradeReserved","TradeCancelled");
            assertThat(count("simulated_refunds",trade.id())).isEqualTo(payments);
            assertThat(jdbc.queryForObject("SELECT status FROM tradable_listings WHERE listing_id=?",String.class,trade.listing())).isEqualTo("ELIGIBLE");
        }
    }
    @Test void confirmationRacesCancelWithExactlyOneTerminalOutcome() throws Exception {
        for(boolean last:new boolean[]{false,true}) for(int i=0;i<4;i++) {
            var trade=reserve();
            command(trade,trade.buyer(),"payment-simulation").andExpect(status().isOk());
            if(last) command(trade,trade.buyer(),"confirm-handover").andExpect(status().isOk());
            var results=race(trade,"confirm-handover",trade.seller(),"cancel",trade.buyer(),i%2==0);
            var current=view(trade,trade.buyer());
            String state=current.get("status").asText();
            assertThat(state).isIn("COMPLETED","CANCELLED");
            assertThat(state).isEqualTo(last && i%2==0?"COMPLETED":"CANCELLED");
            var expected=new java.util.ArrayList<String>(java.util.List.of("TradeReserved","TradePaymentSimulated"));
            if(last || i%2==0)expected.add("TradeHandoverConfirmed");
            expected.add(state.equals("COMPLETED")?"TradeCompleted":"TradeCancelled");
            TradeInvariants.check(jdbc,json,trade.listing(),2,expected.toArray(String[]::new));
            assertThat(results.get(0).getStatus()).isIn(200,409);
            assertThat(results.get(1).getStatus()).isEqualTo(state.equals("CANCELLED")?200:409);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id=? AND event_type IN ('TradeCompleted','TradeCancelled')",Integer.class,trade.id())).isEqualTo(1);
            assertThat(count("simulated_refunds",trade.id())).isEqualTo(state.equals("CANCELLED")?1:0);
            assertThat(jdbc.queryForObject("SELECT status FROM tradable_listings WHERE listing_id=?",String.class,trade.listing()))
                    .isEqualTo(state.equals("CANCELLED")?"ELIGIBLE":"SOLD");
        }
    }
    @Test void concurrentConfirmationsBothSucceedAndOnlyOneCompletes() throws Exception {
        for(int i=0;i<4;i++) {
            var trade=reserve();command(trade,trade.buyer(),"payment-simulation").andExpect(status().isOk());
            var results=race(trade,"confirm-handover",trade.buyer(),"confirm-handover",trade.seller(),i%2==0);
            assertThat(results).allMatch(r->r.getStatus()==200);
            var completed=view(trade,trade.buyer());
            assertThat(completed.get("status").asText()).isEqualTo("COMPLETED");
            assertThat(completed.get("version").asLong()).isEqualTo(4);
            TradeInvariants.check(jdbc,json,trade.listing(),2,"TradeReserved","TradePaymentSimulated","TradeHandoverConfirmed","TradeCompleted");
            var first=json.readTree(jdbc.queryForObject("SELECT payload::text FROM outbox WHERE aggregate_id=? AND event_type='TradeHandoverConfirmed'",String.class,trade.id()));
            assertThat(!first.get("buyerConfirmedAt").isNull()).isEqualTo(i%2==0);
            assertThat(completed.get("buyerConfirmedAt").isNull()).isFalse();
            assertThat(completed.get("sellerConfirmedAt").isNull()).isFalse();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id=? AND event_type='TradeCompleted'",Integer.class,trade.id())).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id=? AND event_type='TradeHandoverConfirmed'",Integer.class,trade.id())).isEqualTo(1);
        }
    }
    @Test void simultaneousNewKeyPaymentAndCancellationRepeatsAreUnchanged() throws Exception {
        var trade=reserve();
        assertThat(race(trade,"payment-simulation",trade.buyer(),"payment-simulation",trade.buyer())).allMatch(r->r.getStatus()==200);
        assertThat(view(trade,trade.buyer()).get("version").asLong()).isEqualTo(2);
        assertThat(count("simulated_payments",trade.id())).isEqualTo(1);
        TradeInvariants.check(jdbc,json,trade.listing(),1,"TradeReserved","TradePaymentSimulated");
        assertThat(race(trade,"cancel",trade.buyer(),"cancel",trade.seller())).allMatch(r->r.getStatus()==200);
        assertThat(view(trade,trade.buyer()).get("version").asLong()).isEqualTo(3);
        assertThat(count("simulated_refunds",trade.id())).isEqualTo(1);
        TradeInvariants.check(jdbc,json,trade.listing(),2,"TradeReserved","TradePaymentSimulated","TradeCancelled");
        UUID buyer=Ids.newId();
        String offer=mvc.perform(post("/api/v1/listings/"+trade.listing()+"/offers").with(jwt().jwt(j->j.subject(buyer.toString())))
                .header("Idempotency-Key",UUID.randomUUID()).contentType(MediaType.APPLICATION_JSON).content("{\"amountCents\":1500}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String next=mvc.perform(post("/api/v1/offers/"+json.readTree(offer).get("id").asText()+"/accept").with(jwt().jwt(j->j.subject(trade.seller().toString())))
                .header("Idempotency-Key",UUID.randomUUID()).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        UUID nextTrade=UUID.fromString(json.readTree(next).get("id").asText());
        long version=jdbc.queryForObject("SELECT version FROM tradable_listings WHERE listing_id=?",Long.class,trade.listing());
        command(trade,trade.seller(),"cancel").andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT active_trade_id FROM tradable_listings WHERE listing_id=?",UUID.class,trade.listing())).isEqualTo(nextTrade);
        assertThat(jdbc.queryForObject("SELECT version FROM tradable_listings WHERE listing_id=?",Long.class,trade.listing())).isEqualTo(version);
        TradeInvariants.check(jdbc,json,trade.listing(),3,"TradeReserved","TradePaymentSimulated","TradeCancelled","TradeReserved");
    }
    @Test void staleClaimsCannotPayAndSameKeyReclaimsAnExpiredLease() throws Exception {
        var trade=reserve();UUID key=UUID.randomUUID();String route="POST /api/v1/trades/{id}/payment-simulation";
        String hash=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(trade.id())));
        var old=claims.claim(trade.buyer(),route,key,hash);
        command(trade.id(),trade.buyer(),"payment-simulation",key).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("REQUEST_IN_PROGRESS"));
        jdbc.update("UPDATE idempotency_keys SET lease_until=clock_timestamp()-interval '1 second' WHERE request_key=?",key);
        var fresh=claims.claim(trade.buyer(),route,key,hash);
        org.assertj.core.api.Assertions.assertThatThrownBy(()->execution.execute(old,TradeExecution.Operation.PAY,trade.id()))
                .isInstanceOf(com.melbournemarketplace.common.BusinessException.class)
                .extracting("errorCode").isEqualTo(com.melbournemarketplace.common.ErrorCode.REQUEST_IN_PROGRESS);
        assertThat(count("simulated_payments",trade.id())).isZero();
        assertThat(execution.execute(fresh,TradeExecution.Operation.PAY,trade.id()).status()).isEqualTo(200);
        TradeInvariants.check(jdbc,json,trade.listing(),1,"TradeReserved","TradePaymentSimulated");
    }

    @Test void failedTerminalOutboxInsertRollsBackRefundCompletionOffersAndAuthority() throws Exception {
        for(String operation:java.util.List.of("cancel","confirm-handover")) {
            var trade=reserve();UUID key=UUID.randomUUID(),other=Ids.newId();
            jdbc.update("INSERT INTO offers(id,listing_id,buyer_id,seller_id,amount_cents,status,version,created_at,updated_at) VALUES (?,?,?,?,900,'OPEN',1,clock_timestamp(),clock_timestamp())",
                    other,trade.listing(),Ids.newId(),trade.seller());
            command(trade,trade.buyer(),"payment-simulation").andExpect(status().isOk());
            command(trade,trade.buyer(),"confirm-handover").andExpect(status().isOk());
            jdbc.execute("ALTER TABLE outbox ADD CONSTRAINT reject_terminal_test CHECK (aggregate_id <> '"+trade.id()+"'::uuid) NOT VALID");
            try {
                command(trade.id(),trade.seller(),operation,key).andExpect(status().isInternalServerError()).andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));
                var current=view(trade,trade.buyer());
                assertThat(current.get("status").asText()).isEqualTo("PAID_SIMULATED");
                assertThat(current.get("version").asLong()).isEqualTo(3);
                assertThat(current.get("sellerConfirmedAt").isNull()).isTrue();
                assertThat(count("simulated_refunds",trade.id())).isZero();
                assertThat(jdbc.queryForObject("SELECT status FROM offers WHERE id=?",String.class,other)).isEqualTo("OPEN");
                assertThat(jdbc.queryForObject("SELECT status FROM tradable_listings WHERE listing_id=?",String.class,trade.listing())).isEqualTo("RESERVED");
                assertThat(jdbc.queryForObject("SELECT version FROM tradable_listings WHERE listing_id=?",Long.class,trade.listing())).isEqualTo(2);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id=?",Integer.class,trade.id())).isEqualTo(4);
            } finally {jdbc.execute("ALTER TABLE outbox DROP CONSTRAINT reject_terminal_test");}
            jdbc.update("UPDATE idempotency_keys SET lease_until=clock_timestamp()-interval '1 second' WHERE request_key=?",key);
            command(trade.id(),trade.seller(),operation,key).andExpect(status().isOk());
        }
    }
    @Test void authorityMismatchCannotReleaseSomeoneElsesReservation() throws Exception {
        var trade=reserve();UUID other=Ids.newId();
        jdbc.update("UPDATE tradable_listings SET active_trade_id=? WHERE listing_id=?",other,trade.listing());
        command(trade,trade.buyer(),"cancel").andExpect(status().isInternalServerError());
        assertThat(view(trade,trade.buyer()).get("status").asText()).isEqualTo("RESERVED");
        assertThat(jdbc.queryForObject("SELECT active_trade_id FROM tradable_listings WHERE listing_id=?",UUID.class,trade.listing())).isEqualTo(other);
        assertThat(count("simulated_refunds",trade.id())).isZero();
    }

}
