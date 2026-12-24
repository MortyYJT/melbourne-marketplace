package com.melbournemarketplace.trade;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.assertj.core.api.Assertions.*;

// Read committed database facts after workers finish; never infer success from HTTP results.
final class TradeInvariants {
    static void check(JdbcTemplate db,ObjectMapper json,UUID listing,int authorityEvents,String... lifecycle) throws Exception {
        var authority=db.queryForMap("SELECT * FROM tradable_listings WHERE listing_id=?",listing);
        var trades=db.queryForList("SELECT * FROM trades WHERE listing_id=?",listing);
        var active=trades.stream().filter(t->List.of("RESERVED","PAID_SIMULATED").contains(t.get("status"))).toList();
        assertThat(active).hasSizeLessThanOrEqualTo(1);
        if(authority.get("status").equals("RESERVED")) {
            assertThat(active).hasSize(1);
            assertThat(authority.get("active_trade_id")).isEqualTo(active.getFirst().get("id"));
        } else {assertThat(active).isEmpty();assertThat(authority.get("active_trade_id")).isNull();}
        assertThat(trades.stream().filter(t->t.get("status").equals("COMPLETED")).count())
                .isEqualTo(authority.get("status").equals("SOLD")?1:0);
        if(authority.get("status").equals("SOLD"))
            assertThat(db.queryForObject("SELECT count(*) FROM offers WHERE listing_id=? AND status='OPEN'",Integer.class,listing)).isZero();
        for(var trade:trades) {
            UUID id=(UUID)trade.get("id");String status=(String)trade.get("status");
            var offer=db.queryForMap("SELECT * FROM offers WHERE id=?",trade.get("offer_id"));
            for(String field:List.of("listing_id","buyer_id","seller_id","amount_cents","currency"))
                assertThat(trade.get(field)).as(field+" frozen from offer").isEqualTo(offer.get(field));
            assertThat(offer.get("status")).isEqualTo("ACCEPTED");assertThat(offer.get("trade_id")).isEqualTo(id);
            var payments=db.queryForList("SELECT * FROM simulated_payments WHERE trade_id=?",id);
            var refunds=db.queryForList("SELECT * FROM simulated_refunds WHERE trade_id=?",id);
            assertThat(payments).hasSizeLessThanOrEqualTo(1);assertThat(refunds).hasSizeLessThanOrEqualTo(1);
            if(status.equals("RESERVED")) {assertThat(payments).isEmpty();assertThat(refunds).isEmpty();}
            if(List.of("PAID_SIMULATED","COMPLETED").contains(status)) {assertThat(payments).hasSize(1);assertThat(refunds).isEmpty();}
            if(status.equals("CANCELLED")) assertThat(refunds).hasSize(payments.size());
            for(var audit:payments) {
                assertThat(audit.get("amount_cents")).isEqualTo(trade.get("amount_cents"));
                assertThat(audit.get("currency")).isEqualTo(trade.get("currency"));
            }
            for(var audit:refunds) {
                assertThat(audit.get("payment_id")).isEqualTo(payments.getFirst().get("id"));
                assertThat(audit.get("amount_cents")).isEqualTo(trade.get("amount_cents"));
                assertThat(audit.get("currency")).isEqualTo(trade.get("currency"));
            }
            var events=db.queryForList("SELECT * FROM outbox WHERE aggregate_id=? AND event_type<>'TradeExpirationCheckRequested' ORDER BY aggregate_version",id);
            assertThat(events).hasSize(((Long)trade.get("version")).intValue());
            for(int i=0;i<events.size();i++) assertThat(events.get(i).get("aggregate_version")).isEqualTo((long)i+1);
            assertThat(events.getFirst().get("event_type")).isEqualTo("TradeReserved");
            assertThat(events.stream().filter(e->e.get("event_type").equals("TradeCompleted")).count()).isEqualTo(status.equals("COMPLETED")?1:0);
            assertThat(events.stream().filter(e->e.get("event_type").equals("TradeCancelled")).count()).isEqualTo(status.equals("CANCELLED")?1:0);
            var last=json.readTree(events.getLast().get("payload").toString());
            assertThat(last.get("status").asText()).isEqualTo(status);
            assertThat(last.get("amountCents").asLong()).isEqualTo(trade.get("amount_cents"));
            assertThat(java.time.Instant.parse(last.get("updatedAt").asText())).isEqualTo(((java.sql.Timestamp)trade.get("updated_at")).toInstant());
            assertThat(last.get("paymentSimulation").isNull()).isEqualTo(payments.isEmpty());
            assertThat(last.get("refundSimulation").isNull()).isEqualTo(refunds.isEmpty());
            if(!payments.isEmpty())assertThat(last.get("paymentSimulation").get("id").asText()).isEqualTo(payments.getFirst().get("id").toString());
            if(!refunds.isEmpty())assertThat(last.get("refundSimulation").get("id").asText()).isEqualTo(refunds.getFirst().get("id").toString());
        }
        var all=db.queryForList("SELECT * FROM outbox WHERE aggregate_id=? OR aggregate_id IN (SELECT id FROM trades WHERE listing_id=?)",listing,listing);
        var expected=new HashMap<String,Long>();
        if(authorityEvents>0)expected.put("ListingTradabilityChanged",(long)authorityEvents);
        for(String type:lifecycle)expected.merge(type,1L,Long::sum);
        if(expected.containsKey("TradeReserved"))expected.put("TradeExpirationCheckRequested",expected.get("TradeReserved"));
        assertThat(all.stream().collect(Collectors.groupingBy(e->(String)e.get("event_type"),Collectors.counting()))).isEqualTo(expected);
        for(var e:all) {
            var body=json.readTree(e.get("payload").toString());
            assertThat(body.get("eventId").asText()).isEqualTo(e.get("event_id").toString());
            assertThat(((UUID)e.get("event_id")).version()).isEqualTo(7);
            assertThat(body.get("version").asLong()).isEqualTo(e.get("aggregate_version"));
            assertThat(body.get("correlationId").asText()).isEqualTo(e.get("correlation_id"));
        }
        var authoritySnapshots=all.stream().filter(e->e.get("event_type").equals("ListingTradabilityChanged"))
                .max(Comparator.comparingLong(e->(Long)e.get("aggregate_version")));
        if(authoritySnapshots.isPresent()) {
            var last=json.readTree(authoritySnapshots.get().get("payload").toString());
            assertThat(last.get("version").asLong()).isEqualTo(authority.get("version"));
            assertThat(last.get("status").asText()).isEqualTo(authority.get("status"));
        }
    }
}
