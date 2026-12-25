package com.melbournemarketplace.trade;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.*;

@Mapper
interface OfferMapper {
    @Select("SELECT * FROM offers WHERE id=#{id}") Offer find(UUID id);
    @Select("SELECT * FROM offers WHERE id=#{id} FOR UPDATE") Offer lock(UUID id);
    @Select("SELECT * FROM tradable_listings WHERE listing_id=#{id} FOR SHARE") TradabilityState share(UUID id);
    @Select("SELECT clock_timestamp()") Instant now();
    @Insert("""
            INSERT INTO offers (id,listing_id,buyer_id,seller_id,amount_cents,status,version,created_at,updated_at)
            VALUES (#{id},#{listingId},#{buyerId},#{sellerId},#{amountCents},'OPEN',1,#{createdAt},#{updatedAt})
            ON CONFLICT (buyer_id,listing_id) WHERE status='OPEN' DO NOTHING
            """) int insert(Offer offer);
    @Update("UPDATE offers SET status=#{status},version=version+1,updated_at=clock_timestamp() WHERE id=#{id} AND status='OPEN'")
    int close(@Param("id") UUID id, @Param("status") Offer.Status status);
    @Update("UPDATE offers SET status='ACCEPTED',trade_id=#{trade},version=version+1,updated_at=#{now} WHERE id=#{id} AND status='OPEN'")
    int accept(@Param("id") UUID id,@Param("trade") UUID trade,@Param("now") Instant now);
    @Update("""
            UPDATE tradable_listings SET status='RESERVED',active_trade_id=#{trade},version=version+1,updated_at=#{now}
            WHERE listing_id=#{id} AND status='ELIGIBLE' AND version=#{version}
            """)
    int reserve(@Param("id") UUID id,@Param("version") long version,@Param("trade") UUID trade,@Param("now") Instant now);
    @Insert("""
            INSERT INTO trades (id,listing_id,offer_id,buyer_id,seller_id,amount_cents,status,version,payment_due_at,created_at,updated_at)
            VALUES (#{id},#{listingId},#{offerId},#{buyerId},#{sellerId},#{amountCents},'RESERVED',1,#{paymentDueAt},#{createdAt},#{updatedAt})
            """) int trade(TradeView trade);
    @Insert("""
            INSERT INTO outbox(event_id,aggregate_type,aggregate_id,aggregate_version,event_type,schema_version,payload,occurred_at,correlation_id,trace_context)
            VALUES (#{event},'Trade',#{trade},1,#{type},1,CAST(#{payload} AS jsonb),#{now},#{correlation},CAST(#{trace} AS jsonb))
            """)
    int enqueue(@Param("event") UUID event,@Param("trade") UUID trade,@Param("type") String type,
                @Param("payload") String payload,@Param("now") Instant now,@Param("correlation") String correlation, @Param("trace") String trace);
    String FILTER = """
            <where>
            <choose><when test="query.role.name() == 'BUYER'">buyer_id=#{user}</when><otherwise>seller_id=#{user}</otherwise></choose>
            <if test="query.listingId != null">AND listing_id=#{query.listingId}</if>
            <if test="query.status != null">AND status=#{query.status}</if>
            </where>
            """;
    @Select("<script>SELECT * FROM offers " + FILTER + " ORDER BY created_at DESC,id DESC LIMIT #{query.size} OFFSET #{offset}</script>")
    List<Offer> list(@Param("user") UUID user,@Param("query") OfferQuery query,@Param("offset") int offset);
    @Select("<script>SELECT count(*) FROM offers " + FILTER + "</script>")
    long count(@Param("user") UUID user,@Param("query") OfferQuery query);
}
