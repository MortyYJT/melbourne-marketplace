package com.melbournemarketplace.trade;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.*;

@Mapper
interface TradeMapper {
    // One statement keeps the trade version and its audit records in the same read snapshot.
    String VIEW = """
            SELECT jsonb_build_object(
                'id',t.id,'listingId',t.listing_id,'offerId',t.offer_id,
                'buyerId',t.buyer_id,'sellerId',t.seller_id,'amountCents',t.amount_cents,'currency',t.currency,
                'status',t.status,'version',t.version,'paymentDueAt',t.payment_due_at,
                'buyerConfirmedAt',t.buyer_confirmed_at,'sellerConfirmedAt',t.seller_confirmed_at,
                'paymentSimulation',CASE WHEN p.id IS NULL THEN NULL ELSE jsonb_build_object(
                    'id',p.id,'amountCents',p.amount_cents,'currency',p.currency,'simulatedAt',p.simulated_at) END,
                'refundSimulation',CASE WHEN r.id IS NULL THEN NULL ELSE jsonb_build_object(
                    'id',r.id,'paymentId',r.payment_id,'amountCents',r.amount_cents,'currency',r.currency,'simulatedAt',r.simulated_at) END,
                'cancellationReason',t.cancellation_reason,'cancelledAt',t.cancelled_at,'completedAt',t.completed_at,
                'createdAt',t.created_at,'updatedAt',t.updated_at)::text
            FROM trades t LEFT JOIN simulated_payments p ON p.trade_id=t.id LEFT JOIN simulated_refunds r ON r.trade_id=t.id
            """;
    @Select(VIEW+" WHERE t.id=#{id}") String find(UUID id);
    @Select("SELECT clock_timestamp()") Instant now();
    @Select("SELECT listing_id FROM trades WHERE id=#{id}") UUID listingId(UUID id);
    @Select("SELECT id FROM trades WHERE id=#{id} FOR UPDATE") UUID lock(UUID id);
    @Insert("""
            INSERT INTO simulated_payments(id,trade_id,amount_cents,currency,simulated_at)
            VALUES(#{payment},#{trade.id},#{trade.amountCents},#{trade.currency},#{now})
            """) int payment(@Param("trade") TradeView trade,@Param("payment") UUID payment,@Param("now") Instant now);
    @Update("""
            UPDATE trades SET status='PAID_SIMULATED',version=version+1,updated_at=#{now}
            WHERE id=#{id} AND version=#{version} AND status='RESERVED'
            """) int pay(@Param("id") UUID id,@Param("version") long version,@Param("now") Instant now);
    @Update("""
            UPDATE trades SET buyer_confirmed_at=CASE WHEN #{buyer} THEN #{now} ELSE buyer_confirmed_at END,
                seller_confirmed_at=CASE WHEN NOT #{buyer} THEN #{now} ELSE seller_confirmed_at END,
                status=CASE WHEN #{complete} THEN 'COMPLETED' ELSE 'PAID_SIMULATED' END,
                completed_at=CASE WHEN #{complete} THEN CAST(#{now} AS timestamptz) ELSE NULL END,version=version+1,updated_at=#{now}
            WHERE id=#{id} AND version=#{version} AND status='PAID_SIMULATED'
            """) int confirm(@Param("id") UUID id,@Param("version") long version,@Param("buyer") boolean buyer,
                              @Param("complete") boolean complete,@Param("now") Instant now);
    @Insert("""
            INSERT INTO simulated_refunds(id,trade_id,payment_id,amount_cents,currency,simulated_at)
            VALUES(#{refund},#{trade.id},#{trade.paymentSimulation.id},#{trade.amountCents},#{trade.currency},#{now})
            """) int refund(@Param("trade") TradeView trade,@Param("refund") UUID refund,@Param("now") Instant now);
    @Update("""
            UPDATE trades SET status='CANCELLED',cancellation_reason=#{reason},cancelled_at=#{now},version=version+1,updated_at=#{now}
            WHERE id=#{id} AND version=#{version} AND status IN ('RESERVED','PAID_SIMULATED')
            """) int cancel(@Param("id") UUID id,@Param("version") long version,@Param("reason") String reason,@Param("now") Instant now);
    @Update("""
            UPDATE tradable_listings SET status=#{status},active_trade_id=NULL,version=version+1,updated_at=#{now}
            WHERE listing_id=#{state.listingId} AND version=#{state.version} AND status='RESERVED' AND active_trade_id=#{trade}
            """) int finishAuthority(@Param("state") TradabilityState state,@Param("trade") UUID trade,
                                      @Param("status") String status,@Param("now") Instant now);
    @Update("""
            UPDATE offers SET status='EXPIRED',version=version+1,updated_at=#{now}
            WHERE listing_id=#{listing} AND status='OPEN'
            """) int expireOffers(@Param("listing") UUID listing,@Param("now") Instant now);
    @Insert("""
            INSERT INTO outbox(event_id,aggregate_type,aggregate_id,aggregate_version,event_type,schema_version,payload,occurred_at,correlation_id,trace_context)
            VALUES(#{event},'Trade',#{trade.id},#{trade.version},#{type},1,CAST(#{payload} AS jsonb),#{trade.updatedAt},#{correlation},CAST(#{trace} AS jsonb))
            """) int enqueue(@Param("event") UUID event,@Param("trade") TradeView trade,@Param("type") String type,
                               @Param("payload") String payload,@Param("correlation") String correlation, @Param("trace") String trace);
    String FILTER = """
            <where>
            <choose><when test="query.role.name() == 'BUYER'">t.buyer_id=#{user}</when><otherwise>t.seller_id=#{user}</otherwise></choose>
            <if test="query.listingId != null">AND t.listing_id=#{query.listingId}</if>
            <if test="query.status != null">AND t.status=#{query.status}</if>
            </where>
            """;
    @Select("<script>"+VIEW+FILTER+" ORDER BY t.created_at DESC,t.id DESC LIMIT #{query.size} OFFSET #{offset}</script>")
    List<String> list(@Param("user") UUID user,@Param("query") TradeQuery query,@Param("offset") int offset);
    @Select("<script>SELECT count(*) FROM trades t "+FILTER+"</script>")
    long count(@Param("user") UUID user,@Param("query") TradeQuery query);
}
