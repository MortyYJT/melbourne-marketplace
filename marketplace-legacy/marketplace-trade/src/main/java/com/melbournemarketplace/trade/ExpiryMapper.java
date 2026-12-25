package com.melbournemarketplace.trade;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.*;

@Mapper
interface ExpiryMapper {
    @Select("SELECT clock_timestamp()") Instant now();
    @Select("SELECT id AS trade_id,version,payment_due_at AS due_at FROM trades WHERE id=#{id}")
    ExpiryService.Trigger trigger(UUID id);
    // A bound DB timestamp makes payment_due_at an index range, unlike volatile clock_timestamp().
    @Select("""
            SELECT id AS trade_id,version,payment_due_at AS due_at FROM trades
            WHERE status='RESERVED' AND payment_due_at < #{now}
            ORDER BY payment_due_at,id LIMIT 100
            """) List<ExpiryService.Trigger> candidates(Instant now);
    @Select("SELECT * FROM tradable_listings WHERE listing_id=#{id} FOR UPDATE SKIP LOCKED")
    TradabilityState lockAuthority(UUID id);
    @Select("SELECT id FROM trades WHERE id=#{id} FOR UPDATE SKIP LOCKED") UUID lockTrade(UUID id);
}
