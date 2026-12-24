package com.melbournemarketplace.trade;

import com.melbournemarketplace.trade.ListingNegotiations.Ended;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface OfferSubmissions {
    @Select("""
            SELECT id FROM offers WHERE listing_id=#{listing} AND buyer_id=#{buyer}
              AND status IN ('PENDING_SELLER','PENDING_BUYER') ORDER BY id FOR UPDATE
            """)
    Optional<UUID> lockWaiting(UUID listing, UUID buyer);

    @Select(value = """
            UPDATE offers SET status='EXPIRED',version=version+1,updated_at=#{now}
            WHERE id=#{offer} AND status IN ('PENDING_SELLER','PENDING_BUYER') AND expires_at<=#{now}
            RETURNING id,buyer_id,version,current_round
            """, affectData = true)
    @Options(flushCache = Options.FlushCachePolicy.TRUE)
    Optional<Ended> expire(UUID offer, Instant now);

    @Insert("""
            WITH submitted AS (
                INSERT INTO offers(id,listing_id,listing_version_no,buyer_id,seller_id,status,
                                   created_at,updated_at,expires_at)
                VALUES (#{id},#{listing},#{version},#{buyer},#{seller},'PENDING_SELLER',#{now},#{now},#{deadline})
                RETURNING id,buyer_id,created_at,expires_at
            )
            INSERT INTO offer_rounds(offer_id,round_no,actor_id,action,amount_cents,message,occurred_at,expires_at)
            SELECT id,1,buyer_id,'SUBMIT',#{amount},#{message},created_at,expires_at FROM submitted
            """)
    void submit(UUID id, UUID listing, long version, UUID buyer, UUID seller, long amount, String message,
                Instant now, Instant deadline);

    // The first round still belongs to the original buyer after negotiation or closure.
    @Select("""
            SELECT EXISTS (SELECT FROM offers o JOIN offer_rounds r ON r.offer_id=o.id AND r.round_no=1
                WHERE o.id=#{id} AND o.listing_id=#{listing} AND o.listing_version_no=#{version}
                  AND o.buyer_id=#{buyer} AND r.actor_id=#{buyer} AND r.action='SUBMIT'
                  AND r.amount_cents=#{amount} AND r.message IS NOT DISTINCT FROM #{message})
            """)
    boolean submittedBy(UUID id, UUID listing, long version, UUID buyer, long amount, String message);
}
