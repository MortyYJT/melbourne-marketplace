package com.melbournemarketplace.listing;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface ReservationListings {
    record Stock(UUID id, UUID sellerId, String status, UUID activeTradeId, long contentVersion,
                 long readVersion, long expiryGeneration, Instant expiresAt, Long remainingUs) {}

    @Select("""
            SELECT id,seller_id,status,active_trade_id,content_version,read_version,expiry_generation,expires_at,remaining_us
            FROM listings WHERE id=#{id} FOR UPDATE
            """)
    Optional<Stock> lock(UUID id);

    @Update("""
            UPDATE listings SET status='RESERVED',active_trade_id=#{trade},remaining_us=#{remaining},expires_at=NULL,
                updated_at=#{now},read_version=read_version+1,expiry_generation=expiry_generation+1
            WHERE id=#{stock.id} AND read_version=#{stock.readVersion}
              AND active_trade_id IS NOT DISTINCT FROM #{stock.activeTradeId}
            """)
    int reserve(Stock stock, UUID trade, long remaining, Instant now);

    @Update("""
            UPDATE listings SET status='AVAILABLE',active_trade_id=NULL,remaining_us=NULL,expires_at=#{expires},
                updated_at=#{now},read_version=read_version+1,expiry_generation=expiry_generation+1
            WHERE id=#{stock.id} AND read_version=#{stock.readVersion} AND status='RESERVED'
              AND active_trade_id=#{stock.activeTradeId}
            """)
    int resume(Stock stock, Instant expires, Instant now);

    @Update("""
            UPDATE listings SET status=#{status},sale_source=#{source},offline_reason=#{reason},
                active_trade_id=NULL,remaining_us=NULL,updated_at=#{now},read_version=read_version+1
            WHERE id=#{stock.id} AND read_version=#{stock.readVersion} AND status='RESERVED'
              AND active_trade_id=#{stock.activeTradeId}
            """)
    int finish(Stock stock, String status, String source, String reason, Instant now);
}
