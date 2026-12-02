package com.melbournemarketplace.trade;

import java.util.UUID;
import org.apache.ibatis.annotations.*;

@Mapper
interface TradabilityMapper {
    @Select("SELECT listing_id,seller_id,status,active_trade_id,version,updated_at FROM tradable_listings WHERE listing_id=#{id}")
    TradabilityState find(UUID id);
    @Select("SELECT listing_id,seller_id,status,active_trade_id,version,updated_at FROM tradable_listings WHERE listing_id=#{id} FOR UPDATE")
    TradabilityState lock(UUID id);
    @Insert("""
            INSERT INTO tradable_listings (listing_id,seller_id,status,version,updated_at)
            VALUES (#{id},#{seller},'ELIGIBLE',1,clock_timestamp()) ON CONFLICT DO NOTHING
            """)
    int initialize(@Param("id") UUID id, @Param("seller") UUID seller);
    @Update("""
            UPDATE tradable_listings SET status=#{status},version=version+1,updated_at=clock_timestamp()
            WHERE listing_id=#{id} AND version=#{version}
            """)
    int transition(@Param("id") UUID id, @Param("version") long version, @Param("status") TradabilityState.Status status);
    @Insert("""
            INSERT INTO outbox (event_id,aggregate_type,aggregate_id,aggregate_version,event_type,schema_version,
                                payload,occurred_at,correlation_id,trace_context)
            VALUES (#{event.eventId},'TradableListing',#{event.listingId},#{event.version},
                    'ListingTradabilityChanged',1,CAST(#{payload} AS jsonb),#{event.occurredAt},#{event.correlationId},CAST(#{trace} AS jsonb))
            """)
    int enqueue(@Param("event") TradabilityService.Event event, @Param("payload") String payload, @Param("trace") String trace);
    @Delete("DELETE FROM tradability_commands WHERE command_id=#{key} AND created_at < clock_timestamp()-interval '24 hours'")
    int expire(UUID key);
    @Insert("INSERT INTO tradability_commands (command_id,request_hash) VALUES (#{key},#{hash}) ON CONFLICT DO NOTHING")
    int claim(@Param("key") UUID key, @Param("hash") String hash);
    record Stored(String requestHash, String responseBody) {}
    @Select("SELECT request_hash,response_body::text AS response_body FROM tradability_commands WHERE command_id=#{key}")
    Stored stored(UUID key);
    @Update("UPDATE tradability_commands SET response_status=#{status},response_body=CAST(#{body} AS jsonb) WHERE command_id=#{key}")
    int complete(@Param("key") UUID key, @Param("status") int status, @Param("body") String body);
}
